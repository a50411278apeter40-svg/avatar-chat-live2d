"""자연스러운 아바타 모션 엔진 (순수 파이썬).

Live2D 표준 파라미터 ID 를 매 프레임 직접 구동한다. 모델에 없는 파라미터는 건너뛰므로
어떤 Live2D 모델에도 호환된다.

프레임 순서 (live2d-py 에서 검증됨):
    model.Update(dt)          # 내장 물리/포즈 계산
    engine.update(dt)         # 여기서 SetParamById 로 값을 덮어쓴다  (반드시 Update 이후)
    model.Draw()

레이어(아래에서 위로):
  1) idle      : 노이즈 기반 호흡 / 머리·몸 sway / 시선 사케이드 / 비대칭 깜빡임
  2) 표정      : 감정 -> 파라미터 목표값, 가중치 스프링으로 부드럽게 전환
  3) 제스처    : 키프레임 + 이징 (예비동작 -> 본동작 -> 복귀)
  4) 발화      : 실제 음량 기반 립싱크 + 강세 끄덕임
  5) 스프링    : 임계감쇠 스프링으로 최종 값을 평활
"""
from __future__ import annotations

import math
import random
from typing import Callable, Dict, List, Optional, Tuple


# ------------------------------------------------------------------ 유틸
def clamp(v: float, a: float, b: float) -> float:
    return a if v < a else b if v > b else v


def lerp(a: float, b: float, t: float) -> float:
    return a + (b - a) * t


def ease_in_out(t: float) -> float:
    return 4 * t * t * t if t < 0.5 else 1 - math.pow(-2 * t + 2, 3) / 2


def ease_out(t: float) -> float:
    return 1 - math.pow(1 - t, 3)


class Noise:
    """부드러운 1D 값 노이즈(-1..1). seed 별로 독립."""

    def __init__(self, seed: int):
        rnd = random.Random(seed)
        self.p = [rnd.random() for _ in range(256)]

    def __call__(self, x: float) -> float:
        i = math.floor(x)
        f = x - i
        f = f * f * (3 - 2 * f)
        a = self.p[i & 255]
        b = self.p[(i + 1) & 255]
        return (a + (b - a) * f) * 2 - 1


class Spring:
    """임계감쇠 스프링: 오버슈트 없이 목표를 부드럽게 따라간다."""

    __slots__ = ("x", "v", "omega")

    def __init__(self, x: float = 0.0, omega: float = 12.0):
        self.x, self.v, self.omega = x, 0.0, omega

    def step(self, target: float, dt: float, omega: Optional[float] = None) -> float:
        w = omega or self.omega
        f = 1 + 2 * dt * w
        h = dt * w * w
        h2 = dt * h
        det = 1.0 / (f + h2)
        nx = (f * self.x + dt * self.v + h2 * target) * det
        nv = (self.v + h * (target - self.x)) * det
        self.x, self.v = nx, nv
        return nx


# ------------------------------------------------------------------ 표정
# 값은 '파라미터 목표(편차)'. 특수 키: eyeOpen, eyeShift(x,y), mouthBase
# 모델 고유 표정 파라미터(Param19 등)는 expression_map.json 으로 따로 덮어쓴다.
EXPRESSIONS: Dict[str, Dict] = {
    "neutral": {},
    "happy": {"ParamEyeLSmile": 1, "ParamEyeRSmile": 1, "ParamMouthForm": 0.9, "ParamBrowLY": 0.3, "ParamBrowRY": 0.3,
              "ParamCheek": 0.35, "eyeOpen": 0.92},
    "sad": {"ParamBrowLAngle": -0.7, "ParamBrowRAngle": -0.7, "ParamBrowLY": -0.3, "ParamBrowRY": -0.3,
            "ParamMouthForm": -0.8, "ParamAngleY": -6, "eyeOpen": 0.78, "ParamBrowLForm": -0.6, "ParamBrowRForm": -0.6},
    "angry": {"ParamBrowLAngle": 0.85, "ParamBrowRAngle": 0.85, "ParamBrowLY": -0.5, "ParamBrowRY": -0.5,
              "ParamMouthForm": -0.7, "ParamBrowLForm": -0.8, "ParamBrowRForm": -0.8, "eyeOpen": 1.05},
    "surprised": {"ParamBrowLY": 1, "ParamBrowRY": 1, "mouthBase": 0.45, "ParamMouthForm": 0.1, "eyeOpen": 1.18,
                  "ParamAngleY": 4},
    "shy": {"ParamCheek": 1, "ParamEyeLSmile": 0.5, "ParamEyeRSmile": 0.5, "ParamMouthForm": 0.2, "ParamAngleY": -5,
            "ParamAngleZ": 5, "ParamBrowLY": 0.2, "ParamBrowRY": 0.2, "eyeOpen": 0.82, "eyeShift": (-0.35, -0.3)},
    "thinking": {"ParamBrowLY": 0.4, "ParamBrowRY": -0.1, "ParamBrowLAngle": 0.3, "ParamMouthForm": -0.15,
                 "ParamAngleZ": 5, "ParamAngleX": 5, "eyeShift": (0.5, 0.55), "eyeOpen": 0.95},
    "sleepy": {"eyeOpen": 0.45, "ParamBrowLY": -0.2, "ParamBrowRY": -0.2, "ParamMouthForm": -0.1, "ParamAngleY": -5},
    "smug": {"ParamEyeLSmile": 0.6, "ParamEyeRSmile": 0.2, "ParamMouthForm": 0.55, "ParamBrowLY": 0.5,
             "ParamBrowRY": -0.2, "ParamBrowRAngle": 0.5, "eyeOpen": 0.8, "ParamAngleZ": -4},
    "worried": {"ParamBrowLAngle": -0.8, "ParamBrowRAngle": -0.8, "ParamBrowLY": 0.45, "ParamBrowRY": 0.45,
                "ParamMouthForm": -0.5, "ParamBrowLForm": -0.5, "ParamBrowRForm": -0.5, "eyeOpen": 0.95},
}

