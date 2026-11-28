"""스트리밍 토큰 -> (문장, 동작 목록) 변환기.

LLM 이 토큰 조각으로 내보내는 텍스트에서
  [expr:happy] [gest:nod]  형태의 인라인 태그를 뽑아내고,
  문장 단위로 끊어서 '이 문장을 읽기 시작할 때 실행할 동작들'을 함께 돌려준다.

토큰 경계에서 태그가 잘려 들어와도(예: "[ex" + "pr:happy]") 안전하게 처리한다.
"""
from __future__ import annotations
import re
from dataclasses import dataclass, field
from typing import Iterator, List

TAG_RE = re.compile(r"\[(expr|gest|motion):([A-Za-z0-9_\-]+)(?::([0-9.]+))?\]")
# 문장 끝: 마침표/물음표/느낌표/말줄임/줄바꿈 (뒤에 공백이나 끝)
SENT_END_RE = re.compile(r"(?<=[.!?。！？…~])\s+|\n+")
MAX_PENDING_TAG = 40  # '[' 이후 이 길이를 넘도록 ']'가 없으면 태그가 아니라고 본다


@dataclass
class Segment:
    text: str                                   # TTS/말풍선에 쓸 깨끗한 문장
    actions: List[dict] = field(default_factory=list)  # 이 문장 시작 시 실행할 동작


class StreamParser:
    def __init__(self):
        self._buf = ""                # 아직 문장으로 확정되지 않은 텍스트(태그 제거 후)
        self._raw_tail = ""           # 태그가 잘렸을 가능성이 있는 꼬리
        self._pending: List[dict] = []  # 다음 문장에 붙일 동작
        self._tool_actions: List[dict] = []

    # 도구 호출로 들어온 동작도 같은 큐를 쓴다 -> 다음 문장 시작과 동기화
    def add_action(self, act: dict):
        self._pending.append(act)

    @staticmethod
    def _tag_to_action(kind: str, name: str, val: str | None) -> dict:
        inten = float(val) if val else None
        if kind == "expr":
            return {"type": "expression", "name": name, "intensity": inten if inten is not None else 0.7}
        if kind == "gest":
            return {"type": "gesture", "name": name, "intensity": inten if inten is not None else 0.6}
        return {"type": "motion", "group": name, "index": int(inten) if inten else 0}

    def feed(self, chunk: str) -> Iterator[Segment]:
        text = self._raw_tail + chunk
        self._raw_tail = ""
        out = []
        i = 0
        while i < len(text):
            c = text[i]
            if c == "[":
                end = text.find("]", i)
                if end == -1:
                    # 닫는 괄호가 아직 안 옴: 태그일 수 있으니 꼬리로 보관
                    if len(text) - i <= MAX_PENDING_TAG:
                        self._raw_tail = text[i:]
                        break
                    out.append(c); i += 1; continue
                m = TAG_RE.fullmatch(text[i:end + 1])
                if m:
                    # 태그 앞까지의 글자로 문장이 끝났다면 먼저 내보낸다
                    self._buf += "".join(out); out = []
                    # 현재 버퍼가 비어있지 않다면, 이 태그는 '다음' 문장의 것
                    if self._buf.strip():
                        yield from self._drain(force=True)
                    self._pending.append(self._tag_to_action(*m.groups()))
                    i = end + 1
                    continue
                # 태그 형식이 아닌 대괄호: 글자로 취급하되 TTS용으로는 제거
                i = end + 1
                continue
            out.append(c); i += 1
        self._buf += "".join(out)
        yield from self._drain(force=False)

    def _drain(self, force: bool) -> Iterator[Segment]:
        while True:
            m = SENT_END_RE.search(self._buf)
            if not m:
                break
            sent, self._buf = self._buf[:m.start()], self._buf[m.end():]
            seg = self._make(sent + (self._buf[:0]))
            if seg:
                yield seg
        if force and self._buf.strip():
            seg = self._make(self._buf)
            self._buf = ""
            if seg:
                yield seg

    def _make(self, text: str) -> Segment | None:
        text = re.sub(r"\s+", " ", text).strip()
        if not text:
            return None
        seg = Segment(text=text, actions=self._pending)
        self._pending = []
        return seg

    def flush(self) -> Iterator[Segment]:
        if self._raw_tail:
            self._buf += self._raw_tail if not self._raw_tail.startswith("[") else ""
            self._raw_tail = ""
        yield from self._drain(force=True)
        # 마지막에 문장 없이 동작만 남은 경우(예: 끝에 [expr:neutral])
        if self._pending:
            yield Segment(text="", actions=self._pending)
            self._pending = []


def strip_tags(s: str) -> str:
    return re.sub(r"\s+", " ", TAG_RE.sub("", s)).strip()
