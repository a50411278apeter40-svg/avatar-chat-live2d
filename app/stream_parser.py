"""스트리밍 토큰 -> (문장, 동작 목록) 변환기.

LLM 이 토큰 조각으로 내보내는 텍스트에서
  [expr:happy] [gest:nod]  형태의 인라인 태그를 뽑아내고,
  문장 단위로 끊어서 '이 문장을 읽기 시작할 때 실행할 동작들'을 함께 돌려준다.

토큰 경계에서 태그가 잘려 들어와도(예: "[ex" + "pr:happy]") 안전하게 처리한다.

ReAct 추론: [think:한국어 추론 내용] 은 말(TTS·말풍선)이 아니라 '생각 풍선'에만 보인다.
  - 안에는 어떤 글자든 올 수 있다(닫는 ']' 까지). 길이 제한은 MAX_THINK 글자.
  - 생각은 Segment(kind="think") 로 따로 나온다. 말 문장 사이에 끼어 있으면 그 자리에서 문장을 먼저 끊는다.
"""
from __future__ import annotations
import re
from dataclasses import dataclass, field
from typing import Iterator, List

TAG_RE = re.compile(r"\[(expr|gest|motion):([A-Za-z0-9_\-]+)(?::([0-9.]+))?\]")
# 문장 끝: 마침표/물음표/느낌표/말줄임/줄바꿈 (뒤에 공백이나 끝)
SENT_END_RE = re.compile(r"(?<=[.!?。！？…~])\s+|\n+")
MAX_PENDING_TAG = 40  # '[' 이후 이 길이를 넘도록 ']'가 없으면 태그가 아니라고 본다
THINK_OPEN = "[think:"
MAX_THINK = 1200      # 생각 하나의 최대 길이(넘으면 거기서 잘라 낸다)


@dataclass
class Segment:
    text: str                                   # TTS/말풍선에 쓸 깨끗한 문장 (kind="think" 면 생각 풍선에 쓸 글)
    actions: List[dict] = field(default_factory=list)  # 이 문장 시작 시 실행할 동작
    kind: str = "say"                           # "say"(말) | "think"(생각 풍선)


class StreamParser:
    def __init__(self):
        self._buf = ""                # 아직 문장으로 확정되지 않은 텍스트(태그 제거 후)
        self._raw_tail = ""           # 태그가 잘렸을 가능성이 있는 꼬리
        self._pending: List[dict] = []  # 다음 문장에 붙일 동작
        self._tool_actions: List[dict] = []
        self._think: str | None = None   # None 이면 생각 밖, 문자열이면 '[think:' 이후를 모으는 중
        self._think_depth = 0            # 생각 안에서 열린 '[' 의 수(짝이 맞는 ']' 는 생각의 글자)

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
            # --- 생각을 모으는 중: 닫는 ']' 까지 전부 생각의 글자
            if self._think is not None:
                # 생각 안의 '[ ... ]' 쌍(예: a[0])은 짝을 세어 건너뛰고, 짝이 없는 ']' 에서 생각이 끝난다
                closed = False
                j = i
                while j < len(text):
                    ch = text[j]
                    if ch == "[":
                        self._think_depth += 1
                    elif ch == "]":
                        if self._think_depth == 0:
                            closed = True
                            break
                        self._think_depth -= 1
                    j += 1
                self._think += text[i:j]
                if not closed:
                    i = len(text)
                    if len(self._think) > MAX_THINK:                  # 닫히지 않은 채 너무 길면 거기서 끊는다
                        yield from self._emit_think()
                    break
                i = j + 1
                yield from self._emit_think()
                continue
            c = text[i]
            if c == "[" and text.startswith(THINK_OPEN, i):
                # 말 문장이 진행 중이면 먼저 확정해서, 생각이 말 사이에 끼어도 순서가 지켜지게 한다
                self._buf += "".join(out); out = []
                if self._buf.strip():
                    yield from self._drain(force=True)
                self._think = ""
                self._think_depth = 0
                i += len(THINK_OPEN)
                continue
            if c == "[" and THINK_OPEN.startswith(text[i:]) and len(text) - i < len(THINK_OPEN):
                self._raw_tail = text[i:]                              # "[thi" 처럼 태그 이름이 잘려 들어옴
                break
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

    def _emit_think(self) -> Iterator[Segment]:
        t = re.sub(r"\s+", " ", self._think or "").strip()
        self._think = None
        self._think_depth = 0
        if t:
            yield Segment(text=t, kind="think")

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
        if self._think is not None:                       # ']' 없이 끝난 생각도 버리지 않고 보여 준다
            yield from self._emit_think()
        if self._raw_tail:
            self._buf += self._raw_tail if not self._raw_tail.startswith("[") else ""
            self._raw_tail = ""
        yield from self._drain(force=True)
        # 마지막에 문장 없이 동작만 남은 경우(예: 끝에 [expr:neutral])
        if self._pending:
            yield Segment(text="", actions=self._pending)
            self._pending = []


THINK_RE = re.compile(r"\[think:(?:[^\[\]]|\[[^\[\]]*\])*\]?", re.S)


def strip_tags(s: str) -> str:
    return re.sub(r"\s+", " ", TAG_RE.sub("", THINK_RE.sub("", s))).strip()
