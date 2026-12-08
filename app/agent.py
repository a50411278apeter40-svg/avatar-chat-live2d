"""LangChain + OpenAI 형식 서버 스트리밍 에이전트.

- ChatOpenAI(base_url=OpenAI 형식 서버, model='google/gemma-4-E4B-it') + bind_tools(아바타 도구)
- 토큰을 받는 즉시 StreamParser 로 넘겨 '문장 + 동작'을 콜백으로 내보낸다.
- 도구 호출이 나오면 실행하고 결과를 모델에 돌려준 뒤 이어서 스트리밍한다(최대 N회).
"""
from __future__ import annotations
import re
import os
import threading
import time
from typing import Callable, List, Optional

from langchain_core.utils.function_calling import convert_to_openai_tool
from langchain_core.messages import (AIMessage, AIMessageChunk, BaseMessage,
                                     HumanMessage, SystemMessage, ToolMessage)
from langchain_openai import ChatOpenAI

from avatar_tools import ModelCatalog, build_avatar_tools
from attachments import message_content, save_upload, make_thumbnail
from chat_history import ChatHistory, SUMMARY_SYSTEM
from conversations import ConversationStore
from llm_config import API_KEY, BASE_URL, MAX_RETRIES, MODEL, TIMEOUT
from extra_tools import build_extra_tools, SCREEN, work_dir
from more_tools import build_more_tools
from prompts import build_system_prompt
from stream_parser import tool_named_in, Segment, StreamParser, strip_tags, required_tool_for
from tool_text import ToolCallFilter, parse_tool_calls, system_addendum, to_text_protocol
from tool_select import select_tool_names, recent_tool_names, is_followup

DEFAULT_MODEL = MODEL
MAX_TOKENS = 2048          # 서버로 보내는 최대 생성 토큰 수(안드로이드 GeminiClient.MAX_TOKENS 와 같다)
BROKEN_LIMIT = 2           # 응답이 토큰 한도로 끊겨 도구 호출이 믿을 수 없는 상태가 이만큼 연속되면 더 부르지 않고 끝낸다
FAKE_CALL_RETRIES = 0     # 사용자 지시: 생각만 하고 도구를 호출하지 않았다고 해서 자동으로 다시 요청하지 않는다(0=끔). 말 없이 생각만 있으면 한 문장만 말하고 끝낸다
FAKE_CALL_NOTICE = ("방금 답에 도구 호출을 글자로 적었지만 실제 도구는 부르지 않았어요. 도구는 글로 쓰면 실행되지 않아요. "
                    "필요한 도구를 반드시 실제 도구 호출 기능으로 부르고, 결과를 받은 뒤에 그 값으로 답하세요.")
# 도구를 부르겠다고 생각만 하고 실제로는 부르지 않은 경우의 안내(글로 도구 모양을 적은 것이 아니라 '~해야겠어요' 같은 계획만 말했다)
PLAN_ONLY_NOTICE = ("방금 답은 도구를 쓰겠다는 계획만 말하고 실제로 부르지는 않았어요. 설명 없이 지금 바로 필요한 도구를 실제 도구 호출 기능으로 부르세요. "
                    "결과를 받은 뒤에 그 값으로 답하세요.")
HOLD_LIMIT_S = 0.8        # 말 문장을 '도구를 부르는 응답인지' 알기 위해 잡아 두는 최대 시간(초). 한 번에 응답하는 서버는 그 안에 다 오고, 진짜 스트리밍이면 최대 이만큼만 늦어진다
MAX_TOOL_ROUNDS = 40   # ReAct: 생각 -> 도구 -> 관찰을 이 횟수까지 이어 간다(화면 조작·조사·코딩은 수십 단계가 필요하다)
REPEAT_LIMIT = 3       # 같은 도구를 같은 인자로 이만큼 연속 부르면 '다른 방법을 써라' 고 알린다(무한 반복 방지)


def _keep_reasoning_content():
    """langchain-openai 는 서버가 분리해 준 delta.reasoning_content(추론)를 버린다. 그 값을 AIMessageChunk.additional_kwargs 로 옮겨 생각 풍선에 보이게 한다.
    라이브러리 내부 함수를 감싸는 것이라 버전이 바뀌어 구조가 달라지면 조용히 포기한다(앱은 계속 동작, 추론만 안 보임)."""
    try:
        from langchain_openai.chat_models import base as _b
        orig = _b._convert_delta_to_message_chunk
        if getattr(orig, "_keeps_reasoning", False):
            return
        def wrapped(_dict, default_class):
            chunk = orig(_dict, default_class)
            try:
                rc = _dict.get("reasoning_content")
                if rc and isinstance(chunk, AIMessageChunk):
                    chunk.additional_kwargs["reasoning_content"] = rc
            except Exception:
                pass
            return chunk
        wrapped._keeps_reasoning = True
        _b._convert_delta_to_message_chunk = wrapped
    except Exception:
        pass


_keep_reasoning_content()


TOOL_NUDGE = "(이 질문은 {tool} 도구를 직접 호출해서 그 결과로만 답하세요. 도구를 부르기 전에는 답하지 마세요.)"


