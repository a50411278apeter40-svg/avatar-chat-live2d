"""대화기록 관리: 전체 파일 저장 + 길어지면 자동 요약 + 시작 시 복원.

파일 구성 (exe 옆 history/ 폴더)
  history/log.jsonl      : 모든 메시지를 한 줄씩 영구 보관 (append-only, 지우지 않음)
  history/state.json     : 현재 모델에게 보내는 '요약 + 최근 대화' 상태 (원자적 교체 저장)
  history/summaries.jsonl: 요약이 만들어질 때마다의 기록

핵심 규칙
  - 요약/복원 경계는 항상 '사용자 발화(HumanMessage)' 앞에서만 자른다.
    (AI 도구호출 <-> ToolMessage 짝이 끊기면 Gemini 가 400 오류를 내기 때문)
  - 스크린샷/미디어 이미지는 용량 때문에 파일에는 텍스트 표시만 남긴다.
"""
from __future__ import annotations

import json
import os
import threading
import time
from pathlib import Path
from typing import Callable, List, Optional

from langchain_core.messages import (AIMessage, BaseMessage, HumanMessage, SystemMessage, ToolMessage)

SUMMARY_PREFIX = "[이전 대화 요약]\n"

# 한글은 글자당 약 1토큰, 영어는 약 0.3토큰 -> 보수적으로 글자수 기반 추정
TRIGGER_CHARS = 36000      # 이 길이를 넘으면 요약 시작
KEEP_RECENT_TURNS = 4      # 요약하지 않고 원문 유지할 최근 '턴'(사용자 발화 단위) 수
MAX_SUMMARY_CHARS = 4500   # 요약문 최대 길이
IMAGE_COST_CHARS = 1200    # 이미지 1장의 대략적 비용(글자 환산)


# ------------------------------------------------------------------ 직렬화
def _strip_media(content):
    """파일/요약용: 이미지·오디오 base64 는 빼고 텍스트 표시만 남긴다."""
    if isinstance(content, str):
        return content
    out = []
    for p in content or []:
        if isinstance(p, str):
            out.append(p)
        elif isinstance(p, dict):
            t = p.get("type")
            if t == "text":
                out.append(p.get("text", ""))
            elif t == "image_url":
                out.append("[이미지]")
            elif t in ("audio", "video", "image", "file"):
                out.append(f"[{t}]")
    return " ".join(x for x in out if x)


def msg_to_dict(m: BaseMessage) -> dict:
    d = {"t": time.strftime("%Y-%m-%d %H:%M:%S"), "content": _strip_media(m.content)}
    if isinstance(m, HumanMessage):
        d["role"] = "user"
        atts = (getattr(m, "additional_kwargs", None) or {}).get("atts")
        if atts:
            d["atts"] = atts                       # 업로드한 파일 정보(이름·경로·종류). 이미지 데이터 자체는 파일로 따로 있다.
        if (getattr(m, "additional_kwargs", None) or {}).get("shown"):
            d["shown"] = m.additional_kwargs["shown"]     # 화면에 보이는 원래 글(첨부 안내 문구를 뺀 것)
    elif isinstance(m, AIMessage):
        d["role"] = "ai"
        if getattr(m, "tool_calls", None):
            d["tool_calls"] = [{"name": c["name"], "args": c.get("args", {}), "id": c["id"]} for c in m.tool_calls]
    elif isinstance(m, ToolMessage):
        d["role"] = "tool"
        d["tool_call_id"] = m.tool_call_id
        d["name"] = getattr(m, "name", None)
        d["content"] = d["content"][:1500]          # 상태 저장용으로는 도구 결과를 잘라 보관
    elif isinstance(m, SystemMessage):
        d["role"] = "system"
    else:
        d["role"] = "other"
    return d


def dict_to_msg(d: dict) -> Optional[BaseMessage]:
    r, c = d.get("role"), d.get("content", "")
    if r == "user":
        atts = d.get("atts") or []
        if atts:
            # 복원할 때는 영상·오디오·이미지를 다시 인코딩하지 않는다(시작이 느려지고 토큰이 크게 든다).
            # 첨부 이름만 글로 남기고, 다시 볼 필요가 있으면 AI 가 media_read / read_uploaded_file 로 열어 본다.
            shown = d.get("shown") or c
            names = ", ".join(a.get("name", "?") for a in atts)
            note = f"{shown}\n[이전에 올린 파일: {names} — 다시 봐야 하면 media_read 또는 read_uploaded_file 도구를 쓰세요]"
            return HumanMessage(content=note, additional_kwargs={"atts": atts, "shown": shown})
        return HumanMessage(content=c)
    if r == "ai":
        calls = [{"name": x["name"], "args": x.get("args", {}), "id": x["id"], "type": "tool_call"}
                 for x in d.get("tool_calls", [])]
        return AIMessage(content=c, tool_calls=calls)
    if r == "tool":
        return ToolMessage(content=c, tool_call_id=d.get("tool_call_id", ""), name=d.get("name"))
    return None