# ------------------------------------------------------------------ 제스처 (키프레임: (시간, {파라미터: 추가 편차}))
GESTURES: Dict[str, Dict] = {
    "nod": {"dur": 0.95, "keys": [
        (0.00, {}), (0.10, {"ParamAngleY": 3, "ParamBodyAngleY": 1}),
        (0.30, {"ParamAngleY": -13, "ParamBodyAngleY": -3}), (0.50, {"ParamAngleY": 2}),
        (0.68, {"ParamAngleY": -9, "ParamBodyAngleY": -2}), (0.95, {})]},
    "shake_head": {"dur": 1.2, "keys": [
        (0.00, {}), (0.12, {"ParamAngleX": 4, "ParamAngleZ": 1}),
        (0.30, {"ParamAngleX": -16, "ParamAngleZ": -3, "ParamBodyAngleX": -3}),
        (0.55, {"ParamAngleX": 15, "ParamAngleZ": 3, "ParamBodyAngleX": 3}),
        (0.80, {"ParamAngleX": -9, "ParamAngleZ": -2, "ParamBodyAngleX": -2}), (1.20, {})]},
    "tilt_head": {"dur": 1.6, "keys": [
        (0.00, {}), (0.15, {"ParamAngleZ": -2}),
        (0.45, {"ParamAngleZ": 13, "ParamAngleX": 4, "ParamBodyAngleZ": 3, "ParamEyeBallX": 0.2}),
        (1.15, {"ParamAngleZ": 12, "ParamAngleX": 4, "ParamBodyAngleZ": 3, "ParamEyeBallX": 0.2}), (1.60, {})]},
    "wave": {"dur": 2.1, "keys": [
        (0.00, {}), (0.20, {"ParamAngleZ": -3, "ParamBodyAngleZ": -2}),
        (0.45, {"ParamAngleZ": 5, "ParamBodyAngleZ": 2}), (0.75, {"ParamAngleZ": 5}),
        (1.05, {"ParamAngleZ": 5}), (1.35, {"ParamAngleZ": 4}), (1.65, {"ParamAngleZ": 2}), (2.10, {})]},
    "bow": {"dur": 1.9, "keys": [
        (0.00, {}), (0.18, {"ParamBodyAngleY": 2, "ParamAngleY": 3}),
        (0.70, {"ParamBodyAngleY": -9, "ParamAngleY": -17}), (1.20, {"ParamBodyAngleY": -9, "ParamAngleY": -16}),
        (1.90, {})]},
    "look_left": {"dur": 1.8, "keys": [(0, {}), (0.25, {"ParamAngleX": 13, "ParamEyeBallX": -0.9, "ParamBodyAngleX": 3}),
                                       (1.3, {"ParamAngleX": 13, "ParamEyeBallX": -0.9, "ParamBodyAngleX": 3}), (1.8, {})]},
    "look_right": {"dur": 1.8, "keys": [(0, {}), (0.25, {"ParamAngleX": -13, "ParamEyeBallX": 0.9, "ParamBodyAngleX": -3}),
                                        (1.3, {"ParamAngleX": -13, "ParamEyeBallX": 0.9, "ParamBodyAngleX": -3}), (1.8, {})]},
    "look_up": {"dur": 1.6, "keys": [(0, {}), (0.25, {"ParamAngleY": 12, "ParamEyeBallY": 0.9}),
                                     (1.1, {"ParamAngleY": 12, "ParamEyeBallY": 0.9}), (1.6, {})]},
    "look_down": {"dur": 1.6, "keys": [(0, {}), (0.25, {"ParamAngleY": -12, "ParamEyeBallY": -0.9}),
                                       (1.1, {"ParamAngleY": -12, "ParamEyeBallY": -0.9}), (1.6, {})]},
    "blink": {"dur": 0.3, "keys": [(0, {}), (0.1, {"blink": 1}), (0.3, {})]},
    "shrug": {"dur": 1.5, "keys": [
        (0.00, {}), (0.15, {"ParamShoulder": -0.3}),
        (0.40, {"ParamShoulder": 1, "ParamAngleZ": 6, "ParamBodyAngleZ": 2, "ParamBrowLY": 0.5, "ParamBrowRY": 0.5}),
        (1.00, {"ParamShoulder": 1, "ParamAngleZ": 6, "ParamBodyAngleZ": 2, "ParamBrowLY": 0.5, "ParamBrowRY": 0.5}),
        (1.50, {})]},
    "lean_in": {"dur": 2.0, "keys": [
        (0.00, {}), (0.2, {"ParamBodyAngleY": 1}),
        (0.60, {"ParamBodyAngleY": -6, "ParamAngleY": -5, "ParamAngleZ": 4, "ParamBrowLY": 0.3, "ParamBrowRY": 0.3}),
        (1.50, {"ParamBodyAngleY": -6, "ParamAngleY": -5, "ParamAngleZ": 4, "ParamBrowLY": 0.3, "ParamBrowRY": 0.3}),
        (2.00, {})]},
}

EXPRESSION_NAMES = list(EXPRESSIONS.keys())
GESTURE_NAMES = list(GESTURES.keys())


# ------------------------------------------------------------------ 엔진

# 무료 공유 모델에 흔히 들어 있는 '광고/QR 배너' 파츠를 이름으로 찾아 항상 숨긴다.
_AD_KEYWORDS = ("广告", "廣告", "广 告", "ad.", "ads", "advert", "banner", "qrcode", "qr", "二维码", "水印", "watermark", "宣传", "公告")


def find_ad_part_ids(model_json_path) -> list:
    """model3.json 옆의 cdi3.json 에서 파츠 이름이 광고/배너/워터마크로 보이는 파츠 ID 를 찾는다."""
    import json
    from pathlib import Path
    out = []
    try:
        mj = json.loads(Path(model_json_path).read_text(encoding="utf-8"))
        cdi = (mj.get("FileReferences") or {}).get("DisplayInfo")
        if not cdi:
            return out
        d = json.loads((Path(model_json_path).parent / cdi).read_text(encoding="utf-8"))
        for p in d.get("Parts", []):
            name = str(p.get("Name", "")).lower()
            if any(k in name for k in _AD_KEYWORDS):
                out.append(p["Id"])
    except Exception:
        pass
    return out


