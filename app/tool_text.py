"""글로 쓴 도구 호출(<tool_call>{...}</tool_call>)을 다루는 모듈.

왜 필요한가: 이 서버(HF Space)는 모델에게 tools 를 채팅 템플릿으로 넘기고 모델의 네이티브 호출 토큰을 파싱해 tool_calls 로 돌려주는데,
실서버 시험에서 같은 요청 5번 모두 모델이 추론만 하고 tool_calls 가 빈 채로 끝났다(서버 파싱 경로가 불안정).
반면 도구 목록을 시스템 프롬프트에 적고 '<tool_call>{"name":..., "arguments":{...}}</tool_call>' 글로 내게 하면
49개 전체 도구로 8/8, 연속 호출(시각→계산, 날씨→파일 저장)도 성공했다. LangChain 의 텍스트 기반 ReAct 와 같은 원리다.

구성:
- tool_catalog_text(tools): 도구 49개를 한 줄씩 압축한 목록(JSON 정의의 약 40%).
- TOOL_CALL_RULES: 시스템 프롬프트에 붙이는 호출 규칙.
- ToolCallFilter: 스트림에서 <tool_call> 블록을 걷어내 호출로 모으고 나머지 글만 파서에 넘긴다(조각 경계에서 쪼개져도 같은 결과).
- parse_tool_calls(text): 완성된 글에서 호출을 뽑는다(닫는 태그 없이 잘린 것·arguments 가 문자열인 것을 복구).
- result_message(...): 도구 결과를 모델에게 돌려줄 user 메시지 글('role:tool' 은 서버가 불안정해서 쓰지 않는다: 결과를 무시하고 지어냄).
"""
from __future__ import annotations

import json
import re
from typing import Iterator, List, Tuple

# 서버(HF Space)는 비스트리밍 응답에서는 clean_model_output 으로 지우지만 스트리밍 응답에는 Gemma 의 턴 종료 토큰 '<turn|>' 을 그대로 흘린다(실서버 확인).
# 그대로 두면 말풍선·TTS·생각 풍선에 '<turn|>' 이 찍힌다. 조각 경계에서 쪼개져 와도(예: '<turn' + '|>') 지우려고 필터가 꼬리를 보류한다.
SPECIAL_TOKENS = ("<turn|>", "<|turn>", "<end_of_turn>", "<start_of_turn>", "<eos>", "<bos>", "<channel|>", "<|channel>")
OPEN = "<tool_call>"
CLOSE = "</tool_call>"

TOOL_CALL_RULES = (
    "\n\n## 도구 호출 방법 (반드시 지키세요)\n"
    "- 도구가 필요하면 다른 말 없이 <tool_call>{\"name\": \"도구이름\", \"arguments\": {\"인자\": 값}}</tool_call> 만 출력하세요. arguments 는 항상 JSON 객체입니다.\n"
    "- 한 번에 여러 개가 필요하면 <tool_call> 블록을 여러 개 연달아 쓰세요.\n"
    "- 도구 결과는 '도구 결과:' 로 시작하는 메시지로 돌아옵니다. 결과를 보고 더 필요하면 또 도구를 부르고, 충분하면 사용자에게 한국어로 답하세요.\n"
    "- 결과에 없는 값은 지어내지 마세요. 도구가 필요한 질문은 반드시 도구를 먼저 부르세요.\n"
    "- 도구가 필요 없는 대화는 도구 없이 그냥 답하세요."
)


def tool_catalog_text(tools: List[dict]) -> str:
    """도구 정의(OpenAI 형식 dict 목록)를 한 줄 요약 목록으로. 이름(인자:타입, *는 필수): 설명."""
    lines = []
    for t in tools:
        f = t.get("function", t)
        params = f.get("parameters") or {}
        props = params.get("properties") or {}
        req = set(params.get("required") or [])
        args = ", ".join(k + ("*" if k in req else "") + ":" + str((v or {}).get("type", "string")) for k, v in props.items())
        desc = str(f.get("description", "")).replace("\n", " ").strip()
        lines.append(f"- {f.get('name')}({args}): {desc}")
    return "\n".join(lines)


def system_addendum(tools: List[dict]) -> str:
    """시스템 프롬프트 끝에 붙일 도구 목록 + 호출 규칙."""
    if not tools:
        return ""
    return "\n\n## 사용할 수 있는 도구 (이름(인자:타입, *는 필수): 설명)\n" + tool_catalog_text(tools) + TOOL_CALL_RULES


# ---------------------------------------------------------------- 파싱

_BLOCK_RE = re.compile(r"<tool_call>\s*(.*?)\s*(?:</tool_call>|$)", re.DOTALL | re.IGNORECASE)


