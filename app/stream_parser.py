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


# ---- 안전망: 모델이 [think:] 태그 없이 추론·도구 호출을 평문으로 써 버릴 때 말풍선·TTS 로 새지 않게 한다.
#  A) 도구 호출 문법   : 알려진도구이름(  → 예) datetime_info(action="now")
#  B) 계획 어투 + 도구 : 알려진 도구 이름이 들어 있고 '해야겠/사용해서/호출/써서/써야' 같은 계획 어투가 함께 있다.
#  사용자 질문을 되짚는 문장("시간을 묻는 질문이네요")만으로는 정상 대화와 구별이 안 돼 판정하지 않는다(오탐 방지).
PLAN_WORDS = ("해야겠", "사용해서", "사용해야", "사용할게", "사용하겠", "호출", "써서", "써야", "써볼게", "써 볼게", "이용해서", "이용해야", "실행해야", "실행해서", "확인해야겠", "찾아봐야", "찾아봐야겠")


# 모델이 프롬프트의 ReAct 예시 형식을 글로 따라 쓰는 경우: '(행동) calculator(1+1)', '[action] datetime_info(...)', '(관찰) 2' 처럼 라벨이 붙은 문장.
# 이런 문장은 사용자에게 할 말이 아니라 추론·도구 흉내이므로 생각 풍선으로 보낸다.
REACT_LABELS = ("행동", "관찰", "생각", "action", "observation", "thought", "think", "act", "observe")
FINAL_LABELS = ("최종", "최종 답", "답", "final", "answer")           # 사용자에게 할 최종 답에 붙인 라벨: 라벨만 떼고 말한다
REACT_LABEL_RE = re.compile(r"^\s*(?:\(\s*(?:" + "|".join(REACT_LABELS) + r")\s*\)|\[\s*(?:" + "|".join(REACT_LABELS) + r")\s*\])\s*[:：]?", re.IGNORECASE)

FINAL_LABEL_RE = re.compile(r"^\s*(?:\(\s*(?:" + "|".join(FINAL_LABELS) + r")\s*\)|\[\s*(?:" + "|".join(FINAL_LABELS) + r")\s*\])\s*[:：]?\s*", re.IGNORECASE)

# 도구 결과를 받기 전에 모델이 답을 지어내며 쓰는 자리표시자('지금 시각은 [time] 입니다.'). 이런 문장은 말하면 '지금 시각은 입니다.' 처럼 깨지므로 말하지 않는다.
PLACEHOLDER_WORDS = ("time", "date", "datetime", "result", "results", "value", "answer", "output", "response", "data", "weather", "temperature", "temp", "number", "name", "city", "place",
                     "current_time", "current_date", "now", "today", "sum", "total", "count", "price", "amount", "content", "text", "query", "tool_result", "calculation", "location")
PLACEHOLDER_RE = re.compile(r"\[\s*(?:" + "|".join(sorted(PLACEHOLDER_WORDS, key=len, reverse=True)) + r")\s*\]", re.IGNORECASE)


PLACEHOLDER_MARK = "\u2063"        # 보이지 않는 구분자(INVISIBLE SEPARATOR): 자리표시자가 있던 자리를 문장 안에 표시한다


MAX_TOOLCALL_BRACKET = 600     # '[이름(인자)]' 형태 도구 흉내는 이 길이까지 닫는 ']' 를 기다린다


def _bracket_call_head(text: str, i: int, tool_names) -> bool:
    """text[i] 가 '[' 이고 바로 뒤가 '알려진도구이름(' 이면 True (예: [click_element(selector="a")])."""
    if not tool_names:
        return False
    j = i + 1
    while j < len(text) and text[j] in " \t":
        j += 1
    for n in tool_names:
        if n and text.startswith(n, j):
            k = j + len(n)
            while k < len(text) and text[k] in " \t":
                k += 1
            if k < len(text) and text[k] == "(":
                return True
    return False


def _bracket_call_maybe_head(text: str, i: int, tool_names) -> bool:
    """아직 다 안 온 '[cl' 같은 꼬리가 도구 호출 머리일 가능성이 있는가(스트리밍 중 잘려 들어온 경우)."""
    if not tool_names:
        return False
    frag = text[i + 1:].lstrip(" \t")
    if "(" in frag or "[" in frag or "]" in frag:      # 이미 '(' 가 왔거나 새 '[' 가 시작됐으면 '아직 머리가 오는 중' 이 아니다(조각 크기에 따라 결과가 달라지지 않게)
        return False
    return any(n and n.startswith(frag) for n in tool_names)


def _broken_bracket_head(text: str, i: int, tool_names) -> bool:
    """'[도구이름' 까지만 쓰고 '(' 없이 다음 '[' 가 시작된 깨진 형태인가."""
    if not tool_names:
        return False
    j = text.find("[", i + 1)
    if j == -1:
        return False
    frag = text[i + 1:j].strip(" \t")
    if "(" in frag or "]" in frag:
        return False
    return any(n and n.startswith(frag) and len(frag) > 0 for n in tool_names)


