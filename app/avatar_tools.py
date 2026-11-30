"""아바타 제어 도구(LangChain Tool)와 모델 카탈로그.

models/<이름>/ 안의 *.model3.json 을 읽어 사용 가능한 모션 그룹 / 표정 / 파라미터를
자동으로 수집한다. 사용자가 Live2D 모델을 넣기만 하면 AI 도구가 그 모델에 맞게 바뀐다.
"""
from __future__ import annotations
import json
import os
from langchain_community.tools.shell.tool import ShellTool
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Dict, List, Optional

from langchain_core.tools import StructuredTool
from pydantic import BaseModel, Field


# ----------------------------------------------------------------- 모델 카탈로그
@dataclass
class ModelCatalog:
    name: str = ""
    model3_path: str = ""            # models/ 기준 상대 경로
    motions: Dict[str, int] = field(default_factory=dict)   # 그룹 -> 개수
    expressions: List[str] = field(default_factory=list)
    parameters: List[str] = field(default_factory=list)     # cdi3.json 에서 (있으면)

    def describe(self) -> str:
        m = ", ".join(f"{g}({n}개)" for g, n in self.motions.items()) or "없음"
        e = ", ".join(self.expressions) or "없음"
        return f"모션 그룹: {m}\n표정: {e}"


def find_model3(models_dir: Path) -> Optional[Path]:
    """models 폴더에서 첫 번째 *.model3.json 을 찾는다(default 폴더 우선)."""
    cands = sorted(models_dir.rglob("*.model3.json"))
    return cands[0] if cands else None


def scan_model(models_dir: Path) -> ModelCatalog:
    p = find_model3(models_dir)
    cat = ModelCatalog()
    if not p:
        return cat
    data = json.loads(p.read_text(encoding="utf-8"))
    refs = data.get("FileReferences", {})
    cat.name = p.stem.replace(".model3", "")
    cat.model3_path = p.relative_to(models_dir).as_posix()
    for group, items in (refs.get("Motions") or {}).items():
        cat.motions[group] = len(items)
    for ex in refs.get("Expressions") or []:
        cat.expressions.append(ex.get("Name") or Path(ex.get("File", "")).stem)
    cdi = refs.get("DisplayInfo")
    if cdi and (p.parent / cdi).exists():
        try:
            info = json.loads((p.parent / cdi).read_text(encoding="utf-8"))
            cat.parameters = [x["Id"] for x in info.get("Parameters", [])]
        except Exception:
            pass
    return cat


# ----------------------------------------------------------------- 도구 정의
# 아바타 쪽 실행은 콜백(dispatch)으로 주입된다. 도구는 "큐에 넣기"만 하고,
# 실제 실행 시점은 TTS 문장 재생 타이밍과 맞춰 UI가 결정한다.
EMOTIONS = ["neutral", "happy", "sad", "angry", "surprised", "shy", "thinking", "sleepy", "smug", "worried"]
GESTURES = ["nod", "shake_head", "tilt_head", "wave", "bow", "look_left", "look_right", "look_up", "look_down", "blink", "shrug", "lean_in"]


class MotionArgs(BaseModel):
    gesture: str = Field(description=f"실행할 제스처. 가능한 값: {', '.join(GESTURES)}")
    intensity: float = Field(default=0.6, ge=0.0, le=1.0, description="동작 크기 0~1")


class ExpressionArgs(BaseModel):
    emotion: str = Field(description=f"표정/감정. 가능한 값: {', '.join(EMOTIONS)}")
    intensity: float = Field(default=0.7, ge=0.0, le=1.0, description="표정 세기 0~1")


class ModelMotionArgs(BaseModel):
    group: str = Field(description="모델에 내장된 모션 그룹 이름")
    index: int = Field(default=0, ge=0, description="그룹 내 모션 번호")


def build_avatar_tools(dispatch: Callable[[dict], None], catalog: ModelCatalog) -> List[StructuredTool]:
    """dispatch(cmd) : {'type': 'gesture'|'expression'|'motion', ...} 를 UI 큐에 넣는다."""

    def avatar_gesture(gesture: str, intensity: float = 0.6) -> str:
        if gesture not in GESTURES:
            return f"알 수 없는 제스처: {gesture}. 가능: {', '.join(GESTURES)}"
        dispatch({"type": "gesture", "name": gesture, "intensity": intensity})
        return f"제스처 '{gesture}' 예약됨"

    def avatar_expression(emotion: str, intensity: float = 0.7) -> str:
        if emotion not in EMOTIONS:
            return f"알 수 없는 감정: {emotion}. 가능: {', '.join(EMOTIONS)}"
        dispatch({"type": "expression", "name": emotion, "intensity": intensity})
        return f"표정 '{emotion}' 예약됨"

    def avatar_model_motion(group: str, index: int = 0) -> str:
        if catalog.motions and group not in catalog.motions:
            return f"모션 그룹 없음: {group}. 가능: {', '.join(catalog.motions)}"
        dispatch({"type": "motion", "group": group, "index": index})
        return f"모델 모션 '{group}[{index}]' 예약됨"

    tools = [
        StructuredTool.from_function(
            avatar_gesture, name="avatar_gesture", args_schema=MotionArgs,
            description="아바타에게 몸/머리 제스처를 시킨다. 말하는 내용과 정확히 일치하는 동작만 사용할 것.",
        ),
        StructuredTool.from_function(
            avatar_expression, name="avatar_expression", args_schema=ExpressionArgs,
            description="아바타의 표정(감정)을 바꾼다. 말하는 감정과 일치해야 한다.",
        ),
    ]
    if catalog.motions:
        tools.append(StructuredTool.from_function(
            avatar_model_motion, name="avatar_model_motion", args_schema=ModelMotionArgs,
            description=f"모델에 내장된 모션 파일을 재생한다. 사용 가능: {catalog.describe()}",
        ))
    tools.append(ShellTool())
    return tools