def _with_tool_nudge(msgs, tool_name: str):
    """서버로 보내는 메시지 목록의 마지막 사용자 메시지 끝에 도구 호출 지시 한 줄을 붙인 사본을 돌려준다(원본·저장 기록은 그대로)."""
    try:
        out = list(msgs)
        for i in range(len(out) - 1, -1, -1):
            m = out[i]
            if isinstance(m, HumanMessage):
                nudge = TOOL_NUDGE.format(tool=tool_name)
                c = m.content
                if isinstance(c, str):
                    out[i] = HumanMessage(content=c + "\n" + nudge)
                elif isinstance(c, list):
                    out[i] = HumanMessage(content=list(c) + [{"type": "text", "text": nudge}])
                break
            if isinstance(m, ToolMessage):          # 이미 도구 결과가 있으면 붙이지 않는다
                break
        return out
    except Exception:
        return msgs


def _unwrap_input_arg(tool, args: dict) -> dict:
    """서버(normalize_arguments)는 모델이 JSON 이 아닌 평문을 인자로 쓰면 {"input": "<원문>"} 으로 감싼다.
    도구가 'input' 인자를 모르면 그 값을 도구의 첫 필수 인자(없으면 첫 글자 인자)로 옮긴다. 이미 알맞게 채워졌으면 건드리지 않는다."""
    try:
        if not isinstance(args, dict) or set(args.keys()) != {"input"} or tool is None:
            return args
        schema = tool.args if isinstance(getattr(tool, "args", None), dict) else {}
        if "input" in schema:
            return args
        target = None
        full = getattr(tool, "get_input_jsonschema", None)
        req = []
        if callable(full):
            try:
                req = list(full().get("required", []) or [])
            except Exception:
                req = []
        if req:
            target = req[0]
        else:
            for k, v in schema.items():
                if isinstance(v, dict) and v.get("type") == "string":
                    target = k
                    break
        if not target:
            return args
        if schema.get(target, {}).get("type", "string") != "string":
            return args
        return {target: str(args["input"])}
    except Exception:
        return args


def _call_label(name: str, args: dict) -> str:
    """'도구이름 에 인자=값' 한 줄 요약(괄호 없음, 긴 값은 줄임). 서버가 tool_call_id 를 모델에 넘기지 않아 결과가 어느 호출의 것인지 표시하는 데 쓴다."""
    parts = []
    for k, v in (args or {}).items():
        t = str(v).replace("\n", " ")
        parts.append(f"{k}={t[:40] + '…' if len(t) > 40 else t}")
    return name + (" 에 " + ", ".join(parts) if parts else "")


def _text_of(chunk: AIMessageChunk) -> str:
    """청크의 content(문자열 또는 파트 리스트)에서 텍스트만 뽑는다."""
    c = chunk.content
    if isinstance(c, str):
        return c
    out = []
    for part in c or []:
        if isinstance(part, str):
            out.append(part)
        elif isinstance(part, dict) and part.get("type") == "text":
            out.append(part.get("text", ""))
    return "".join(out)


_TOOL_KO = {
    "google_search": "구글에서 검색", "duckduckgo_search": "덕덕고에서 검색", "wikipedia": "위키백과 찾기", "arxiv": "논문 찾기",
    "read_file": "파일 읽기", "write_file": "파일 쓰기", "list_directory": "폴더 보기", "file_search": "파일 찾기",
    "copy_file": "파일 복사", "move_file": "파일 옮기기", "file_delete": "파일 지우기",
    "Python_REPL": "파이썬 실행", "navigate_browser": "웹페이지 열기", "click_element": "웹페이지 클릭", "extract_text": "웹페이지 글 읽기",
    "extract_hyperlinks": "웹페이지 링크 보기", "get_elements": "웹페이지 요소 찾기", "current_webpage": "현재 웹페이지 확인", "previous_webpage": "뒤로 가기",
    "screen_capture": "화면 보기", "mouse_move": "마우스 이동", "mouse_click": "마우스 클릭", "mouse_drag": "마우스 끌기", "mouse_scroll": "마우스 스크롤",
    "keyboard_type": "글자 입력", "keyboard_press": "키 누르기", "wait_seconds": "잠시 기다리기",
    "process_list": "실행 중인 프로그램 보기", "process_info": "프로그램 정보 보기", "process_kill": "프로그램 끄기", "process_start": "프로그램 실행", "system_status": "컴퓨터 상태 보기",
    "media_read": "이미지·영상·소리 확인", "media_info": "미디어 정보 보기",
    "list_uploaded_files": "올린 파일 목록 보기", "read_uploaded_file": "올린 파일 읽기", "read_uploaded_zip_member": "압축 파일 안 읽기",
    "calculator": "계산", "unit_convert": "단위 바꾸기", "datetime_info": "날짜·시간 확인", "weather": "날씨 확인", "fetch_webpage": "웹페이지 본문 읽기",
    "translate_text": "번역", "text_stats": "글자 수 세기", "random_pick": "무작위 고르기", "encode_decode": "인코딩·해시",
    "avatar_expression": "표정 바꾸기", "avatar_gesture": "동작 하기", "avatar_model_motion": "모션 재생",
}
_KEY_ARGS = ("query", "url", "file_path", "dir_path", "name", "expression", "place", "text", "command", "code", "source_path", "pattern", "key", "keys", "member", "x")