def estimate_chars(messages: List[BaseMessage]) -> int:
    n = 0
    for m in messages:
        c = m.content
        if isinstance(c, str):
            n += len(c)
        else:
            for p in c or []:
                if isinstance(p, str):
                    n += len(p)
                elif isinstance(p, dict):
                    if p.get("type") == "text":
                        n += len(p.get("text", ""))
                    elif p.get("type") in ("image_url", "image"):
                        n += IMAGE_COST_CHARS
                    elif p.get("type") in ("audio", "video"):
                        n += IMAGE_COST_CHARS * 3
        for tc in getattr(m, "tool_calls", None) or []:
            n += len(json.dumps(tc.get("args", {}), ensure_ascii=False)) + 30
    return n


def sanitize(messages: List[BaseMessage]) -> List[BaseMessage]:
    """짝이 맞지 않는 도구 호출/결과를 제거하고, 반드시 사용자 발화로 시작하게 만든다.
    (복원 파일이 중간에 끊겼거나 수동 편집돼도 Gemini 400 오류가 나지 않게 하는 안전망)"""
    out: List[BaseMessage] = []
    i = 0
    while i < len(messages):
        m = messages[i]
        if isinstance(m, AIMessage) and getattr(m, "tool_calls", None):
            ids = {c["id"] for c in m.tool_calls}
            j, got = i + 1, set()
            res: List[BaseMessage] = []
            while j < len(messages) and isinstance(messages[j], ToolMessage):
                if messages[j].tool_call_id in ids:
                    got.add(messages[j].tool_call_id)
                res.append(messages[j])
                j += 1
            if got == ids:
                out.append(m)
                out.extend(res)
            i = j
            continue
        if isinstance(m, ToolMessage):      # 고아 ToolMessage
            i += 1
            continue
        out.append(m)
        i += 1
    while out and not isinstance(out[0], HumanMessage):
        out.pop(0)
    return out


# ------------------------------------------------------------------ 본체
def _clean_fake_call(m: BaseMessage) -> BaseMessage:
    """옛 대화에 저장된 '[click_element(...)]' 같은 도구 흉내 AI 메시지는 모델에게 그대로 보이면 또 따라 쓴다: 모델에게는 정상 문구로 바꿔 보인다(저장 파일은 그대로)."""
    if isinstance(m, AIMessage) and isinstance(m.content, str) and not getattr(m, "tool_calls", None):
        from stream_parser import is_only_fake_tool_calls
        if is_only_fake_tool_calls(m.content):
            return AIMessage(content="(도구를 사용했어요)")
    return m


def _label_tool_results(msgs: List[BaseMessage]) -> List[BaseMessage]:
    """도구 결과(ToolMessage) 앞에 '다음은 이름 에 인자=값 를 넣어 실행한 결과예요.' 를 붙인 사본을 돌려준다(저장된 기록은 바꾸지 않는다).
    서버는 tool_call_id·name 을 모델에 넘기지 않아, 도구를 동시에 여러 개(또는 같은 도구를 인자만 바꿔) 부르면 결과가 어느 호출의 것인지 모델이 순서로만 짐작한다.
    괄호·대괄호를 쓰지 않는 평문이라 모델이 따라 말해도 도구 호출 글로 오인되지 않는다. 결과가 이미지 등 리스트면 첫 글자 파트 앞에만 붙인다."""
    calls = {}
    for m in msgs:
        if isinstance(m, AIMessage):
            for c in (getattr(m, "tool_calls", None) or []):
                calls[c.get("id")] = (c.get("name", ""), c.get("args") or {})
    out: List[BaseMessage] = []
    for m in msgs:
        if isinstance(m, ToolMessage) and m.tool_call_id in calls and m.name != "_unlabeled":
            name, args = calls[m.tool_call_id]
            parts = []
            for k, v in args.items():
                t = str(v).replace("\n", " ")
                parts.append(f"{k}={t[:40] + '…' if len(t) > 40 else t}")
            label = "다음은 " + name + (" 에 " + ", ".join(parts) if parts else "") + " 를 넣어 실행한 결과예요.\n"
            c = m.content
            if isinstance(c, str):
                if not c.startswith("다음은 "):
                    m = ToolMessage(content=label + c, tool_call_id=m.tool_call_id, name=m.name)
            elif isinstance(c, list) and c:
                nc, done = [], False
                for part in c:
                    if not done and isinstance(part, dict) and part.get("type") == "text":
                        nc.append({**part, "text": label + str(part.get("text", ""))}); done = True
                    elif not done and isinstance(part, str):
                        nc.append(label + part); done = True
                    else:
                        nc.append(part)
                m = ToolMessage(content=nc, tool_call_id=m.tool_call_id, name=m.name)
        out.append(m)
    return out