def _repair_json(raw: str):
    """잘리거나 느슨한 JSON 을 가능한 만큼 복구한다. 실패하면 None."""
    raw = raw.strip()
    if not raw:
        return None
    for cand in (raw, raw + "}", raw + "}}", raw + '"}', raw + '"}}', raw + "\"}}"):
        try:
            v = json.loads(cand)
            if isinstance(v, dict):
                return v
        except Exception:
            pass
    # 따옴표 없는 키: {name: x} 형태
    try:
        fixed = re.sub(r'([{,]\s*)([A-Za-z_][A-Za-z0-9_]*)\s*:', r'\1"\2":', raw)
        v = json.loads(fixed)
        if isinstance(v, dict):
            return v
    except Exception:
        pass
    return None


def _normalize_args(name: str, args, tool_params: dict | None = None) -> dict:
    """arguments 가 문자열이거나 비어 있으면 도구의 첫 필수(없으면 첫 글자) 인자로 옮긴다."""
    if isinstance(args, dict):
        return args
    if isinstance(args, str):
        s = args.strip()
        if s.startswith("{"):
            v = _repair_json(s)
            if isinstance(v, dict):
                return v
        key = None
        if tool_params:
            req = tool_params.get("required") or []
            props = tool_params.get("properties") or {}
            if req:
                key = req[0]
            else:
                for k, p in props.items():
                    if (p or {}).get("type") == "string":
                        key = k
                        break
        return {key or "input": s}
    return {}


def parse_tool_calls(text: str, tool_defs: dict | None = None) -> Tuple[List[dict], bool]:
    """글에서 호출을 뽑는다. 반환: ([{name, args}], 끊김 여부).
    닫는 태그가 없거나 JSON 이 완성되지 않은 마지막 블록은 '끊김'(broken)으로 표시해 실행하지 않게 한다.
    tool_defs: {도구이름: parameters(JSON Schema)} — 문자열 arguments 를 알맞은 인자로 옮길 때 쓴다."""
    calls: List[dict] = []
    broken = False
    for m in _BLOCK_RE.finditer(strip_special(text or "")):
        body = m.group(1)
        closed = m.group(0).lower().rstrip().endswith(CLOSE)
        try:
            v = json.loads(body)
            ok = isinstance(v, dict)
        except Exception:
            v, ok = None, False
        if not ok:
            v = _repair_json(body)
            if not closed:
                broken = True          # 닫는 태그도 없고 JSON 도 깨졌다: 토큰 한도로 끊긴 것이다
                continue
        if not isinstance(v, dict) or not v.get("name"):
            continue
        if not closed and not ok:
            broken = True
            continue
        name = str(v["name"]).strip()
        params = (tool_defs or {}).get(name)
        args = _normalize_args(name, v.get("arguments", v.get("args", v.get("parameters", {}))), params)
        calls.append({"name": name, "args": args})
    return calls, broken


def strip_special(text: str) -> str:
    """서버가 스트리밍에서 흘린 Gemma 특수 토큰을 지운다."""
    for t in SPECIAL_TOKENS:
        text = text.replace(t, "")
    return text


def strip_calls(text: str) -> str:
    """글에서 <tool_call> 블록(닫히지 않은 꼬리 포함)을 지운 나머지."""
    return _BLOCK_RE.sub("", strip_special(text or "")).strip()


def result_message(results: List[Tuple[str, dict, str]]) -> str:
    """도구 결과들을 모델에게 돌려줄 user 메시지 글. results: [(이름, 인자, 결과)].
    서버가 tool_call_id 를 모델에 넘기지 않으므로 어느 호출의 결과인지 글에 적는다(괄호·대괄호 없이)."""
    parts = []
    for name, args, res in results:
        a = ", ".join(f"{k}={str(v)[:40]}" for k, v in (args or {}).items())
        head = f"{name}" + (f" 에 {a} 를 넣어 실행한 결과" if a else " 실행 결과")
        parts.append(f"{head}:\n{res}")
    return "도구 결과:\n" + "\n\n".join(parts)


# ---------------------------------------------------------------- 스트림 걸러내기