def describe_call(name: str, args: dict) -> str:
    """도구 호출을 한국어 한 줄로: '구글에서 검색: 서울 날씨'. 긴 값은 줄여서 보여 준다."""
    label = _TOOL_KO.get(name, name)
    shown = ""
    for k in _KEY_ARGS:
        if k in args and str(args[k]).strip():
            shown = str(args[k]).strip().replace("\n", " ")
            break
    if not shown and args:
        k0 = sorted(args)[0]                       # 키 순서는 구현마다 다르니(iOS 사전은 순서가 없다) 정렬한 첫 키를 쓴다
        shown = f"{k0}={args[k0]}"
    shown = shown if len(shown) <= 60 else shown[:57] + "…"
    return f"{label}: {shown}" if shown else label


def summarize_result(name: str, content) -> str:
    """도구 결과를 생각 풍선에 맞게 짧게: 글이면 앞부분, 이미지 포함 리스트면 '화면을 봤어요'."""
    if isinstance(content, list):
        texts = [b.get("text", "") for b in content if isinstance(b, dict) and b.get("type") == "text"]
        has_img = any(isinstance(b, dict) and b.get("type") in ("image_url", "image", "media") for b in content)
        head = (" ".join(texts)).strip().replace("\n", " ")
        head = head if len(head) <= 70 else head[:67] + "…"
        return ("화면을 봤어요" + (f": {head}" if head else "")) if has_img else (head or "결과를 받았어요")
    t = str(content).strip().replace("\n", " ")
    if not t:
        return "결과가 비어 있어요"
    if t.startswith(("도구 오류", "오류", "경고")):
        return ("⚠ " + t) if len(t) <= 90 else "⚠ " + t[:87] + "…"
    return f"결과({len(t)}자): " + (t if len(t) <= 80 else t[:77] + "…")


SELECT_TOOLS = False        # 질문별 도구 선별: 끔(항상 전체 도구 전송)