class ChatHistory:
    def __init__(self, folder: Path, summarizer: Optional[Callable[[str, str], str]] = None):
        """summarizer(이전요약, 새로 요약할 대화 텍스트) -> 새 요약문"""
        self.dir = Path(folder)
        self.dir.mkdir(parents=True, exist_ok=True)
        self.log_path = self.dir / "log.jsonl"
        self.state_path = self.dir / "state.json"
        self.sum_path = self.dir / "summaries.jsonl"
        self.summarizer = summarizer
        self.lock = threading.RLock()
        self.summary: str = ""                       # 현재까지의 누적 요약
        self.messages: List[BaseMessage] = []        # 모델에게 보내는 '최근 원문' 대화
        self.total_logged = 0
        self.summarized_turns = 0
        self.fail_count = 0                          # 연속 요약 실패 횟수

    def _log_error(self, msg: str):
        try:
            with open(self.dir / "errors.log", "a", encoding="utf-8") as f:
                f.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}\n")
        except Exception:
            pass

    # ---- 저장
    def _append_log(self, m: BaseMessage):
        try:
            with open(self.log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(msg_to_dict(m), ensure_ascii=False) + "\n")
                f.flush()
            self.total_logged += 1
        except Exception:
            pass

    def _save_state(self):
        data = {"version": 1, "saved": time.strftime("%Y-%m-%d %H:%M:%S"), "summary": self.summary,
                "summarized_turns": self.summarized_turns,
                "messages": [msg_to_dict(m) for m in self.messages]}
        tmp = self.state_path.with_suffix(".tmp")
        try:
            tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self.state_path)        # 원자적 교체: 저장 중 종료돼도 기존 파일 유지
        except Exception:
            pass

    def add(self, m: BaseMessage):
        with self.lock:
            self.messages.append(m)
            self._append_log(m)

    def commit(self):
        """한 턴이 끝났을 때 호출: 상태 저장."""
        with self.lock:
            self._save_state()

    # ---- 복원
    def load(self) -> int:
        """저장된 상태를 불러온다. 상태 파일이 깨졌으면 log.jsonl 에서 복구한다. 복원한 메시지 수를 반환."""
        with self.lock:
            if self.state_path.exists():
                try:
                    d = json.loads(self.state_path.read_text(encoding="utf-8"))
                    self.summary = d.get("summary", "")
                    self.summarized_turns = int(d.get("summarized_turns", 0))
                    msgs = [dict_to_msg(x) for x in d.get("messages", [])]
                    self.messages = sanitize([m for m in msgs if m])
                    self.total_logged = self._count_log()
                    return len(self.messages)
                except Exception:
                    pass
            return self._recover_from_log()

    def _count_log(self) -> int:
        try:
            with open(self.log_path, "rb") as f:
                return sum(1 for _ in f)
        except Exception:
            return 0

    def _recover_from_log(self) -> int:
        if not self.log_path.exists():
            return 0
        msgs: List[BaseMessage] = []
        try:
            with open(self.log_path, encoding="utf-8") as f:
                for line in f:
                    try:
                        m = dict_to_msg(json.loads(line))
                        if m:
                            msgs.append(m)
                    except Exception:
                        continue            # 한 줄이 깨져도 나머지는 복구
        except Exception:
            return 0
        self.total_logged = len(msgs)
        self.messages = sanitize(msgs[-60:])
        return len(self.messages)

    # ---- 모델 입력
    def for_model(self) -> List[BaseMessage]:
        with self.lock:
            msgs = _label_tool_results([_clean_fake_call(m) for m in self.messages])
            if self.summary:
                head = [HumanMessage(content=SUMMARY_PREFIX + self.summary),
                        AIMessage(content="네, 이전 대화 내용을 기억하고 있어요.")]
                return head + msgs
            return msgs

    def clear(self, keep_log: bool = True):
        with self.lock:
            self.summary, self.messages, self.summarized_turns = "", [], 0
            self._save_state()
            if not keep_log and self.log_path.exists():
                self.log_path.unlink()

    # ---- 요약
    def _turn_starts(self) -> List[int]:
        return [i for i, m in enumerate(self.messages) if isinstance(m, HumanMessage)]

    def needs_summary(self) -> bool:
        with self.lock:
            return (estimate_chars(self.messages) + len(self.summary) > TRIGGER_CHARS
                    and len(self._turn_starts()) > KEEP_RECENT_TURNS)

    def summarize_if_needed(self) -> bool:
        """길어졌으면 오래된 턴들을 요약으로 접는다. 요약했으면 True."""
        with self.lock:
            if not self.needs_summary() or not self.summarizer:
                return False
            starts = self._turn_starts()
            cut = starts[-KEEP_RECENT_TURNS]                 # 최근 N턴은 원문 유지, 그 앞까지 요약
            old, keep = self.messages[:cut], self.messages[cut:]
            if not old:
                return False
            transcript = self._transcript(old)
            prev = self.summary

        try:                                                 # LLM 호출은 락 밖에서
            new_summary = (self.summarizer(prev, transcript) or "").strip()
        except Exception as e:
            new_summary = ""
            self._log_error(f"요약 실패: {type(e).__name__}: {str(e)[:300]}")
        if not new_summary:
            # 요약 실패: 일시적 오류일 수 있으니 원문을 그대로 두고 다음 턴에 재시도한다.
            # 연속 3회 실패하고 한도의 2배를 넘었을 때만, 모델 입력 폭주를 막기 위해 발췌로 접는다.
            # (원문은 log.jsonl 에 영구 보관되어 있으므로 기록 자체는 사라지지 않는다)
            with self.lock:
                self.fail_count += 1
                if self.fail_count < 3 or estimate_chars(self.messages) <= TRIGGER_CHARS * 2:
                    return False
                new_summary = (prev + "\n" + self._fallback_digest(old)).strip()
        self.fail_count = 0

        new_summary = new_summary[-MAX_SUMMARY_CHARS:] if len(new_summary) > MAX_SUMMARY_CHARS else new_summary
        with self.lock:
            self.summary = new_summary
            self.messages = sanitize(self.messages[len(old):]) if self.messages[:len(old)] == old else sanitize(keep)
            self.summarized_turns += sum(1 for m in old if isinstance(m, HumanMessage))
            try:
                with open(self.sum_path, "a", encoding="utf-8") as f:
                    f.write(json.dumps({"t": time.strftime("%Y-%m-%d %H:%M:%S"), "turns": self.summarized_turns,
                                        "summary": new_summary}, ensure_ascii=False) + "\n")
            except Exception:
                pass
            self._save_state()
        return True

    @staticmethod
    def _transcript(msgs: List[BaseMessage], limit_per_msg: int = 900) -> str:
        lines = []
        for m in msgs:
            text = _strip_media(m.content).strip()
            if isinstance(m, HumanMessage):
                lines.append(f"사용자: {text[:limit_per_msg]}")
            elif isinstance(m, AIMessage):
                if text:
                    lines.append(f"AI: {text[:limit_per_msg]}")
                for c in getattr(m, "tool_calls", None) or []:
                    a = json.dumps(c.get("args", {}), ensure_ascii=False)
                    lines.append(f"AI(도구호출): {c['name']} {a[:200]}")
            elif isinstance(m, ToolMessage):
                lines.append(f"도구결과({getattr(m, 'name', '')}): {text[:400]}")
        return "\n".join(lines)

    @staticmethod
    def _fallback_digest(msgs: List[BaseMessage]) -> str:
        users = [_strip_media(m.content)[:120] for m in msgs if isinstance(m, HumanMessage)]
        return "(자동 요약 실패로 발췌) 사용자 요청들: " + " / ".join(users[-12:])


SUMMARY_SYSTEM = (
    "너는 대화 요약기다. 아래 '기존 요약'과 '새 대화'를 합쳐 하나의 한국어 요약으로 갱신하라.\n"
    "반드시 보존: 사용자의 이름/선호/약속/목표, 진행 중인 작업과 현재 상태, 만든/수정한 파일 경로, "
    "중요한 결정과 이유, 아직 끝나지 않은 일, 사용자가 시킨 규칙.\n"
    "버려도 됨: 인사, 잡담, 도구의 긴 출력 원문, 이미 끝난 사소한 시도, 반복.\n"
    f"형식: 간결한 항목 나열, 최대 {MAX_SUMMARY_CHARS}자. 요약문만 출력하고 다른 말은 하지 마라."
)
