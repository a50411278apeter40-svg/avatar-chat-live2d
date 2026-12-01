"""LangChain + Gemini 3.5 스트리밍 에이전트.

- ChatGoogleGenerativeAI(model='gemma-4-26b-a4b-it') + bind_tools(아바타 도구)
- 토큰을 받는 즉시 StreamParser 로 넘겨 '문장 + 동작'을 콜백으로 내보낸다.
- 도구 호출이 나오면 실행하고 결과를 모델에 돌려준 뒤 이어서 스트리밍한다(최대 N회).
"""
from __future__ import annotations
import os
import threading
from typing import Callable, List, Optional

from langchain_core.messages import (AIMessage, AIMessageChunk, BaseMessage,
                                     HumanMessage, SystemMessage, ToolMessage)
from langchain_google_genai import ChatGoogleGenerativeAI

from avatar_tools import ModelCatalog, build_avatar_tools
from attachments import message_content, save_upload, make_thumbnail
from chat_history import ChatHistory, SUMMARY_SYSTEM
from conversations import ConversationStore
from extra_tools import build_extra_tools, SCREEN, work_dir
from more_tools import build_more_tools
from prompts import build_system_prompt
from stream_parser import Segment, StreamParser, strip_tags

DEFAULT_MODEL = os.environ.get("GEMINI_MODEL", "gemma-4-26b-a4b-it")
MAX_TOOL_ROUNDS = 12   # 화면 조작/브라우저는 여러 단계가 필요하다


def _text_of(chunk: AIMessageChunk) -> str:
    """Gemini 청크의 content(문자열 또는 파트 리스트)에서 텍스트만 뽑는다. thinking 파트는 제외."""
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


class AvatarAgent:
    def __init__(self, api_key: str, catalog: ModelCatalog, model: str = DEFAULT_MODEL,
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
        llm = ChatGoogleGenerativeAI(
            model=model, google_api_key=api_key, temperature=temperature,
            max_retries=2, streaming=True, thinking_level="minimal",
        )
        self.llm = llm.bind_tools(self._tools)
        # 요약 전용 모델(도구 없음, 낮은 온도)
        self._sum_llm = ChatGoogleGenerativeAI(model=model, google_api_key=api_key, temperature=0.2, max_retries=2, thinking_level="minimal")
        self.system = SystemMessage(content=build_system_prompt(catalog.name, catalog.describe()))
        self.screen = SCREEN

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
                     attachments: Optional[List[dict]] = None) -> str:
        """사용자 발화(+첨부 파일)를 보내고 스트리밍으로 답한다. on_segment 는 문장이 확정될 때마다 호출.
        이미지/영상/오디오 첨부는 멀티모달로 직접 보내고, 그 밖의 파일은 AI 가 read_uploaded_file 도구로 읽는다."""
        self._cancel.clear()
        self._busy = True
        try:
            return self._stream_reply(user_text, on_segment, on_token, attachments or [])
        finally:
            self._busy = False

    def _stream_reply(self, user_text, on_segment, on_token, atts) -> str:
        self._wait_summary()                           # 요약 중이면 끝날 때까지 잠깐 대기(기록 꼬임 방지)
        cid = self.store.current_id                    # 이 응답이 속한 대화(응답 중 전환은 막혀 있다)
        first_text = user_text
        content = message_content(user_text, atts) if atts else user_text
        self.chat.add(HumanMessage(content=content, additional_kwargs={"atts": atts, "shown": user_text} if atts else {}))
        self._parser = StreamParser()
        spoken_all: List[str] = []

        def emit(seg: Segment):
            if seg.text:
                spoken_all.append(seg.text)
            on_segment(seg)

        for _round in range(MAX_TOOL_ROUNDS + 1):
            msgs = [self.system] + self.chat.for_model()
            final: Optional[AIMessageChunk] = None
            for chunk in self.llm.stream(msgs):
                if self._cancel.is_set():
                    break
                final = chunk if final is None else final + chunk
                t = _text_of(chunk)
                if t:
                    if on_token:
                        on_token(t)
                    for seg in self._parser.feed(t):
                        emit(seg)
            if self._cancel.is_set() or final is None:
                break

            calls = getattr(final, "tool_calls", None) or []
            self.chat.add(AIMessage(content=final.content, tool_calls=calls))
            if not calls:
                break
            # 도구 실행 -> 결과를 돌려주고 모델이 이어서 말하게 한다
            for call in calls:
                tool = self._tool_map.get(call["name"])
                try:
                    res = tool.invoke(call["args"]) if tool else f"알 수 없는 도구 {call['name']}"
                except Exception as e:  # 잘못된 인자 등은 모델에게 알려주어 스스로 고치게 한다
                    res = f"도구 오류: {e}"
                # 화면 조작 도구는 [텍스트, 이미지] 리스트를 돌려준다 -> Gemini 가 화면을 볼 수 있게 그대로 전달
                content = res if isinstance(res, list) else str(res)
                self.chat.add(ToolMessage(content=content, tool_call_id=call["id"], name=call["name"]))
                self._trim_old_images()

        for seg in self._parser.flush():
            emit(seg)
        self._parser = None
        self.chat.commit()                              # 한 턴 끝: 상태 저장
        self.store.touch(cid, len(self.chat.messages), first_text)       # 목록 갱신 + 새 대화면 첫 질문으로 제목
        if self.chat.needs_summary():
            self._summarize_async()                     # 응답 후 백그라운드에서 요약
        return " ".join(spoken_all)