class MotionEngine:
    """model: live2d.Model (SetParamById / GetParamIds / Min/Max/Default 를 가진 객체)."""

    def __init__(self, model, expression_map: Optional[Dict[str, Dict]] = None):
        self.m = model
        self.hidden_parts: list = []        # 항상 숨길 파츠 ID (광고/QR 배너 등)
        self.t = 0.0
        self.n = [Noise(s) for s in (1, 2, 3, 4, 5, 6)]
        self.range: Dict[str, Tuple[float, float, float]] = {}
        for pid in model.GetParamIds():
            self.range[pid] = (model.GetParamMinById(pid), model.GetParamMaxById(pid), model.GetParamDefaultById(pid))
        self.has = set(self.range)

        # 표정 사전: 기본 + 모델 고유 매핑(expression_map.json)으로 덮어쓰기/추가
        self.expressions: Dict[str, Dict] = {k: dict(v) for k, v in EXPRESSIONS.items()}
        for name, params in (expression_map or {}).items():
            self.expressions.setdefault(name, {}).update(params)

        self.springs: Dict[str, Spring] = {}
        self.expr = "neutral"
        self.expr_intensity = 0.7
        self.expr_w = {k: Spring(1.0 if k == "neutral" else 0.0, 7.0) for k in self.expressions}

        self.blink_t = -1.0
        self.next_blink = 1.5 + random.random() * 2.5
        self.double_blink = False
        self.gaze = {"tx": 0.0, "ty": 0.0, "next": 0.8}

        self.active: List[Dict] = []
        self.speaking = False
        self.voice = 0.0
        self.prev_voice = 0.0
        self.mouth = Spring(0.0, 30.0)
        self.mouth_form = Spring(0.0, 18.0)
        self.speak_energy = Spring(0.0, 5.0)
        self.beat_kick = Spring(0.0, 16.0)
        self.beat_target = 0.0
        self.last_beat = -9.0
        self.look_until = 0.0

    # ---- 외부 API
    def set_expression(self, name: str, intensity: float = 0.7) -> bool:
        if name not in self.expressions:
            return False
        if name not in self.expr_w:
            self.expr_w[name] = Spring(0.0, 7.0)
        self.expr = name
        self.expr_intensity = clamp(intensity, 0.0, 1.0)
        return True

    def play_gesture(self, name: str, intensity: float = 0.6) -> bool:
        d = GESTURES.get(name)
        if not d or any(a["name"] == name for a in self.active):
            return False
        self.active.append({"name": name, "def": d, "t": 0.0, "k": lerp(0.55, 1.15, clamp(intensity, 0, 1))})
        return True

    def set_speaking(self, on: bool):
        self.speaking = bool(on)

    def set_voice_level(self, v: float):
        self.voice = clamp(v, 0.0, 1.0)

    def look_at(self, x: float, y: float, hold: float = 2.5):
        self.gaze["tx"], self.gaze["ty"] = clamp(x, -1, 1), clamp(y, -1, 1)
        self.gaze["next"] = self.t + hold

    # ---- 내부
    def _spring(self, key: str, target: float, dt: float, omega: float) -> float:
        s = self.springs.get(key)
        if s is None:
            s = self.springs[key] = Spring(target, omega)
        return s.step(target, dt, omega)

    def _neutral(self, pid: str) -> float:
        mn, mx, _ = self.range[pid]
        if pid == "ParamBreath":
            return mn
        if mn <= 0 <= mx:
            return 0.0
        return (mn + mx) / 2

    def hide_parts(self):
        """광고/배너 파츠를 투명하게 고정한다. Update() 이후 호출해야 덮어쓰이지 않는다.
        live2d-py 의 SetPartOpacity 는 파츠 ID 문자열이 아니라 '정수 인덱스'를 받는다."""
        if not self.hidden_parts:
            return
        if not hasattr(self, "_part_idx"):
            try:
                ids = list(self.m.GetPartIds())
            except Exception:
                ids = []
            self._part_idx = [ids.index(p) for p in self.hidden_parts if p in ids]
            self._hide_err = False
        for i in self._part_idx:
            try:
                self.m.SetPartOpacity(i, 0.0)
            except Exception as e:
                if not self._hide_err:           # 같은 오류를 매 프레임 기록하지 않도록 한 번만
                    self._hide_err = True
                    try:
                        from crashlog import log
                        log(f"파츠 숨김 실패(index={i}): {type(e).__name__}: {e}")
                    except Exception:
                        pass

    def _set(self, pid: str, v: float):
        if pid in self.has:
            mn, mx, _ = self.range[pid]
            self.m.SetParamById(pid, clamp(v, mn, mx))

    def _sample_gestures(self, dt: float) -> Dict[str, float]:
        out: Dict[str, float] = {}
        for g in self.active[:]:
            g["t"] += dt
            if g["t"] >= g["def"]["dur"]:
                self.active.remove(g)
                continue
            ks = g["def"]["keys"]
            a, b = ks[0], ks[-1]
            for j in range(len(ks) - 1):
                if ks[j][0] <= g["t"] <= ks[j + 1][0]:
                    a, b = ks[j], ks[j + 1]
                    break
            span = max(1e-4, b[0] - a[0])
            u = ease_in_out(clamp((g["t"] - a[0]) / span, 0, 1))
            for pid in set(a[1]) | set(b[1]):
                out[pid] = out.get(pid, 0.0) + lerp(a[1].get(pid, 0.0), b[1].get(pid, 0.0), u) * g["k"]
        return out

    # ---- 매 프레임 (Update 이후, Draw 이전에 호출)
    def update(self, dt: float):
        dt = min(0.05, max(1e-4, dt))
        self.t += dt
        t, n = self.t, self.n
        P: Dict[str, float] = {}

        def add(pid, v):
            P[pid] = P.get(pid, 0.0) + v

        # ===== 1) idle =====
        boost = 1 + self.speak_energy.x * 0.6
        bp = (t / 4.2) % 1.0
        breath = ease_in_out(bp / 0.45) if bp < 0.45 else 1 - ease_in_out((bp - 0.45) / 0.55)
        add("ParamBreath", breath)
        add("ParamBodyAngleY", (breath - 0.5) * 0.9)
        add("ParamShoulder", (breath - 0.5) * 0.25)
        add("ParamAngleX", n[0](t * 0.23) * 4.2 * boost + n[1](t * 0.61) * 1.2)
        add("ParamAngleY", n[2](t * 0.19) * 2.4 + n[3](t * 0.53) * 0.8 + (breath - 0.5) * 0.8)
        add("ParamAngleZ", n[4](t * 0.17) * 2.6 + n[0](t * 0.47) * 0.9)
        add("ParamBodyAngleX", n[1](t * 0.15) * 2.0)
        add("ParamBodyAngleZ", n[5](t * 0.13) * 1.6 + n[2](t * 0.31) * 0.6)

        g = self.gaze
        if t > g["next"]:
            if random.random() < 0.45:
                g["tx"], g["ty"] = n[0](t) * 0.15, n[1](t) * 0.1
            else:
                g["tx"], g["ty"] = (random.random() * 2 - 1) * 0.65, (random.random() * 2 - 1) * 0.4
            g["next"] = t + 0.7 + random.random() * 2.8
        gx = self._spring("_gx", g["tx"], dt, 38)
        gy = self._spring("_gy", g["ty"], dt, 38)
        add("ParamEyeBallX", gx)
        add("ParamEyeBallY", gy)
        add("ParamAngleX", -gx * 3.5)
        add("ParamAngleY", gy * 2.5)

        # ===== 2) 표정 =====
        expr_eye, shift_x, shift_y, mouth_base = 1.0, 0.0, 0.0, 0.0
        for k, params in self.expressions.items():
            w = self.expr_w[k].step(1.0 if k == self.expr else 0.0, dt)
            if k != "neutral":
                w *= self.expr_intensity
            if k == "neutral" or w < 0.002:
                continue
            for pid, v in params.items():
                if pid == "eyeOpen":
                    expr_eye = lerp(expr_eye, v, w)
                elif pid == "eyeShift":
                    shift_x += v[0] * w
                    shift_y += v[1] * w
                elif pid == "mouthBase":
                    mouth_base += v * w
                else:
                    add(pid, v * w)
        add("ParamEyeBallX", shift_x)
        add("ParamEyeBallY", shift_y)

        # ===== 3) 제스처 =====
        gblink = 0.0
        for pid, v in self._sample_gestures(dt).items():
            if pid == "blink":
                gblink = max(gblink, v)
            else:
                add(pid, v)

        # ===== 4) 발화 =====
        self.speak_energy.step(1.0 if self.speaking else 0.0, dt)
        mouth_t = clamp(math.pow(self.voice, 0.7) * 1.25, 0, 1) if self.speaking else 0.0
        mouth = self.mouth.step(mouth_t + mouth_base, dt, 42 if mouth_t > self.mouth.x else 24)
        form_t = lerp(0.15, -0.35, clamp(self.voice * 1.4, 0, 1)) if self.speaking else 0.0
        add("ParamMouthForm", self.mouth_form.step(form_t, dt) * (0.7 if self.speaking else 0.0))
        rise = self.voice - self.prev_voice
        self.prev_voice = self.voice
        if self.speaking and rise > 0.22 and self.voice > 0.45 and t - self.last_beat > 0.42:
            self.last_beat, self.beat_target = t, 1.0
        self.beat_target = lerp(self.beat_target, 0.0, clamp(dt * 7, 0, 1))
        kick = self.beat_kick.step(self.beat_target, dt, 16)
        add("ParamAngleY", -kick * 2.6)
        add("ParamBodyAngleY", -kick * 0.9)
        add("ParamEyeBallX", -gx * self.speak_energy.x * 0.5)

        # ===== 깜빡임 (빨리 감고 천천히 뜸, 가끔 이중 깜빡임) =====
        close = 0.0
        if self.blink_t < 0 and t > self.next_blink:
            self.blink_t = 0.0
        if self.blink_t >= 0:
            self.blink_t += dt
            D, H, U = 0.085, 0.025, 0.17
            if self.blink_t < D:
                close = ease_in_out(self.blink_t / D)
            elif self.blink_t < D + H:
                close = 1.0
            elif self.blink_t < D + H + U:
                close = 1 - ease_out((self.blink_t - D - H) / U)
            else:
                self.blink_t = -1.0
                if not self.double_blink and random.random() < 0.18:
                    self.double_blink, self.next_blink = True, t + 0.18
                else:
                    self.double_blink = False
                    self.next_blink = t + 2.0 + random.random() * 4.5 - (0.6 if self.speaking else 0.0)
        close = max(close, gblink)

        # ===== 합성 & 스프링 평활 =====
        eye_base = self._spring("_eyeBase", clamp(expr_eye, 0, 1.2), dt, 10)
        eye_open = eye_base * (1 - close)
        self._set("ParamEyeLOpen", eye_open)
        self._set("ParamEyeROpen", eye_open)
        self._set("ParamMouthOpenY", mouth)

        for pid, v in P.items():
            if pid not in self.has:
                continue
            om = 9 if ("Angle" in pid or "Body" in pid) else 16 if any(s in pid for s in ("Eye", "Brow", "Mouth", "Cheek")) else 11
            self._set(pid, self._neutral(pid) + self._spring(pid, v, dt, om))
        # 이번 프레임에 값이 없는 파라미터는 중립으로 복귀(제스처 종료 후 잔상 방지)
        for key in list(self.springs):
            if key[0] == "_" or key in P or key not in self.has:
                continue
            self._set(key, self._neutral(key) + self._spring(key, 0.0, dt, 9))