class ToolCallFilter:
    """스트림 조각에서 <tool_call>...</tool_call> 블록을 걷어내 모으고, 블록 밖 글만 돌려준다.
    조각이 어디서 끊겨도(예: '<tool_' + 'call>') 결과가 같다. 닫히지 않은 블록은 flush 때 raw 로 돌려준다(끊김 판정용)."""

    def __init__(self):
        self._buf = ""           # 아직 판정이 안 끝난 꼬리
        self._inside = False
        self._block = ""
        self._held = ""                  # 특수 토큰의 앞부분일 수 있어 보류 중인 꼬리
        self.blocks: List[str] = []      # 완성된 블록의 속(JSON 글)
        self.dangling = ""               # flush 때 닫히지 않은 블록의 속

    def feed(self, chunk: str) -> str:
        return self._strip_special(self._feed(chunk))

    def _strip_special(self, text: str) -> str:
        """블록 밖 글에서 특수 토큰을 지운다. 토큰의 앞부분으로 끝나는 꼬리는 다음 조각을 기다리려 보류한다."""
        text = self._held + text
        self._held = ""
        for t in SPECIAL_TOKENS:
            text = text.replace(t, "")
        keep = 0
        for k in range(min(max(len(t) for t in SPECIAL_TOKENS) - 1, len(text)), 0, -1):
            tail = text[-k:]
            if any(t.startswith(tail) for t in SPECIAL_TOKENS):
                keep = k
                break
        if keep:
            self._held = text[-keep:]
            text = text[:-keep]
        return text

    def _feed(self, chunk: str) -> str:
        self._buf += chunk
        out = []
        while True:
            if not self._inside:
                i = self._buf.lower().find(OPEN)
                if i >= 0:
                    out.append(self._buf[:i])
                    self._buf = self._buf[i + len(OPEN):]
                    self._inside = True
                    self._block = ""
                    continue
                # 꼬리가 '<tool_call>' 의 앞부분일 수 있으면 남겨 둔다
                keep = 0
                low = self._buf.lower()
                for k in range(min(len(OPEN) - 1, len(low)), 0, -1):
                    if OPEN.startswith(low[-k:]):
                        keep = k
                        break
                out.append(self._buf[:len(self._buf) - keep])
                self._buf = self._buf[len(self._buf) - keep:]
                break
            else:
                i = self._buf.lower().find(CLOSE)
                if i >= 0:
                    self._block += self._buf[:i]
                    self.blocks.append(self._block.strip())
                    self._buf = self._buf[i + len(CLOSE):]
                    self._inside = False
                    self._block = ""
                    continue
                keep = 0
                low = self._buf.lower()
                for k in range(min(len(CLOSE) - 1, len(low)), 0, -1):
                    if CLOSE.startswith(low[-k:]):
                        keep = k
                        break
                self._block += self._buf[:len(self._buf) - keep]
                self._buf = self._buf[len(self._buf) - keep:]
                break
        return "".join(out)

    def flush(self) -> str:
        rest = ""
        if self._inside:
            self.dangling = (self._block + self._buf).strip()
        else:
            rest = self._strip_special(self._buf)
        rest += self._held                 # 끝까지 특수 토큰이 완성되지 않은 꼬리는 그냥 글이다
        self._held = ""
        self._buf = ""
        self._inside = False
        self._block = ""
        return rest


# ---------------------------------------------------------------- 저장 형식 → 서버로 보낼 글 형식

def calls_to_text(calls: List[dict], lead: str = "") -> str:
    """호출 목록을 모델이 낸 것과 같은 글(<tool_call>{...}</tool_call> 연달아)로. lead 는 호출 앞의 글."""
    body = "".join(OPEN + json.dumps({"name": c.get("name"), "arguments": c.get("args") or {}}, ensure_ascii=False) + CLOSE for c in calls)
    return (lead.strip() + "\n" if lead and lead.strip() else "") + body


def to_text_protocol(msgs):
    """저장된 메시지(AIMessage.tool_calls + ToolMessage)를 서버로 보낼 글 형식으로 바꾼 사본을 돌려준다(저장 기록은 안 바뀐다).
    - AIMessage(tool_calls=[...]) → 같은 내용을 <tool_call> 글로 쓴 AIMessage(tool_calls 없음)
    - 연속한 ToolMessage → 하나의 HumanMessage('도구 결과: ...')
    서버는 role:tool 을 불안정하게 처리하고(결과를 무시하고 지어냄) 네이티브 호출 파싱도 불안정해서 이 글 형식을 쓴다."""
    from langchain_core.messages import AIMessage, HumanMessage, ToolMessage
    call_of = {}                                  # id → (이름, 인자)
    out = []
    i = 0
    n = len(msgs)
    while i < n:
        m = msgs[i]
        if isinstance(m, AIMessage) and getattr(m, "tool_calls", None):
            for c in m.tool_calls:
                call_of[c.get("id")] = (c.get("name", ""), c.get("args") or {})
            lead = m.content if isinstance(m.content, str) else ""
            out.append(AIMessage(content=calls_to_text(m.tool_calls, lead)))
            i += 1
        elif isinstance(m, ToolMessage):
            results = []
            texts_extra = []
            while i < n and isinstance(msgs[i], ToolMessage):
                t = msgs[i]
                name, args = call_of.get(t.tool_call_id, (t.name or "", {}))
                c = t.content
                if isinstance(c, list):                       # 화면 도구 등: [글, 이미지] — 글만 결과로, 이미지는 그대로 이어 붙인다
                    txt = "".join(p.get("text", "") if isinstance(p, dict) and p.get("type") == "text" else (p if isinstance(p, str) else "") for p in c)
                    texts_extra += [p for p in c if isinstance(p, dict) and p.get("type") != "text"]
                else:
                    txt = str(c)
                results.append((name, args, txt))
                i += 1
            msg = result_message(results)
            out.append(HumanMessage(content=([{"type": "text", "text": msg}] + texts_extra) if texts_extra else msg))
        else:
            out.append(m)
            i += 1
    return out