class AvatarAgent:
    def __init__(self, catalog: ModelCatalog, model: str = DEFAULT_MODEL,
                 temperature: float = 0.9, history_dir=None):
        self.catalog = catalog
        self._sum_thread: Optional[threading.Thread] = None
        hdir = history_dir or (work_dir().parent / "history")
        # ChatGPT 처럼 대화를 여러 개로 나눠 저장한다(대화마다 폴더). 예전 단일 기록은 '이전 대화'로 자동 이전된다.
        self.store = ConversationStore(hdir, summarizer=self._summarize)
        self.chat = self.store.open_history()
        self.restored = len(self.chat.messages)   # 프로그램 시작 시 마지막 대화 복원
        self._cancel = threading.Event()
        self._busy = False
        self._parser: Optional[StreamParser] = None

        avatar_tools = build_avatar_tools(self._on_tool_dispatch, catalog)
        extra, self.extra_errors = build_extra_tools()
        more = build_more_tools(lambda: self.store.files_dir())
        self._tools = avatar_tools + extra + more
        self._tool_map = {t.name: t for t in self._tools}
        # 대화용 아바타라 깊은 추론이 필요 없다. '생각' 단계를 최소로 줄여 첫 글자가 나오기까지의 지연을 줄인다.
        llm = self._make_llm(model, temperature, streaming=True)
        self._llm_base = llm
        # 서버(HF Space)의 네이티브 도구 호출은 실서버 시험에서 같은 요청 5번 모두 추론만 하고 tool_calls 가 비어 왔다(서버 파싱 불안정).
        # 도구 목록을 시스템 프롬프트에 적고 '<tool_call>{...}</tool_call>' 글로 내게 하면 49개 전체 도구로 8/8, 연속 호출도 성공했다(LangChain 텍스트 ReAct 와 같은 원리).
        # 그래서 서버로는 tools 를 보내지 않는다(bind_tools 안 함, 프롬프트도 짧아진다).
        self.llm = llm
        self._tool_defs = {t.name: (t.get_input_jsonschema() if hasattr(t, "get_input_jsonschema") else {}) for t in self._tools}
        self._forced_llms = {}                                # 필수 도구별로 tool_choice 를 지정한 바인딩(처음 쓸 때 만든다)
        # 요약 전용 모델(도구 없음, 낮은 온도)
        self._sum_llm = self._make_llm(model, 0.2, streaming=False)
        _defs = [convert_to_openai_tool(t) for t in self._tools]
        self.system = SystemMessage(content=build_system_prompt(catalog.name, catalog.describe()) + system_addendum(_defs))
        self.screen = SCREEN

    @staticmethod
    def _make_llm(model: str, temperature: float, streaming: bool) -> ChatOpenAI:
        # OpenAI API 형식 서버. 키는 내장값이라 입력받지 않는다.
        return ChatOpenAI(
            model=model, base_url=BASE_URL, api_key=API_KEY, temperature=temperature,
            max_retries=MAX_RETRIES, timeout=TIMEOUT, streaming=streaming,
            # 이 서버는 reasoning_effort 를 읽지 않고 chat_template_kwargs.enable_thinking(기본 켜짐)을 읽는다. 대화용이라 끈다(첫 글자가 빨라진다).
            extra_body={"chat_template_kwargs": {"enable_thinking": False}},
            max_tokens=MAX_TOKENS,         # 서버 기본 1024 는 긴 도구 인자가 중간에 끊긴다. 너무 크면 서버의 GPU 시간 한도에 걸릴 수 있어 중간값
        )

    # 도구가 호출되면 같은 큐(다음 문장 시작 시점)에 합류시킨다
    def _on_tool_dispatch(self, cmd: dict):
        if self._parser is not None:
            self._parser.add_action(cmd)

    # ---- 대화기록 / 요약
    @property
    def history(self) -> List[BaseMessage]:
        return self.chat.messages

    def _summarize(self, prev: str, transcript: str) -> str:
        prompt = f"[기존 요약]\n{prev or '(없음)'}\n\n[새 대화]\n{transcript}"
        res = self._sum_llm.invoke([SystemMessage(content=SUMMARY_SYSTEM), HumanMessage(content=prompt)])
        return _text_of(res) if isinstance(res, AIMessageChunk) else (
            res.content if isinstance(res.content, str) else "".join(
                p.get("text", "") for p in res.content if isinstance(p, dict) and p.get("type") == "text"))

    def _summarize_async(self):
        def run():
            try:
                self.chat.summarize_if_needed()
            except Exception:
                pass
        self._sum_thread = threading.Thread(target=run, daemon=True, name="summarizer")
        self._sum_thread.start()

    def _trim_old_images(self, keep: int = 2):
        """오래된 스크린샷은 텍스트만 남겨 토큰/지연을 줄인다 (최근 keep 장만 유지)."""
        seen = 0
        for m in reversed(self.chat.messages):
            if isinstance(m, ToolMessage) and isinstance(m.content, list):
                seen += 1
                if seen > keep:
                    texts = [p.get("text", "") for p in m.content if isinstance(p, dict) and p.get("type") == "text"]
                    m.content = " ".join(texts) + " (이전 화면 이미지는 생략됨)"

    # ---- 대화 관리 (ChatGPT 처럼 여러 대화)
    @property
    def busy(self) -> bool:
        return self._busy

    def _wait_summary(self):
        if self._sum_thread and self._sum_thread.is_alive():
            self._sum_thread.join(timeout=60)

    def conversations(self, query: str = ""):
        return self.store.search(query) if query else self.store.listing()

    def current_id(self) -> str:
        return self.store.current_id

    def new_chat(self) -> bool:
        """새 대화를 시작한다. 응답 중이면 거절(기록이 섞이지 않게)."""
        if self._busy:
            return False
        self._wait_summary()
        self.chat.commit()
        self.store.new_conversation()
        self.chat = self.store.open_history()
        return True

    def switch_chat(self, cid: str) -> bool:
        if self._busy or cid == self.store.current_id:
            return False
        self._wait_summary()
        self.chat.commit()
        if not self.store.switch(cid):
            return False
        self.chat = self.store.open_history()
        return True

    def delete_chat(self, cid: str) -> bool:
        """대화를 지운다(기록+업로드 파일). 응답 중에는 현재 대화를 지울 수 없다."""
        if self._busy and cid == self.store.current_id:
            return False
        self._wait_summary()
        was_current = cid == self.store.current_id
        ok = self.store.delete(cid)
        if ok and was_current:
            self.chat = self.store.open_history()
        return ok

    def rename_chat(self, cid: str, title: str):
        self.store.rename(cid, title)

    def chat_messages_for_view(self, cid: str = ""):
        """화면에 보여 줄 대화 내용: [{role, text, atts, tools}] (도구 호출/결과는 생략하고 요약만)."""
        h = self.chat if (not cid or cid == self.store.current_id) else self.store.open_history(cid)
        out = []
        for m in h.messages:
            if isinstance(m, HumanMessage):
                kw = getattr(m, "additional_kwargs", None) or {}
                text = kw.get("shown")
                if text is None:
                    text = m.content if isinstance(m.content, str) else " ".join(
                        p.get("text", "") for p in m.content if isinstance(p, dict) and p.get("type") == "text")
                out.append({"role": "user", "text": text, "atts": kw.get("atts") or []})
            elif isinstance(m, AIMessage):
                t = _text_of(m) if isinstance(m, AIMessageChunk) else (
                    m.content if isinstance(m.content, str) else "".join(
                        p.get("text", "") for p in m.content if isinstance(p, dict) and p.get("type") == "text"))
                t = strip_tags(t)                       # [expr:...] 같은 동작 태그는 화면에서 숨긴다
                if t.strip():
                    out.append({"role": "ai", "text": t.strip(), "atts": []})
        return out

    def add_upload(self, src: str) -> dict:
        """파일을 현재 대화 폴더로 복사하고 메타를 돌려준다(미리보기 썸네일도 만든다)."""
        att = save_upload(src, self.store.files_dir())
        try:
            make_thumbnail(att, self.store.thumbs_dir())
        except Exception:
            pass
        return att

    def thumbnail(self, att: dict):
        return make_thumbnail(att, self.store.thumbs_dir())

    def cancel(self):
        self._cancel.set()

    def reset(self):
        """기억 초기화(파일 로그는 보관)."""
        self.chat.clear(keep_log=True)

    def stream_reply(self, user_text: str,
                     on_segment: Callable[[Segment], None],
                     on_token: Optional[Callable[[str], None]] = None,
                     attachments: Optional[List[dict]] = None,
                     on_thought: Optional[Callable[[str, str], None]] = None) -> str:
        """사용자 발화(+첨부 파일)를 보내고 스트리밍으로 답한다. on_segment 는 문장이 확정될 때마다 호출.
        이미지/영상/오디오 첨부는 멀티모달로 직접 보내고, 그 밖의 파일은 AI 가 read_uploaded_file 도구로 읽는다.
        on_thought(kind, text): ReAct 추론·도구 사용을 '생각 풍선'에 보여 주는 콜백. kind = think(추론) | act(도구 호출) | observe(도구 결과) | note(안내).
        말(on_segment)과 완전히 분리돼 있어 TTS 로 읽히지 않는다."""
        self._cancel.clear()
        self._busy = True
        try:
            return self._stream_reply(user_text, on_segment, on_token, attachments or [], on_thought)
        finally:
            self._busy = False

    def _llm_for(self, question, forced_tool, extra=()):
        """서버로는 tools 를 보내지 않는다(도구 목록은 시스템 프롬프트에 있고 모델은 <tool_call> 글로 부른다). (모델, 도구 이름 집합) 형식은 호출부 호환용으로 유지한다."""
        return self._llm_base, frozenset(self._tool_map.keys())

    def _stream_reply(self, user_text, on_segment, on_token, atts, on_thought=None) -> str:
        self._wait_summary()                           # 요약 중이면 끝날 때까지 잠깐 대기(기록 꼬임 방지)
        cid = self.store.current_id                    # 이 응답이 속한 대화(응답 중 전환은 막혀 있다)
        first_text = user_text
        content = message_content(user_text, atts) if atts else user_text
        self.chat.add(HumanMessage(content=content, additional_kwargs={"atts": atts, "shown": user_text} if atts else {}))
        self._parser = StreamParser(tool_names=tuple(self._tool_map.keys()))
        spoken_all: List[str] = []

        def thought(kind: str, text: str):
            if on_thought and (text or kind in ("wait_start", "wait_end")):      # 대기 신호는 글이 없어도 전달한다
                try:
                    on_thought(kind, text)
                except Exception:
                    pass                                   # 화면 표시 오류가 대화를 멈추게 하지 않는다

        held: List[Segment] = []                           # 이번 서버 응답의 말 문장(도구 호출 여부가 정해질 때까지 보류)

        def say(seg: Segment):
            if seg.text:
                spoken_all.append(seg.text)
            on_segment(seg)

        turn_count = {"think": 0, "say": 0}                 # 이번 서버 응답에서 나온 생각·말 문장 수('도구를 글로만 흉내 냈나' 판정에 쓴다)

        def emit(seg: Segment):
            turn_count["think" if seg.kind == "think" else "say"] += 1
            # 말 문장은 응답이 끝나 '도구를 부르는 응답인지' 알 때까지 잡아 둔다. 도구를 부르면서 한 말은
            # 사용자에게 할 답이 아니라 '도구를 쓰겠다'는 추론이라(모델이 [think:] 를 안 쓰고 평문으로 쓰는 일이 있다) 생각 풍선으로 보낸다.
            # 생각 문장도 같은 줄에 순서대로 쌓아 풍선에서 읽는 순서가 뒤바뀌지 않게 한다.
            # 단, 앞에 보류 중인 말이 없으면 [think:] 정식 생각은 바로 풍선으로 보낸다(반응이 빠르게).
            if seg.kind == "think" and not held:
                thought("think", seg.text)
                return
            if stream_open[0] and seg.kind != "think":      # 보류 상한을 넘긴 진짜 스트리밍 응답: 기다리지 않고 바로 말한다
                say(seg)
                return
            if not held and not hold_since[0]:
                hold_since[0] = time.monotonic()
            held.append(seg)

        hold_since = [0.0]                                 # 보류가 시작된 시각(0 이면 보류 중인 말 없음)
        stream_open = [False]                              # True 면 상한을 넘겨 '진짜 스트리밍 응답' 으로 보고 이번 응답은 더 보류하지 않는다

        def release(has_calls: bool):
            """보류한 문장을 순서대로 내보낸다. 도구 호출이 있으면 말도 생각으로, 없으면 말은 말로·생각은 생각으로."""
            hold_since[0] = 0.0
            segs = list(held); held.clear()
            carry: List[dict] = []
            for sg in segs:
                if sg.kind == "think":
                    thought("think", sg.text)
                elif has_calls:
                    carry += sg.actions                      # 이 문장에 붙었던 표정·동작은 버리지 않고 다음 말에 붙인다
                    if sg.text:
                        thought("think", sg.text)
                else:
                    say(sg)
            for a in carry:
                self._parser.add_action(a)

        forced_tool = required_tool_for(user_text, tuple(self._tool_map.keys()))      # 이 질문에 꼭 필요한 도구(없으면 None)
        # '다시 해 봐'·'계속' 같은 짧은 후속 질문은 키워드가 없어 핵심 도구만 가는데, 직전에 쓰던 도구가 목록에서 사라지면 모델이 호출 형식으로 못 내고 글로만 쓴다.
        follow_tools = tuple(recent_tool_names(self.chat.for_model())) if is_followup(user_text) else ()
        tool_used = [False]                                # 이번 질문에서 도구가 실제로 실행됐는가(그 뒤엔 강제하지 않는다)
        send_all = [False]                                 # True 면 이번 질문의 남은 요청은 전체 도구를 보낸다(골라 보낸 목록에 없는 도구를 모델이 불렀을 때)
        retry_force = [None]                               # 재요청 때 강제할 도구 이름 또는 "required"
        broken_streak = 0                                  # 응답이 토큰 한도로 끊긴 채 도구를 부른 연속 횟수
        fake_retries = 0                                   # 도구를 글로만 흉내 낸 응답을 교정해 다시 요청한 횟수
        scratch: List[BaseMessage] = []                    # 모델에게만 보이는 임시 메시지(흉내 응답 + 교정 안내). 저장하지 않아 화면 기록에 사용자 말로 남지 않는다
        recent_calls: List[str] = []                       # 같은 호출 반복 감지
        hit_limit = True

        for _round in range(MAX_TOOL_ROUNDS + 1):
            msgs = to_text_protocol([self.system] + self.chat.for_model() + scratch)      # 서버는 role:tool 을 불안정하게 처리해(결과를 무시하고 지어냄) 호출·결과를 글로 주고받는다. 저장 기록은 그대로
            # 시각·계산·날씨·기기 상태처럼 도구로만 정확히 알 수 있는 질문은, 서버로 보내는 마지막 사용자 메시지 끝에 '도구를 직접 부르라'는 한 줄을 붙인다.
            # 서버의 tool_choice 지시는 시스템 메시지 맨 끝 영어 한 줄이라 긴 시스템 프롬프트에 묻히므로, 모델이 가장 강하게 반응하는 마지막 사용자 메시지에도 둔다. 저장되는 대화에는 남지 않는다.
            if forced_tool and not tool_used[0]:
                msgs = _with_tool_nudge(msgs, forced_tool)
            # 시각·계산·날씨·기기 상태처럼 도구로만 정확히 알 수 있는 질문은 서버의 tool_choice 로 그 도구를 강제한다(도구를 안 부르고 지어내는 것을 막는다).
            # 이번 질문에서 도구 결과가 이미 나왔으면 모델이 다음 단계를 고르게 둔다.
            # 질문에 맞는 도구만 보낸다(작은 모델은 도구 정의가 수십 개면 헷갈려 도구를 안 부르고 지어낸다). 도구가 이미 실행됐거나
            # 전체로 다시 요청하는 중이면 전체를 보내 연쇄 호출이 막히지 않게 한다.
            use_all = (not SELECT_TOOLS) or tool_used[0] or send_all[0] or fake_retries > 0       # 도구는 항상 전체를 보낸다(질문별 선별은 모델이 쓰려던 도구를 목록에서 빼서 '해야겠다'는 생각만 하게 만들었다). 시간·계산·날씨는 tool_choice 강제만 유지
            # 재요청 중이면 모델이 부르려던 도구를 강제한다. 단 도구가 한 번 실행되면(tool_used) 강제를 풀어야 한다: 안 풀면 도구 결과를 받고도 또 도구를 부르도록 강제당해 최종 답을 못 한다.
            force_now = None if tool_used[0] else (retry_force[0] if (retry_force[0] and fake_retries > 0) else forced_tool)
            round_llm, sent = self._llm_for(None if use_all else user_text, force_now, follow_tools)      # scratch: 이번 단계에서만 쓰는 임시 교정 메시지(대화 기록에는 저장하지 않는다)
            stream_open[0] = False; hold_since[0] = 0.0
            turn_count["think"] = 0; turn_count["say"] = 0
            final: Optional[AIMessageChunk] = None
            tcf = ToolCallFilter()                          # <tool_call> 블록을 걷어내 모은다(말·생각 파서에는 블록 밖 글만 간다)
            raw_text: List[str] = []
            thought("wait_start", "")                       # 서버로 요청을 보냈다: 응답이 올 때까지 생각 풍선에 '생각중...'
            waiting = True
            try:
                for chunk in round_llm.stream(msgs):
                    if waiting:                             # 첫 조각이 왔다(서버는 도구가 있으면 한 번에 보낸다)
                        thought("wait_end", "")
                        waiting = False
                        hold_since[0] = time.monotonic()    # 보류 상한은 '첫 조각이 도착한 때'부터 센다(문장이 확정된 때부터 세면 느린 서버에서 누적된다)
                    if self._cancel.is_set():
                        break
                    final = chunk if final is None else final + chunk
                    t = _text_of(chunk)
                    if t:
                        raw_text.append(t)
                        t = tcf.feed(t)                     # 호출 블록은 말·TTS 로 새지 않는다
                    if t:
                        if on_token:
                            on_token(t)
                        for seg in self._parser.feed(t):
                            emit(seg)
                    # 보류 상한: 이만큼 기다려도 도구 호출이 없으면 말로 풀고, 이번 응답은 더 보류하지 않는다(진짜 스트리밍 서버)
                    if held and not stream_open[0] and hold_since[0] and time.monotonic() - hold_since[0] >= HOLD_LIMIT_S:
                        if not (tcf.blocks or tcf._inside or getattr(final, "tool_calls", None) or getattr(final, "tool_call_chunks", None)):
                            stream_open[0] = True
                            release(False)
            finally:
                if waiting:                                 # 오류·취소·빈 응답으로 끝나도 '생각중...' 이 남지 않게
                    thought("wait_end", "")
            if self._cancel.is_set() or final is None:
                break

            tail = tcf.flush()
            if tail:                                        # 블록 밖 남은 글(조각 경계에 걸려 있던 꼬리)
                if on_token:
                    on_token(tail)
                for seg in self._parser.feed(tail):
                    emit(seg)
            parsed_calls, text_broken = parse_tool_calls("".join(raw_text), self._tool_defs)
            calls = [{"name": c["name"], "args": c["args"], "id": f"txt_{int(time.time() * 1000)}_{i}", "type": "tool_call"} for i, c in enumerate(parsed_calls)]
            if tcf.dangling:                                # 닫히지 않은 <tool_call> 이 남았다: 토큰 한도로 끊긴 호출이라 실행하지 않는다
                text_broken = True
            rc = (getattr(final, "additional_kwargs", None) or {}).get("reasoning_content")
            if isinstance(rc, str) and rc.strip():
                thought("think", rc.strip())               # 서버가 정제해 준 추론을 버리지 않고 생각 풍선에 보인다
            finish = (getattr(final, "response_metadata", None) or {}).get("finish_reason")
            truncated = (finish == "length") or text_broken      # 토큰 한도로 응답이 끊겼다(끊긴 호출은 글에서도 판정한다): 이 응답의 도구 호출 인자는 믿을 수 없다(LangChain 이 잘린 JSON 을 그럴듯하게 보정해 돌려준다)
            if truncated and (calls or tcf.dangling or text_broken):
                broken_streak += 1
                if not calls:
                    # 호출 블록이 잘려 하나도 뽑지 못했다: 잘린 글을 말로 하지 않고, 잘린 호출 이름만 모델에게 알려 다시 부르게 한다(연속 BROKEN_LIMIT 번이면 아래에서 멈춘다)
                    nm = re.search(r'"name"\s*:\s*"([^"]+)"', tcf.dangling or "".join(raw_text))
                    calls = [{"name": (nm.group(1) if nm else "unknown"), "args": {}, "id": f"txt_{int(time.time() * 1000)}_cut", "type": "tool_call"}]
            else:
                broken_streak = 0
            if SELECT_TOOLS and calls and sent and not send_all[0] and any(c.get("name") not in sent for c in calls):      # 선별을 끄면 보낸 목록이 곧 전체라 '목록 밖' 판정이 없다(없는 도구를 지어 부른 것일 뿐이라 같은 요청을 또 보내지 않는다)
                send_all[0] = True                           # 모델이 골라 보낸 목록에 없는 도구를 불렀다: 필요한 도구가 빠졌던 것이니 전체 도구로 다시 요청한다
                held.clear(); turn_count["think"] = 0; turn_count["say"] = 0
                thought("note", "필요한 도구가 빠져 있어서 전체 도구로 다시 요청해요")
                continue
            for seg in self._parser.flush():              # 남은 글자도 문장으로 확정한 뒤 한꺼번에 판정한다
                emit(seg)
            # 도구를 실제로 부르지 않고 '(행동) calculator(1+1)' 처럼 글로만 흉내 냈나? (안전망이 생각으로 분류한 문장이 남아 있고 호출은 없다)
            # 흉내: 도구 호출은 없고, 말(최종 답)은 하나도 없이 생각으로 분류된 글만 있다(정상 응답은 말 문장이 있다)
            faked = (not calls) and turn_count["think"] > 0 and turn_count["say"] == 0
            # [사용자 지시] 생각만 하고 도구를 안 불렀다고 자동 재요청하지 않는다. FAKE_CALL_RETRIES 는 0 으로 두고 올리지 말 것(아래 블록은 꺼져 있다).
            if faked and fake_retries < FAKE_CALL_RETRIES:
                fake_retries += 1
                release(True)                              # 그 글은 말하지 않고 생각 풍선에만 보인다
                said_text = final.content if isinstance(final.content, str) else ""
                named = tool_named_in(said_text, tuple(self._tool_map.keys()))      # 모델이 부르려던 도구(글에 이름이 있으면)
                mimic = bool(named) and re.search(re.escape(named) + r"\s*\(", said_text) is not None      # '이름(인자)' 모양으로 적었나, 아니면 '~해야겠어요' 처럼 계획만 말했나
                retry_force[0] = named or "required"       # 그 도구를 tool_choice 로 지정해 반드시 실제로 부르게 한다(못 찾으면 아무 도구나 하나는 부르게)
                thought("note", ("도구를 글로만 적어서" if mimic else "도구를 부르겠다고만 하고 안 불러서") + " 실제로 부르도록 다시 요청해요")
                scratch.append(AIMessage(content=final.content, tool_calls=[]))
                scratch.append(HumanMessage(content=FAKE_CALL_NOTICE if mimic else PLAN_ONLY_NOTICE))
                continue                                   # 같은 단계를 다시 요청한다
            if faked:                                      # 자동 재요청은 하지 않는다. 사용자가 빈 화면만 보지 않게 한 문장만 말하고 끝낸다(생각은 풍선에 이미 보였다)
                release(True)
                say(Segment(text="도구를 쓰려다 실행하지 못했어요. 한 번 더 말씀해 주시겠어요?"))
                self.chat.add(AIMessage(content="도구를 쓰려다 실행하지 못했어요. 한 번 더 말씀해 주시겠어요?", tool_calls=[]))
                hit_limit = False
                break
            scratch.clear()                                # 정상 응답이 나왔으니 임시 교정 메시지는 버린다
            n_spoken_before = len(spoken_all)
            release(bool(calls))
            if calls:
                # 도구를 부르는 응답의 본문은 추론이다. 저장하면 모델이 다음 질문에서 그 형식(글로 쓴 도구 호출 등)을 또 따라 쓰므로 호출만 남긴다.
                self.chat.add(AIMessage(content="", tool_calls=calls))
            else:
                said_now = " ".join(spoken_all[n_spoken_before:]).strip()
                # 최종 응답은 '실제로 말한 문장'만 저장한다. 말이 하나도 없으면(도구 흉내만 있었던 경우 등) 표식만 남겨 대화 순서를 지킨다.
                self.chat.add(AIMessage(content=said_now if said_now else ("(도구를 사용했어요)" if tool_used[0] else (final.content or "")), tool_calls=[]))
            if not calls:
                hit_limit = False
                break
            # 한 번에 여러 도구를 동시에 부를 수 있다. 모두 실행한 결과를 한꺼번에 돌려주고, 모델이 보고 또 부를 수 있다(연속 호출).
            if len(calls) > 1:
                thought("note", f"도구 {len(calls)}개를 한꺼번에 써요")
            for call in calls:
                if self._cancel.is_set():
                    break
                name, args = call["name"], call.get("args") or {}
                thought("act", describe_call(name, args))
                sig = name + "|" + repr(sorted(args.items()))
                recent_calls.append(sig)
                tool = self._tool_map.get(name)
                if tool is not None and not truncated:
                    args = _unwrap_input_arg(tool, args)       # 서버가 평문 인자를 {"input": "..."} 로 감싼 경우 실제 인자 이름으로 푼다
                if truncated:
                    # 응답이 끊겨 인자가 잘렸다(LangChain 이 보정한 값일 수 있다): 잘린 내용으로 실행하면 파일이 잘린 채 쓰이는 등 해로우니 실행하지 않고 모델에게 알린다
                    res = (f"오류: 도구 '{name}' 호출의 인자가 중간에 끊겨서 실행하지 않았어요. 인자를 짧게 줄여서 같은 도구를 다시 부르세요(긴 내용은 여러 번에 나눠서).")
                    thought("note", f"응답이 중간에 끊겨 '{name}' 을(를) 실행하지 않았어요")
                elif recent_calls[-REPEAT_LIMIT:] == [sig] * REPEAT_LIMIT and len(recent_calls) >= REPEAT_LIMIT:
                    res = (f"경고: 같은 도구({name})를 같은 인자로 {REPEAT_LIMIT}번 연속 불렀어요. 같은 결과만 나와요. "
                           "다른 도구나 다른 인자로 바꿔서 시도하거나, 지금까지 알아낸 것으로 사용자에게 답하세요.")
                    thought("note", "같은 방법이 반복돼서 다른 방법을 찾아요")
                else:
                    try:
                        res = tool.invoke(args) if tool else (f"오류: '{name}' 라는 도구는 없어요. 사용할 수 있는 도구: " + ", ".join(self._tool_map.keys()) + ". 이 중에서 알맞은 것을 골라 다시 부르세요.")
                    except Exception as e:  # 잘못된 인자 등은 모델에게 알려주어 스스로 고치게 한다
                        res = f"도구 오류: {e}"
                # 화면 조작 도구는 [텍스트, 이미지] 리스트를 돌려준다 -> Gemini 가 화면을 볼 수 있게 그대로 전달
                content = res if isinstance(res, list) else str(res)
                thought("observe", summarize_result(name, content))
                tool_used[0] = True                                # 도구가 실행됐다: 다음 단계부터는 tool_choice 강제를 풀고 모델이 고르게 한다
                self.chat.add(ToolMessage(content=content, tool_call_id=call["id"], name=name))
                self._trim_old_images()
            if broken_streak >= BROKEN_LIMIT:
                # 응답이 두 번 연속 중간에 끊겼다: 같은 길이를 또 요구하면 또 끊기므로 40번 반복하지 않고 사용자에게 알리고 끝낸다
                thought("note", "응답이 두 번 연속 끊겨서 여기서 멈춰요")
                msg = "응답이 길어서 중간에 끊겨 도구를 실행하지 못했어요. 내용을 더 짧게 나눠서 다시 말씀해 주시겠어요?"
                say(Segment(text=msg))
                self.chat.add(AIMessage(content=msg, tool_calls=[]))
                hit_limit = False
                break
        if hit_limit and not self._cancel.is_set():
            thought("note", f"도구를 {MAX_TOOL_ROUNDS}번 써서 여기서 마무리해요")
            say(Segment(text="여기까지 알아본 내용을 정리해서 말씀드릴게요. 더 필요하면 이어서 말씀해 주세요."))   # 도구 호출이 아닌 마무리 멘트라 바로 말한다

        for seg in self._parser.flush():
            emit(seg)
        release(False)                                  # 취소·오류 등으로 보류 중이던 문장이 남았다면 말로 내보낸다(말이 사라지지 않게)
        self._parser = None
        self.chat.commit()                              # 한 턴 끝: 상태 저장
        self.store.touch(cid, len(self.chat.messages), first_text)       # 목록 갱신 + 새 대화면 첫 질문으로 제목
        if self.chat.needs_summary():
            self._summarize_async()                     # 응답 후 백그라운드에서 요약
        return " ".join(spoken_all)