# ---- 확장 제스처(머리·몸·표정 조합). 안드로이드/iOS 의 motion_data.json 과 같은 정의다.
GESTURES.update({
    "cheer": {"dur": 2.6, "keys": [(0.0, {}), (0.2, {}), (0.263, {}), (0.3, {"ParamAngleY": 6, "Param19": 0.6}), (0.325, {}), (0.388, {}), (0.45, {}), (0.512, {}), (0.575, {}), (0.637, {}), (0.7, {}), (0.762, {}), (0.825, {}), (0.887, {}), (0.95, {}), (1.0, {"ParamAngleY": 8, "ParamAngleZ": 4}), (1.012, {}), (1.075, {}), (1.137, {}), (1.2, {}), (1.262, {}), (1.325, {}), (1.387, {}), (1.45, {}), (1.512, {}), (1.575, {}), (1.637, {}), (1.7, {}), (1.762, {}), (1.8, {"ParamAngleY": 6, "ParamAngleZ": -4}), (1.825, {}), (1.887, {}), (1.95, {}), (2.013, {}), (2.075, {}), (2.138, {}), (2.2, {}), (2.4, {}), (2.6, {})]},
    "hello_shy": {"dur": 2.2, "keys": [(0.0, {}), (0.3, {"ParamAngleZ": 6, "ParamAngleY": -6, "Param19": 0.5, "ParamEyeBallX": 0.4}), (0.4, {}), (0.475, {}), (0.55, {}), (0.625, {}), (0.7, {}), (0.775, {}), (0.85, {}), (0.925, {}), (1.0, {}), (1.075, {}), (1.15, {}), (1.225, {}), (1.3, {}), (1.375, {}), (1.45, {}), (1.525, {}), (1.6, {}), (1.8, {"ParamAngleZ": 6, "ParamAngleY": -6}), (2.2, {})]},
    "goodbye": {"dur": 2.7, "keys": [(0.0, {}), (0.3, {"ParamAngleZ": -4, "ParamBodyAngleX": -2}), (0.5, {}), (0.559, {}), (0.619, {}), (0.678, {}), (0.738, {}), (0.797, {}), (0.856, {}), (0.916, {}), (0.975, {}), (1.034, {}), (1.094, {}), (1.153, {}), (1.212, {}), (1.272, {}), (1.331, {}), (1.391, {}), (1.45, {}), (1.509, {}), (1.569, {}), (1.628, {}), (1.688, {}), (1.747, {}), (1.806, {}), (1.866, {}), (1.925, {}), (1.984, {}), (2.044, {}), (2.103, {}), (2.162, {}), (2.2, {}), (2.222, {}), (2.281, {}), (2.341, {}), (2.4, {}), (2.7, {})]},
    "pointing": {"dur": 1.8, "keys": [(0.0, {}), (0.3, {"ParamAngleX": -10, "ParamEyeBallX": 0.7}), (1.3, {"ParamAngleX": -10, "ParamEyeBallX": 0.7}), (1.8, {})]},
    "hands_up_surprise": {"dur": 1.6, "keys": [(0.0, {}), (0.12, {"ParamAngleY": 8, "ParamBodyAngleX": 0}), (0.9, {"ParamAngleY": 6}), (1.6, {})]},
    "hug_self": {"dur": 2.2, "keys": [(0.0, {}), (0.5, {"ParamAngleZ": 6, "ParamAngleY": -8, "Param19": 0.5}), (1.7, {"ParamAngleZ": 6, "ParamAngleY": -8, "Param19": 0.5}), (2.2, {})]},
    "nod_big": {"dur": 1.4, "keys": [(0.0, {}), (0.15, {"ParamAngleY": 4}), (0.4, {"ParamAngleY": -20, "ParamBodyAngleX": 1}), (0.7, {"ParamAngleY": 3}), (0.95, {"ParamAngleY": -16}), (1.4, {})]},
    "nod_small": {"dur": 0.8, "keys": [(0.0, {}), (0.2, {"ParamAngleY": -14, "ParamBodyAngleX": -2}), (0.45, {"ParamAngleY": 3}), (0.8, {})]},
    "nod_slow": {"dur": 1.8, "keys": [(0.0, {}), (0.8, {"ParamAngleY": -14}), (1.2, {"ParamAngleY": -14}), (1.8, {})]},
    "shake_slow": {"dur": 2.0, "keys": [(0.0, {}), (0.4, {"ParamAngleX": -14}), (1.0, {"ParamAngleX": 14}), (1.5, {"ParamAngleX": -8}), (2.0, {})]},
    "tilt_right": {"dur": 1.6, "keys": [(0.0, {}), (0.4, {"ParamAngleZ": 14, "ParamBodyAngleX": 2}), (1.2, {"ParamAngleZ": 14, "ParamBodyAngleX": 2}), (1.6, {})]},
    "tilt_left": {"dur": 1.6, "keys": [(0.0, {}), (0.4, {"ParamAngleZ": -14, "ParamBodyAngleX": -2}), (1.2, {"ParamAngleZ": -14, "ParamBodyAngleX": -2}), (1.6, {})]},
    "curious": {"dur": 2.2, "keys": [(0.0, {}), (0.4, {"ParamAngleZ": 12, "ParamAngleY": 6, "ParamEyeBallY": 0.5}), (1.2, {"ParamAngleZ": 12, "ParamAngleY": 6, "ParamEyeBallY": 0.5, "ParamAngleX": 8}), (2.2, {})]},
    "sway_happy": {"dur": 2.6, "keys": [(0.0, {}), (0.15, {"ParamBodyAngleX": 3.536, "ParamAngleZ": 4.243, "ParamHairSide": 0.495}), (0.3, {"ParamBodyAngleX": 5.0, "ParamAngleZ": 6.0, "ParamHairSide": 0.7}), (0.45, {"ParamBodyAngleX": 3.536, "ParamAngleZ": 4.243, "ParamHairSide": 0.495}), (0.6, {"ParamBodyAngleX": 0.0, "ParamAngleZ": 0.0, "ParamHairSide": 0.0}), (0.75, {"ParamBodyAngleX": -3.536, "ParamAngleZ": -4.243, "ParamHairSide": -0.495}), (0.9, {"ParamBodyAngleX": -5.0, "ParamAngleZ": -6.0, "ParamHairSide": -0.7}), (1.05, {"ParamBodyAngleX": -3.536, "ParamAngleZ": -4.243, "ParamHairSide": -0.495}), (1.2, {"ParamBodyAngleX": -0.0, "ParamAngleZ": -0.0, "ParamHairSide": -0.0}), (1.35, {"ParamBodyAngleX": 3.536, "ParamAngleZ": 4.243, "ParamHairSide": 0.495}), (1.5, {"ParamBodyAngleX": 5.0, "ParamAngleZ": 6.0, "ParamHairSide": 0.7}), (1.65, {"ParamBodyAngleX": 3.536, "ParamAngleZ": 4.243, "ParamHairSide": 0.495}), (1.8, {"ParamBodyAngleX": 0.0, "ParamAngleZ": 0.0, "ParamHairSide": 0.0}), (1.95, {"ParamBodyAngleX": -3.536, "ParamAngleZ": -4.243, "ParamHairSide": -0.495}), (2.1, {"ParamBodyAngleX": -5.0, "ParamAngleZ": -6.0, "ParamHairSide": -0.7}), (2.25, {"ParamBodyAngleX": -3.536, "ParamAngleZ": -4.243, "ParamHairSide": -0.495}), (2.4, {"ParamBodyAngleX": -0.0, "ParamAngleZ": -0.0, "ParamHairSide": -0.0}), (2.6, {})]},
    "bounce": {"dur": 1.8, "keys": [(0.0, {"ParamAngleY": 0.0, "ParamBodyAngleX": 4.66, "ParamAngleZ": 0.0}), (0.042, {"ParamAngleY": 4.24, "ParamBodyAngleX": 4.99, "ParamAngleZ": 1.7}), (0.083, {"ParamAngleY": 7.69, "ParamBodyAngleX": 4.37, "ParamAngleZ": 3.07}), (0.125, {"ParamAngleY": 9.67, "ParamBodyAngleX": 2.93, "ParamAngleZ": 3.87}), (0.167, {"ParamAngleY": 9.83, "ParamBodyAngleX": 0.94, "ParamAngleZ": 3.93}), (0.208, {"ParamAngleY": 8.13, "ParamBodyAngleX": -1.24, "ParamAngleZ": 3.25}), (0.25, {"ParamAngleY": 4.89, "ParamBodyAngleX": -3.18, "ParamAngleZ": 1.96}), (0.292, {"ParamAngleY": 0.73, "ParamBodyAngleX": -4.52, "ParamAngleZ": 0.29}), (0.333, {"ParamAngleY": -3.57, "ParamBodyAngleX": -5.0, "ParamAngleZ": -1.43}), (0.375, {"ParamAngleY": -7.2, "ParamBodyAngleX": -4.54, "ParamAngleZ": -2.88}), (0.417, {"ParamAngleY": -9.46, "ParamBodyAngleX": -3.22, "ParamAngleZ": -3.79}), (0.458, {"ParamAngleY": -9.94, "ParamBodyAngleX": -1.29, "ParamAngleZ": -3.98}), (0.5, {"ParamAngleY": -8.54, "ParamBodyAngleX": 0.88, "ParamAngleZ": -3.41}), (0.542, {"ParamAngleY": -5.52, "ParamBodyAngleX": 2.89, "ParamAngleZ": -2.21}), (0.583, {"ParamAngleY": -1.46, "ParamBodyAngleX": 4.35, "ParamAngleZ": -0.58}), (0.625, {"ParamAngleY": 2.88, "ParamBodyAngleX": 4.98, "ParamAngleZ": 1.15}), (0.667, {"ParamAngleY": 6.67, "ParamBodyAngleX": 4.68, "ParamAngleZ": 2.67}), (0.708, {"ParamAngleY": 9.2, "ParamBodyAngleX": 3.49, "ParamAngleZ": 3.68}), (0.75, {"ParamAngleY": 9.99, "ParamBodyAngleX": 1.64, "ParamAngleZ": 4.0}), (0.792, {"ParamAngleY": 8.89, "ParamBodyAngleX": -0.52, "ParamAngleZ": 3.56}), (0.833, {"ParamAngleY": 6.11, "ParamBodyAngleX": -2.58, "ParamAngleZ": 2.44}), (0.875, {"ParamAngleY": 2.17, "ParamBodyAngleX": -4.15, "ParamAngleZ": 0.87}), (0.917, {"ParamAngleY": -2.17, "ParamBodyAngleX": -4.94, "ParamAngleZ": -0.87}), (0.958, {"ParamAngleY": -6.11, "ParamBodyAngleX": -4.8, "ParamAngleZ": -2.44}), (1.0, {"ParamAngleY": -8.89, "ParamBodyAngleX": -3.74, "ParamAngleZ": -3.56}), (1.042, {"ParamAngleY": -9.99, "ParamBodyAngleX": -1.98, "ParamAngleZ": -4.0}), (1.083, {"ParamAngleY": -9.2, "ParamBodyAngleX": 0.16, "ParamAngleZ": -3.68}), (1.125, {"ParamAngleY": -6.67, "ParamBodyAngleX": 2.26, "ParamAngleZ": -2.67}), (1.167, {"ParamAngleY": -2.88, "ParamBodyAngleX": 3.94, "ParamAngleZ": -1.15}), (1.208, {"ParamAngleY": 1.46, "ParamBodyAngleX": 4.87, "ParamAngleZ": 0.58}), (1.25, {"ParamAngleY": 5.52, "ParamBodyAngleX": 4.89, "ParamAngleZ": 2.21}), (1.292, {"ParamAngleY": 8.54, "ParamBodyAngleX": 3.97, "ParamAngleZ": 3.41}), (1.333, {"ParamAngleY": 9.94, "ParamBodyAngleX": 2.31, "ParamAngleZ": 3.98}), (1.375, {"ParamAngleY": 9.46, "ParamBodyAngleX": 0.21, "ParamAngleZ": 3.79}), (1.417, {"ParamAngleY": 7.2, "ParamBodyAngleX": -1.93, "ParamAngleZ": 2.88}), (1.458, {"ParamAngleY": 3.57, "ParamBodyAngleX": -3.71, "ParamAngleZ": 1.43}), (1.5, {"ParamAngleY": -0.73, "ParamBodyAngleX": -4.78, "ParamAngleZ": -0.29}), (1.542, {"ParamAngleY": -4.89, "ParamBodyAngleX": -4.95, "ParamAngleZ": -1.96}), (1.583, {"ParamAngleY": -8.13, "ParamBodyAngleX": -4.19, "ParamAngleZ": -3.25}), (1.625, {"ParamAngleY": -9.83, "ParamBodyAngleX": -2.63, "ParamAngleZ": -3.93}), (1.667, {"ParamAngleY": -9.67, "ParamBodyAngleX": -0.57, "ParamAngleZ": -3.87}), (1.708, {"ParamAngleY": -7.69, "ParamBodyAngleX": 1.59, "ParamAngleZ": -3.07}), (1.75, {"ParamAngleY": -4.24, "ParamBodyAngleX": 3.45, "ParamAngleZ": -1.7}), (1.792, {"ParamAngleY": -0.0, "ParamBodyAngleX": 4.66, "ParamAngleZ": -0.0})]},
    "dance_sway": {"dur": 3.4, "keys": [(0.0, {}), (0.1, {}), (0.2, {"ParamBodyAngleX": 5.657, "ParamAngleZ": 7.071, "ParamHairSide": 0.636}), (0.3, {}), (0.4, {"ParamBodyAngleX": 8.0, "ParamAngleZ": 10.0, "ParamHairSide": 0.9}), (0.5, {}), (0.6, {"ParamBodyAngleX": 5.657, "ParamAngleZ": 7.071, "ParamHairSide": 0.636}), (0.7, {}), (0.8, {"ParamBodyAngleX": 0.0, "ParamAngleZ": 0.0, "ParamHairSide": 0.0}), (0.9, {}), (1.0, {"ParamBodyAngleX": -5.657, "ParamAngleZ": -7.071, "ParamHairSide": -0.636}), (1.1, {}), (1.2, {"ParamBodyAngleX": -8.0, "ParamAngleZ": -10.0, "ParamHairSide": -0.9}), (1.3, {}), (1.4, {"ParamBodyAngleX": -5.657, "ParamAngleZ": -7.071, "ParamHairSide": -0.636}), (1.5, {}), (1.6, {"ParamBodyAngleX": -0.0, "ParamAngleZ": -0.0, "ParamHairSide": -0.0}), (1.7, {}), (1.8, {"ParamBodyAngleX": 5.657, "ParamAngleZ": 7.071, "ParamHairSide": 0.636}), (1.9, {}), (2.0, {"ParamBodyAngleX": 8.0, "ParamAngleZ": 10.0, "ParamHairSide": 0.9}), (2.1, {}), (2.2, {"ParamBodyAngleX": 5.657, "ParamAngleZ": 7.071, "ParamHairSide": 0.636}), (2.3, {}), (2.4, {"ParamBodyAngleX": 0.0, "ParamAngleZ": 0.0, "ParamHairSide": 0.0}), (2.5, {}), (2.6, {"ParamBodyAngleX": -5.657, "ParamAngleZ": -7.071, "ParamHairSide": -0.636}), (2.7, {}), (2.8, {"ParamBodyAngleX": -8.0, "ParamAngleZ": -10.0, "ParamHairSide": -0.9}), (2.9, {}), (3.0, {"ParamBodyAngleX": -5.657, "ParamAngleZ": -7.071, "ParamHairSide": -0.636}), (3.1, {}), (3.2, {"ParamBodyAngleX": -0.0, "ParamAngleZ": -0.0, "ParamHairSide": -0.0}), (3.4, {})]},
    "dance_spin_look": {"dur": 3.2, "keys": [(0.0, {}), (0.188, {"ParamHairSide": 0.707}), (0.375, {"ParamAngleX": 15.556, "ParamBodyAngleX": 6.364, "ParamHairSide": 1.0}), (0.562, {"ParamHairSide": 0.707}), (0.75, {"ParamAngleX": 22.0, "ParamBodyAngleX": 9.0, "ParamHairSide": 0.0}), (0.938, {"ParamHairSide": -0.707}), (1.125, {"ParamAngleX": 15.556, "ParamBodyAngleX": 6.364, "ParamHairSide": -1.0}), (1.312, {"ParamHairSide": -0.707}), (1.5, {"ParamAngleX": 0.0, "ParamBodyAngleX": 0.0, "ParamHairSide": -0.0}), (1.688, {"ParamHairSide": 0.707}), (1.875, {"ParamAngleX": -15.556, "ParamBodyAngleX": -6.364, "ParamHairSide": 1.0}), (2.062, {"ParamHairSide": 0.707}), (2.25, {"ParamAngleX": -22.0, "ParamBodyAngleX": -9.0, "ParamHairSide": 0.0}), (2.438, {"ParamHairSide": -0.707}), (2.625, {"ParamAngleX": -15.556, "ParamBodyAngleX": -6.364, "ParamHairSide": -1.0}), (2.812, {"ParamHairSide": -0.707}), (3.0, {"ParamAngleX": -0.0, "ParamBodyAngleX": -0.0, "ParamHairSide": -0.0}), (3.2, {})]},
    "look_around": {"dur": 3.2, "keys": [(0.0, {}), (0.5, {"ParamAngleX": 18, "ParamEyeBallX": -0.8}), (1.4, {"ParamAngleX": -18, "ParamEyeBallX": 0.8}), (2.3, {"ParamAngleY": 10, "ParamEyeBallY": 0.7}), (3.2, {})]},
    "peek_left": {"dur": 1.8, "keys": [(0.0, {}), (0.4, {"ParamAngleX": 20, "ParamAngleZ": 8, "ParamBodyAngleX": 4, "ParamEyeBallX": -0.8}), (1.3, {"ParamAngleX": 20, "ParamAngleZ": 8, "ParamBodyAngleX": 4, "ParamEyeBallX": -0.8}), (1.8, {})]},
    "peek_right": {"dur": 1.8, "keys": [(0.0, {}), (0.4, {"ParamAngleX": -20, "ParamAngleZ": -8, "ParamBodyAngleX": -4, "ParamEyeBallX": 0.8}), (1.3, {"ParamAngleX": -20, "ParamAngleZ": -8, "ParamBodyAngleX": -4, "ParamEyeBallX": 0.8}), (1.8, {})]},
    "bow_deep": {"dur": 2.4, "keys": [(0.0, {}), (0.3, {"ParamAngleY": 4}), (0.9, {"ParamAngleY": -26, "ParamBodyAngleX": 0}), (1.7, {"ParamAngleY": -24}), (2.4, {})]},
    "thinking_hmm": {"dur": 2.6, "keys": [(0.0, {}), (0.5, {"ParamAngleZ": 9, "ParamAngleX": 8, "ParamAngleY": 6, "ParamEyeBallX": 0.6, "ParamEyeBallY": 0.6}), (2.0, {"ParamAngleZ": 9, "ParamAngleX": 8, "ParamAngleY": 6, "ParamEyeBallX": 0.6, "ParamEyeBallY": 0.6}), (2.6, {})]},
    "shy_hide": {"dur": 2.2, "keys": [(0.0, {}), (0.4, {"Param19": 1.0, "ParamAngleY": -10, "ParamAngleZ": 8, "ParamEyeBallX": 0.5, "ParamEyeBallY": -0.5}), (1.7, {"Param19": 1.0, "ParamAngleY": -10, "ParamAngleZ": 8}), (2.2, {})]},
    "laugh": {"dur": 2.0, "keys": [(0.0, {"ParamAngleY": 0.0, "ParamBodyAngleX": 6.52, "ParamAngleZ": 0.0}), (0.042, {"ParamAngleY": 5.5, "ParamBodyAngleX": 6.92, "ParamAngleZ": 2.5}), (0.083, {"ParamAngleY": 9.53, "ParamBodyAngleX": 5.46, "ParamAngleZ": 4.33}), (0.125, {"ParamAngleY": 11.0, "ParamBodyAngleX": 2.54, "ParamAngleZ": 5.0}), (0.167, {"ParamAngleY": 9.53, "ParamBodyAngleX": -1.07, "ParamAngleZ": 4.33}), (0.208, {"ParamAngleY": 5.5, "ParamBodyAngleX": -4.38, "ParamAngleZ": 2.5}), (0.25, {"ParamAngleY": 0.0, "ParamBodyAngleX": -6.52, "ParamAngleZ": 0.0}), (0.292, {"ParamAngleY": -5.5, "ParamBodyAngleX": -6.92, "ParamAngleZ": -2.5}), (0.333, {"ParamAngleY": -9.53, "ParamBodyAngleX": -5.46, "ParamAngleZ": -4.33}), (0.375, {"ParamAngleY": -11.0, "ParamBodyAngleX": -2.54, "ParamAngleZ": -5.0}), (0.417, {"ParamAngleY": -9.53, "ParamBodyAngleX": 1.07, "ParamAngleZ": -4.33}), (0.458, {"ParamAngleY": -5.5, "ParamBodyAngleX": 4.38, "ParamAngleZ": -2.5}), (0.5, {"ParamAngleY": -0.0, "ParamBodyAngleX": 6.52, "ParamAngleZ": -0.0}), (0.542, {"ParamAngleY": 5.5, "ParamBodyAngleX": 6.92, "ParamAngleZ": 2.5}), (0.583, {"ParamAngleY": 9.53, "ParamBodyAngleX": 5.46, "ParamAngleZ": 4.33}), (0.625, {"ParamAngleY": 11.0, "ParamBodyAngleX": 2.54, "ParamAngleZ": 5.0}), (0.667, {"ParamAngleY": 9.53, "ParamBodyAngleX": -1.07, "ParamAngleZ": 4.33}), (0.708, {"ParamAngleY": 5.5, "ParamBodyAngleX": -4.38, "ParamAngleZ": 2.5}), (0.75, {"ParamAngleY": 0.0, "ParamBodyAngleX": -6.52, "ParamAngleZ": 0.0}), (0.792, {"ParamAngleY": -5.5, "ParamBodyAngleX": -6.92, "ParamAngleZ": -2.5}), (0.833, {"ParamAngleY": -9.53, "ParamBodyAngleX": -5.46, "ParamAngleZ": -4.33}), (0.875, {"ParamAngleY": -11.0, "ParamBodyAngleX": -2.54, "ParamAngleZ": -5.0}), (0.917, {"ParamAngleY": -9.53, "ParamBodyAngleX": 1.07, "ParamAngleZ": -4.33}), (0.958, {"ParamAngleY": -5.5, "ParamBodyAngleX": 4.38, "ParamAngleZ": -2.5}), (1.0, {"ParamAngleY": -0.0, "ParamBodyAngleX": 6.52, "ParamAngleZ": -0.0}), (1.042, {"ParamAngleY": 5.5, "ParamBodyAngleX": 6.92, "ParamAngleZ": 2.5}), (1.083, {"ParamAngleY": 9.53, "ParamBodyAngleX": 5.46, "ParamAngleZ": 4.33}), (1.125, {"ParamAngleY": 11.0, "ParamBodyAngleX": 2.54, "ParamAngleZ": 5.0}), (1.167, {"ParamAngleY": 9.53, "ParamBodyAngleX": -1.07, "ParamAngleZ": 4.33}), (1.208, {"ParamAngleY": 5.5, "ParamBodyAngleX": -4.38, "ParamAngleZ": 2.5}), (1.25, {"ParamAngleY": 0.0, "ParamBodyAngleX": -6.52, "ParamAngleZ": 0.0}), (1.292, {"ParamAngleY": -5.5, "ParamBodyAngleX": -6.92, "ParamAngleZ": -2.5}), (1.333, {"ParamAngleY": -9.53, "ParamBodyAngleX": -5.46, "ParamAngleZ": -4.33}), (1.375, {"ParamAngleY": -11.0, "ParamBodyAngleX": -2.54, "ParamAngleZ": -5.0}), (1.417, {"ParamAngleY": -9.53, "ParamBodyAngleX": 1.07, "ParamAngleZ": -4.33}), (1.458, {"ParamAngleY": -5.5, "ParamBodyAngleX": 4.38, "ParamAngleZ": -2.5}), (1.5, {"ParamAngleY": -0.0, "ParamBodyAngleX": 6.52, "ParamAngleZ": -0.0}), (1.542, {"ParamAngleY": 5.5, "ParamBodyAngleX": 6.92, "ParamAngleZ": 2.5}), (1.583, {"ParamAngleY": 9.53, "ParamBodyAngleX": 5.46, "ParamAngleZ": 4.33}), (1.625, {"ParamAngleY": 11.0, "ParamBodyAngleX": 2.54, "ParamAngleZ": 5.0}), (1.667, {"ParamAngleY": 9.53, "ParamBodyAngleX": -1.07, "ParamAngleZ": 4.33}), (1.708, {"ParamAngleY": 5.5, "ParamBodyAngleX": -4.38, "ParamAngleZ": 2.5}), (1.75, {"ParamAngleY": 0.0, "ParamBodyAngleX": -6.52, "ParamAngleZ": 0.0}), (1.792, {"ParamAngleY": -5.5, "ParamBodyAngleX": -6.92, "ParamAngleZ": -2.5}), (1.833, {"ParamAngleY": -9.53, "ParamBodyAngleX": -5.46, "ParamAngleZ": -4.33}), (1.875, {"ParamAngleY": -11.0, "ParamBodyAngleX": -2.54, "ParamAngleZ": -5.0}), (1.917, {"ParamAngleY": -9.53, "ParamBodyAngleX": 1.07, "ParamAngleZ": -4.33}), (1.958, {"ParamAngleY": -5.5, "ParamBodyAngleX": 4.38, "ParamAngleZ": -2.5}), (2.0, {"ParamAngleY": -0.0, "ParamBodyAngleX": 6.52, "ParamAngleZ": -0.0})]},
    "sad_droop": {"dur": 2.4, "keys": [(0.0, {}), (0.8, {"ParamAngleY": -16, "ParamAngleZ": 5, "ParamHairSide": 0.2, "blink": 0.35}), (1.8, {"ParamAngleY": -16, "ParamAngleZ": 5, "blink": 0.35}), (2.4, {})]},
    "angry_stomp": {"dur": 1.9, "keys": [(0.0, {}), (0.15, {"ParamBodyAngleX": 8, "ParamAngleY": -12, "ParamAngleZ": 5}), (0.35, {"ParamBodyAngleX": -8, "ParamAngleY": -6, "ParamAngleZ": -5}), (0.55, {"ParamBodyAngleX": 8, "ParamAngleY": -12, "ParamAngleZ": 5}), (0.75, {"ParamBodyAngleX": -8, "ParamAngleY": -6, "ParamAngleZ": -5}), (0.95, {"ParamBodyAngleX": 8, "ParamAngleY": -12, "ParamAngleZ": 5}), (1.15, {"ParamBodyAngleX": -8, "ParamAngleY": -6, "ParamAngleZ": -5}), (1.35, {"ParamBodyAngleX": 8, "ParamAngleY": -12, "ParamAngleZ": 5}), (1.55, {"ParamBodyAngleX": -8, "ParamAngleY": -6, "ParamAngleZ": -5}), (1.9, {})]},
    "sleepy_nod": {"dur": 3.2, "keys": [(0.0, {}), (0.188, {"ParamAngleY": 0.364}), (0.375, {"ParamAngleY": 3.0}), (0.562, {"ParamAngleY": 0.364}), (0.75, {"ParamAngleY": -6.0}), (0.938, {"ParamAngleY": -12.364}), (1.125, {"ParamAngleY": -15.0}), (1.312, {"ParamAngleY": -12.364}), (1.5, {"ParamAngleY": -6.0}), (1.688, {"ParamAngleY": 0.364}), (1.875, {"ParamAngleY": 3.0}), (2.062, {"ParamAngleY": 0.364}), (2.25, {"ParamAngleY": -6.0}), (2.438, {"ParamAngleY": -12.364}), (2.625, {"ParamAngleY": -15.0}), (2.812, {"ParamAngleY": -12.364}), (3.0, {"ParamAngleY": -6.0, "blink": 0.45}), (3.2, {})]},
    "wink_tilt": {"dur": 1.4, "keys": [(0.0, {}), (0.2, {"ParamAngleZ": 8, "blink": 0.9}), (0.9, {"ParamAngleZ": 8, "blink": 0.9}), (1.4, {})]},
    "hair_flip": {"dur": 1.8, "keys": [(0.0, {}), (0.1, {"ParamHairSide": 0.707}), (0.2, {"ParamHairSide": 1.0}), (0.3, {"ParamHairSide": 0.707, "ParamAngleZ": 8, "ParamAngleX": 10}), (0.4, {"ParamHairSide": 0.0}), (0.5, {"ParamHairSide": -0.707}), (0.6, {"ParamHairSide": -1.0}), (0.7, {"ParamHairSide": -0.707}), (0.8, {"ParamHairSide": -0.0}), (0.9, {"ParamHairSide": 0.707}), (1.0, {"ParamHairSide": 1.0, "ParamAngleZ": -6, "ParamAngleX": -8}), (1.1, {"ParamHairSide": 0.707}), (1.2, {"ParamHairSide": 0.0}), (1.3, {"ParamHairSide": -0.707}), (1.4, {"ParamHairSide": -1.0}), (1.5, {"ParamHairSide": -0.707}), (1.6, {"ParamHairSide": -0.0}), (1.8, {})]},
    "flower_wiggle": {"dur": 2.2, "keys": [(0.0, {}), (0.083, {"Param14": 0.854, "ParamAngleZ": 2.828}), (0.167, {"Param14": 1.0, "ParamAngleZ": 4.0}), (0.25, {"Param14": 0.854, "ParamAngleZ": 2.828}), (0.333, {"Param14": 0.5, "ParamAngleZ": 0.0}), (0.417, {"Param14": 0.146, "ParamAngleZ": -2.828}), (0.5, {"Param14": 0.0, "ParamAngleZ": -4.0}), (0.583, {"Param14": 0.146, "ParamAngleZ": -2.828}), (0.667, {"Param14": 0.5, "ParamAngleZ": -0.0}), (0.75, {"Param14": 0.854, "ParamAngleZ": 2.828}), (0.833, {"Param14": 1.0, "ParamAngleZ": 4.0}), (0.917, {"Param14": 0.854, "ParamAngleZ": 2.828}), (1.0, {"Param14": 0.5, "ParamAngleZ": 0.0}), (1.083, {"Param14": 0.146, "ParamAngleZ": -2.828}), (1.167, {"Param14": 0.0, "ParamAngleZ": -4.0}), (1.25, {"Param14": 0.146, "ParamAngleZ": -2.828}), (1.333, {"Param14": 0.5, "ParamAngleZ": -0.0}), (1.417, {"Param14": 0.854, "ParamAngleZ": 2.828}), (1.5, {"Param14": 1.0, "ParamAngleZ": 4.0}), (1.583, {"Param14": 0.854, "ParamAngleZ": 2.828}), (1.667, {"Param14": 0.5, "ParamAngleZ": 0.0}), (1.75, {"Param14": 0.146, "ParamAngleZ": -2.828}), (1.833, {"Param14": 0.0, "ParamAngleZ": -4.0}), (1.917, {"Param14": 0.146, "ParamAngleZ": -2.828}), (2.0, {"Param14": 0.5, "ParamAngleZ": -0.0}), (2.2, {})]},
    "stretch": {"dur": 2.8, "keys": [(0.0, {}), (0.7, {"ParamAngleY": 14, "blink": 0.7}), (1.9, {"ParamAngleY": 14, "blink": 0.7}), (2.8, {})]},
    "excited_jump": {"dur": 1.8, "keys": [(0.0, {}), (0.067, {"ParamAngleY": 7.95, "ParamHairSide": 0.636}), (0.133, {"ParamAngleY": 10.0, "ParamHairSide": 0.9}), (0.2, {"ParamAngleY": 7.95, "ParamHairSide": 0.636}), (0.267, {"ParamAngleY": 3.0, "ParamHairSide": 0.0}), (0.333, {"ParamAngleY": -1.95, "ParamHairSide": -0.636}), (0.4, {"ParamAngleY": -4.0, "ParamHairSide": -0.9}), (0.467, {"ParamAngleY": -1.95, "ParamHairSide": -0.636}), (0.533, {"ParamAngleY": 3.0, "ParamHairSide": -0.0}), (0.6, {"ParamAngleY": 7.95, "ParamHairSide": 0.636}), (0.667, {"ParamAngleY": 10.0, "ParamHairSide": 0.9}), (0.733, {"ParamAngleY": 7.95, "ParamHairSide": 0.636}), (0.8, {"ParamAngleY": 3.0, "ParamHairSide": 0.0}), (0.867, {"ParamAngleY": -1.95, "ParamHairSide": -0.636}), (0.933, {"ParamAngleY": -4.0, "ParamHairSide": -0.9}), (1.0, {"ParamAngleY": -1.95, "ParamHairSide": -0.636}), (1.067, {"ParamAngleY": 3.0, "ParamHairSide": -0.0}), (1.133, {"ParamAngleY": 7.95, "ParamHairSide": 0.636}), (1.2, {"ParamAngleY": 10.0, "ParamHairSide": 0.9}), (1.267, {"ParamAngleY": 7.95, "ParamHairSide": 0.636}), (1.333, {"ParamAngleY": 3.0, "ParamHairSide": 0.0}), (1.4, {"ParamAngleY": -1.95, "ParamHairSide": -0.636}), (1.467, {"ParamAngleY": -4.0, "ParamHairSide": -0.9}), (1.533, {"ParamAngleY": -1.95, "ParamHairSide": -0.636}), (1.6, {"ParamAngleY": 3.0, "ParamHairSide": -0.0, "Param19": 0.7}), (1.8, {})]},
    "whisper": {"dur": 2.2, "keys": [(0.0, {}), (0.4, {"ParamAngleZ": 10, "ParamAngleX": -12, "ParamEyeBallX": 0.6}), (1.8, {"ParamAngleZ": 10, "ParamAngleX": -12, "ParamEyeBallX": 0.6}), (2.2, {})]},
    "facepalm_oops": {"dur": 2.0, "keys": [(0.0, {}), (0.4, {"ParamAngleY": -14, "ParamAngleZ": -6, "Param19": 0.7, "blink": 0.5}), (1.5, {"ParamAngleY": -14, "ParamAngleZ": -6, "Param19": 0.7}), (2.0, {})]},
})

GESTURE_NAMES = list(GESTURES.keys())  # 확장 제스처 포함(위의 update 이후에 다시 계산해야 새 제스처가 AI 에게 보인다)