def _match_close_bracket(text: str, i: int) -> int:
    """text[i]=='[' 에 짝이 맞는 ']' 의 위치(없으면 -1). 안의 '[ ]' 쌍과 따옴표 속 글자는 건너뛴다."""
    depth = 0
    quote = ""
    j = i
    while j < len(text):
        ch = text[j]
        if quote:
            if ch == "\\":
                j += 2
                continue
            if ch == quote:
                quote = ""
        elif ch in "\"'":
            quote = ch
        elif ch == "[":
            depth += 1
        elif ch == "]":
            depth -= 1
            if depth == 0:
                return j
        j += 1
    return -1


def has_placeholder(text: str) -> bool:
    """문장에 자리표시자 표식이 있는가(파서가 '[time]' 을 지우면서 남긴 것)."""
    return PLACEHOLDER_MARK in (text or "")


def looks_like_reasoning(text: str, tool_names) -> bool:
    """말이 아니라 추론·도구 계획·도구 호출 글이면 True. tool_names: 이 앱에 등록된 도구 이름들."""
    if not text:
        return False
    if REACT_LABEL_RE.match(text):                          # (행동)/(관찰)/(생각)/(최종)/[action] 같은 ReAct 라벨로 시작
        return True
    if not tool_names:
        return False
    names = [n for n in tool_names if n]
    for n in names:
        # A) 이름( 뒤에 인자 — 단어 경계를 지킨다(다른 단어의 일부는 제외)
        if re.search(r"(?<![A-Za-z0-9_])" + re.escape(n) + r"\s*\(", text):
            return True
    mentioned = [n for n in names if re.search(r"(?<![A-Za-z0-9_])" + re.escape(n) + r"(?![A-Za-z0-9_])", text)]
    if mentioned and any(w in text for w in PLAN_WORDS):
        return True
    return False


@dataclass
class Segment:
    text: str                                   # TTS/말풍선에 쓸 깨끗한 문장 (kind="think" 면 생각 풍선에 쓸 글)
    actions: List[dict] = field(default_factory=list)  # 이 문장 시작 시 실행할 동작
    kind: str = "say"                           # "say"(말) | "think"(생각 풍선)


class StreamParser:
    def __init__(self, tool_names=()):
        self.tool_names = tuple(tool_names)   # 이 앱에 등록된 도구 이름들(평문 추론 안전망에 쓴다)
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
            if c == "[" and _bracket_call_maybe_head(text, i, self.tool_names):
                self._raw_tail = text[i:]                       # '[click_el' 처럼 도구 호출 머리가 아직 오는 중: 다음 조각을 기다린다(조각 경계에 상관없이 같은 결과가 되게)
                break
            if c == "[" and _broken_bracket_head(text, i, self.tool_names):
                # '[click_element[...' 처럼 머리를 쓰다 말고 새 '[' 가 시작됐다: 깨진 대괄호이니 그 조각은 말로 흘리지 않고 버린다
                j = text.find("[", i + 1)
                i = j
                continue
            if c == "[" and _bracket_call_head(text, i, self.tool_names):
                # '[click_element(selector="a[href]")]' 처럼 도구 호출을 대괄호로 감싸 글로 쓴 것: 지우지 말고 통째로 남겨 '도구 흉내' 문장으로 판정한다
                end = _match_close_bracket(text, i)
                if end == -1:
                    if len(text) - i <= MAX_TOOLCALL_BRACKET:
                        self._raw_tail = text[i:]               # 아직 닫는 ']' 가 안 왔다: 다음 조각을 기다린다
                        break
                    out.append(c); i += 1; continue             # 너무 길면 포기하고 글자로 흘린다
                out.append(text[i + 1:end].strip())
                i = end + 1
                continue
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
                # 태그 형식이 아닌 대괄호
                raw = text[i:end + 1]
                if REACT_LABEL_RE.match(raw) or FINAL_LABEL_RE.match(raw):
                    out.append(raw)                          # '[action]' 같은 ReAct 라벨은 남겨 두어 그 문장이 생각으로 가게 한다
                elif PLACEHOLDER_RE.fullmatch(raw):
                    out.append(PLACEHOLDER_MARK)             # '[time]' 자리표시자: 표식을 남겨 그 문장을 말하지 않고 생각으로 돌린다
                # 그 밖의 대괄호는 글자로 취급하되 TTS용으로는 제거(모델이 만든 가짜 동작 태그 [smile] 등)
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
        text = FINAL_LABEL_RE.sub("", text, count=1).strip() or text           # '(최종) ...' 은 라벨만 떼고 말한다
        if not text:
            return None
        if has_placeholder(text):                              # 도구 결과를 받기 전에 지어낸 답('지금 시각은 [time] 입니다.'): 말하면 문장이 깨지므로 생각으로
            return Segment(text=text.replace(PLACEHOLDER_MARK, "[…]"), kind="think")
        if looks_like_reasoning(text, self.tool_names):        # 모델이 [think:] 를 안 쓰고 평문으로 추론했다: 말하지 않고 생각 풍선으로 보낸다
            return Segment(text=text, kind="think")             # 이 문장에 붙을 동작은 다음 말 문장을 위해 남겨 둔다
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


