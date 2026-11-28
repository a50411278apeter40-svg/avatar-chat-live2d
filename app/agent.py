"""LangChain + Gemini 3.5 스트리밍 에이전트.

- ChatGoogleGenerativeAI(model='gemini-3.5-flash') + bind_tools(아바타 도구)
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
from prompts import build_system_prompt
from stream_parser import Segment, StreamParser

DEFAULT_MODEL = os.environ.get("GEMINI_MODEL", "gemini-3.5-flash")
MAX_TOOL_ROUNDS = 3
MAX_HISTORY = 24  # 최근 메시지 수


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
                 temperature: float = 0.9):
        self.catalog = catalog
        self.history: List[BaseMessage] = []
        self._cancel = threading.Event()
        self._parser: Optional[StreamParser] = None

        self._tools = build_avatar_tools(self._on_tool_dispatch, catalog)
        self._tool_map = {t.name: t for t in self._tools}
        llm = ChatGoogleGenerativeAI(
            model=model, google_api_key=api_key, temperature=temperature,
            max_retries=2, streaming=True,
        )
        self.llm = llm.bind_tools(self._tools)
        self.system = SystemMessage(content=build_system_prompt(catalog.name, catalog.describe()))

    # 도구가 호출되면 같은 큐(다음 문장 시작 시점)에 합류시킨다
    def _on_tool_dispatch(self, cmd: dict):
        if self._parser is not None:
            self._parser.add_action(cmd)

    def cancel(self):
        self._cancel.set()

    def reset(self):
        self.history.clear()

    def stream_reply(self, user_text: str,
                     on_segment: Callable[[Segment], None],
                     on_token: Optional[Callable[[str], None]] = None) -> str:
        """사용자 발화를 보내고 스트리밍으로 답한다. on_segment 는 문장이 확정될 때마다 호출."""
        self._cancel.clear()
        self.history.append(HumanMessage(content=user_text))
        self.history = self.history[-MAX_HISTORY:]
        self._parser = StreamParser()
        spoken_all: List[str] = []

        def emit(seg: Segment):
            if seg.text:
                spoken_all.append(seg.text)
            on_segment(seg)

        for _round in range(MAX_TOOL_ROUNDS + 1):
            msgs = [self.system] + self.history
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
            self.history.append(AIMessage(content=final.content, tool_calls=calls))
            if not calls:
                break
            # 도구 실행 -> 결과를 돌려주고 모델이 이어서 말하게 한다
            for call in calls:
                tool = self._tool_map.get(call["name"])
                try:
                    res = tool.invoke(call["args"]) if tool else f"알 수 없는 도구 {call['name']}"
                except Exception as e:  # 잘못된 인자 등은 모델에게 알려주어 스스로 고치게 한다
                    res = f"도구 오류: {e}"
                self.history.append(ToolMessage(content=str(res), tool_call_id=call["id"], name=call["name"]))

        for seg in self._parser.flush():
            emit(seg)
        self._parser = None
        return " ".join(spoken_all)