# ---- 도구 없이 지어내는 답 막기: 질문이 '지금 시각·날짜·계산·날씨·기기 상태'처럼 도구로만 정확히 알 수 있는 유형인데 도구를 부르지 않고 답했다.
# 키워드가 아주 분명한 유형만 다룬다(오탐을 피하려고). 반환: 그 질문에 꼭 필요한 도구 이름, 없으면 None.
_REQUIRED_TOOL_RULES = [
    # (도구, 질문에 이 중 하나가 있어야 함, 그리고)
    ("datetime_info", re.compile(r"(몇\s*시|몇\s*일|무슨\s*요일|며칠|지금\s*시간|현재\s*시간|지금\s*시각|현재\s*시각|오늘\s*(?:날짜|며칠|무슨)|what\s*time|today'?s?\s*date|current\s*time)", re.IGNORECASE)),
    ("weather", re.compile(r"(날씨|기온|몇\s*도야|비\s*(?:와|올|오나)|눈\s*(?:와|올|오나)|weather|temperature)", re.IGNORECASE)),
    ("system_status", re.compile(r"(배터리|메모리\s*(?:얼마|상태|사용)|저장\s*공간|와이파이|wifi|네트워크\s*상태|battery)", re.IGNORECASE)),
]
_MATH_RE = re.compile(r"(\d+\s*[-+*/x×÷^%]\s*\d+|\d+\s*(?:더하기|빼기|곱하기|나누기|제곱)\s*\d+|계산해|계산\s*해|얼마야\??$|\d+\s*은\?|\d+\s*는\?|sqrt|루트)", re.IGNORECASE)


def required_tool_for(question: str, tool_names) -> str | None:
    """질문에 정확히 답하려면 꼭 써야 하는 도구 이름(이 앱에 있는 것만). 해당 없으면 None."""
    q = question or ""
    names = set(tool_names or ())
    for tool, rx in _REQUIRED_TOOL_RULES:
        if tool in names and rx.search(q):
            return tool
    if "calculator" in names and _MATH_RE.search(q):
        return "calculator"
    return None


# ---- 저장된 옛 대화 정리: 한 줄 전체가 도구 호출 모양 글('[click_element(selector="x")]', '(행동) calculator(1+1)')인가.
# 모델에게 그대로 보이면 또 따라 쓰므로, 모델에게 보낼 때만 정상 문구로 바꿔 보인다. 줄 전체가 그 모양일 때만 참이라 '함수 f(x) 를 보세요' 같은 정상 글은 건드리지 않는다.
_FAKE_CALL_HEAD_RE = re.compile(
    r"^\s*(?:\(\s*(?:행동|관찰|생각|action|observation|thought|act|observe)\s*\)|\[\s*(?:action|act)\s*\])?\s*\[?\s*[A-Za-z_][A-Za-z0-9_]*\s*\(",
    re.IGNORECASE)


def is_fake_call_line(line: str) -> bool:
    m = _FAKE_CALL_HEAD_RE.match(line)
    if not m:
        return False
    depth, quote, j = 1, "", m.end()
    while j < len(line) and depth > 0:
        ch = line[j]
        if quote:
            if ch == "\\":
                j += 2
                continue
            if ch == quote:
                quote = ""
        elif ch in "\"'":
            quote = ch
        elif ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        j += 1
    if depth != 0:
        return False
    rest = line[j:].strip()
    return rest == "" or rest == "]"


def is_only_fake_tool_calls(text: str) -> bool:
    """text 의 비어 있지 않은 모든 줄이 도구 호출 모양 글이면 True (정상 글이 하나라도 섞이면 False)."""
    if not text:
        return False
    any_line = False
    for line in text.split("\n"):
        if not line.strip():
            continue
        if not is_fake_call_line(line):
            return False
        any_line = True
    return any_line


def tool_named_in(text: str, tool_names) -> str | None:
    """모델이 쓴 글(생각·흉내)에서 부르려던 도구 이름을 찾는다(가장 먼저 나온 것). 없으면 None.
    '도구를 부르려다 생각만 하고 끝난' 응답을 다시 요청할 때, 그 도구를 tool_choice 로 지정해 실제로 부르게 하려고 쓴다.
    이름은 영문 식별자 경계에서만 맞는 것으로 본다(예: 'read_file' 안의 'read' 는 아님)."""
    if not text or not tool_names:
        return None
    best, best_pos = None, None
    for n in tool_names:
        if not n:
            continue
        m = re.search(r"(?<![A-Za-z0-9_])" + re.escape(n) + r"(?![A-Za-z0-9_])", text)
        if m and (best_pos is None or m.start() < best_pos or (m.start() == best_pos and len(n) > len(best))):
            best, best_pos = n, m.start()
    return best
