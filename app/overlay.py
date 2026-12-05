"""화면 구석에 뜨는 아바타 오버레이 창 (glfw + OpenGL + live2d-py).

- 투명 / 프레임리스 / 항상 위. 기본 위치는 화면 오른쪽 아래 구석, 작은 크기.
- 마우스 왼쪽 드래그로 이동, 휠로 크기 조절, 더블클릭으로 쓰다듬기 반응.
- 투명 방식 (환경에 따라 자동 선택)
    1) glfw 투명 프레임버퍼(알파 합성)        : 일반 Windows(DWM) - 부드러운 가장자리
    2) Win32 색상 키(SetLayeredWindowAttributes): Wine / Winlator 처럼 1) 이 안 되는 곳
    3) 단색 배경 창                            : 둘 다 안 될 때
"""
from __future__ import annotations

import ctypes
import glob
import os
import sys
from pathlib import Path
from typing import Callable, Optional

import glfw
import live2d
from OpenGL.GL import (GL_BLEND, GL_COLOR_BUFFER_BIT, GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_SRC_ALPHA,
                       glBlendFunc, glClear, glClearColor, glEnable, glViewport)

KEY_COLOR = (1.0, 0.0, 1.0)          # 색상 키 모드에서 '투명으로 취급할' 색 (마젠타)
DEFAULT_SIZE = (300, 420)


def _hwnd(window) -> Optional[int]:
    if sys.platform != "win32":
        return None
    try:
        return glfw.get_win32_window(window)
    except Exception:
        return None


class Overlay:
    def __init__(self, model_json: str, size=DEFAULT_SIZE, margin=24, mode: str = "auto"):
        """mode: auto | alpha | colorkey | solid"""
        if not glfw.init():
            try:
                _c, _d = glfw.get_error()
            except Exception:
                _d = "?"
            raise RuntimeError(f"glfw 초기화 실패: {_d}")
        self.size = list(size)
        self.margin = margin
        self.mode = mode
        self.window = None
        self.model: Optional["live2d.Model"] = None
        self._drag = None
        self._on_pet: Optional[Callable[[float, float], None]] = None
        self._on_close: Optional[Callable[[], None]] = None
        self._last_click = 0.0
        self.bg = (0.0, 0.0, 0.0, 0.0)
        self._create_window()
        self._load_model(model_json)
        self._place_corner()

    # ---------------------------------------------------------------- 창
    # live2d-py 셰이더는 전부 '#version 120' (OpenGL 2.1) 이라 3.3 이 꼭 필요하지 않다.
    # Wine/Winlator 의 OpenGL(Mesa/Zink/virgl)은 3.3 compat 을 못 주는 경우가 많아서 단계적으로 낮춰 시도한다.
    GL_TIERS = [(3, 3, "compat"), (3, 0, "compat"), (2, 1, "none"), (0, 0, "none")]   # 마지막은 힌트 없음(드라이버 기본값)

    def _hints(self, alpha: bool, tier=(3, 3, "compat"), visible: bool = False):
        glfw.default_window_hints()
        glfw.window_hint(glfw.DECORATED, glfw.FALSE)
        glfw.window_hint(glfw.FLOATING, glfw.TRUE)
        glfw.window_hint(glfw.RESIZABLE, glfw.FALSE)
        glfw.window_hint(glfw.FOCUS_ON_SHOW, glfw.FALSE)
        glfw.window_hint(glfw.ALPHA_BITS, 8)
        glfw.window_hint(glfw.TRANSPARENT_FRAMEBUFFER, glfw.TRUE if alpha else glfw.FALSE)
        major, minor, prof = tier
        if major:
            glfw.window_hint(glfw.CONTEXT_VERSION_MAJOR, major)
            glfw.window_hint(glfw.CONTEXT_VERSION_MINOR, minor)
            if prof == "compat" and (major, minor) >= (3, 2):
                glfw.window_hint(glfw.OPENGL_PROFILE, glfw.OPENGL_COMPAT_PROFILE)
        glfw.window_hint(glfw.VISIBLE, glfw.TRUE if visible else glfw.FALSE)

    def _create_window(self):
        from crashlog import log, step
        order = {"auto": ["alpha", "colorkey", "solid"], "alpha": ["alpha"],
                 "colorkey": ["colorkey"], "solid": ["solid"]}[self.mode]
        errs = []
        for m in order:
            for tier in self.GL_TIERS:
                self._hints(alpha=(m == "alpha"), tier=tier)
                w = glfw.create_window(self.size[0], self.size[1], "Avatar", None, None)
                if not w:
                    try:
                        code, desc = glfw.get_error()
                        errs.append(f"{m}/GL{tier[0]}.{tier[1]}: {desc}")
                    except Exception:
                        errs.append(f"{m}/GL{tier[0]}.{tier[1]}: 창 생성 실패")
                    continue
                glfw.make_context_current(w)
                try:
                    glfw.swap_interval(1)
                except Exception:
                    pass
                if m == "alpha":
                    # 실제로 투명이 켜졌는지 확인 (Wine 등에서는 요청해도 꺼져 있을 수 있다)
                    has_alpha = bool(glfw.get_window_attrib(w, glfw.TRANSPARENT_FRAMEBUFFER))
                    if not has_alpha and len(order) > 1:
                        glfw.destroy_window(w)
                        errs.append(f"alpha/GL{tier[0]}.{tier[1]}: 투명 프레임버퍼 미지원")
                        break                              # GL 단계가 아니라 모드 문제 -> 다음 모드
                    self.bg = (0.0, 0.0, 0.0, 0.0)
                elif m == "colorkey":
                    self._enable_color_key(w)
                    self.bg = (*KEY_COLOR, 1.0) if self.mode != "solid" else self.bg
                else:
                    self.bg = (0.93, 0.95, 0.99, 1.0)
                self.window = w
                if m == "colorkey" and self.bg[3] == 1.0 and self.bg[:3] != KEY_COLOR:
                    m = "solid"                      # 색상 키를 못 켠 경우
                self.mode = m
                self.gl_tier = tier
                try:
                    ver = glfw.get_window_attrib(w, glfw.CONTEXT_VERSION_MAJOR), glfw.get_window_attrib(w, glfw.CONTEXT_VERSION_MINOR)
                except Exception:
                    ver = "?"
                log(f"오버레이 창 생성 성공: 모드={m}, GL 요청={tier[0]}.{tier[1]}, 실제 컨텍스트={ver}")
                step(f"오버레이 창 OK 모드={m} GL={ver}")
                break
            if self.window:
                break
        if not self.window:
            detail = " | ".join(errs[-8:])
            log(f"오버레이 창 생성 전부 실패: {detail}")
            raise RuntimeError("OpenGL 창을 만들 수 없습니다 (" + detail + ")")

        glfw.set_mouse_button_callback(self.window, self._on_mouse)
        glfw.set_cursor_pos_callback(self.window, self._on_cursor)
        glfw.set_scroll_callback(self.window, self._on_scroll)
        glfw.set_key_callback(self.window, self._on_key)

    def _enable_color_key(self, window):
        h = _hwnd(window)
        if h is None:
            self.mode = "solid"
            self.bg = (0.93, 0.95, 0.99, 1.0)
            return
        try:
            user32 = ctypes.windll.user32
            GWL_EXSTYLE, WS_EX_LAYERED, LWA_COLORKEY = -20, 0x80000, 0x1
            style = user32.GetWindowLongW(h, GWL_EXSTYLE)
            user32.SetWindowLongW(h, GWL_EXSTYLE, style | WS_EX_LAYERED)
            rgb = int(KEY_COLOR[0] * 255) | (int(KEY_COLOR[1] * 255) << 8) | (int(KEY_COLOR[2] * 255) << 16)
            user32.SetLayeredWindowAttributes(h, rgb, 0, LWA_COLORKEY)
        except Exception:
            self.mode = "solid"
            self.bg = (0.93, 0.95, 0.99, 1.0)

    # ---- 모델 텍스처 안전 축소 ---------------------------------------------------------------
    # 사용자 모델의 텍스처는 8192x8192(RGBA 256MB, 밉맵 포함 약 340MB)다. Wine/Winlator 같은 GL 구현은
    # 이런 큰 텍스처에서 NULL 을 돌려주고, live2d 네이티브 코드가 그걸 역참조해 즉사(access violation)한다.
    # 파이썬 예외가 아니라서 잡을 수 없으므로, 로드 '전에' GL 한도와 환경을 보고 미리 줄인 사본으로 로드한다.
    SAFE_TEX = 4096

    def _gl_max_texture(self) -> int:
        """GL_MAX_TEXTURE_SIZE 를 읽는다. PyOpenGL 의 glGetIntegerv 는 결과 변환 때 numpy 를 '그 자리에서 처음' import 하는데,
        Wine/Winlator 에서는 GL 컨텍스트가 켜진 상태의 그 import 가 네이티브 치명 예외(0x80000100)로 즉사한다(파이썬 except 로 못 잡음).
        그래서 numpy 를 거치지 않고 opengl32 의 glGetIntegerv 를 ctypes 로 직접 부른다."""
        try:
            import ctypes
            GL_MAX_TEXTURE_SIZE = 0x0D33
            lib = ctypes.WinDLL("opengl32") if os.name == "nt" else ctypes.CDLL("libGL.so.1")
            fn = lib.glGetIntegerv
            fn.argtypes = [ctypes.c_uint, ctypes.POINTER(ctypes.c_int)]
            fn.restype = None
            v = ctypes.c_int(0)
            fn(GL_MAX_TEXTURE_SIZE, ctypes.byref(v))
            return v.value if v.value > 0 else 2048
        except Exception:
            return 2048

    def _prepare_safe_model(self, model_json: str) -> str:
        """텍스처가 한도(SAFE_TEX, GL 한도 중 작은 쪽)를 넘으면 임시 폴더에 줄여서 복사하고 그 model3.json 경로를 돌려준다."""
        import json, shutil, tempfile, hashlib
        from pathlib import Path
        from crashlog import log, step
        try:
            from PIL import Image
        except Exception:
            return model_json
        src = Path(model_json)
        try:
            mj = json.loads(src.read_text(encoding="utf-8"))
            texs = (mj.get("FileReferences") or {}).get("Textures") or []
            limit = min(self.SAFE_TEX, self._gl_max_texture())
            if os.environ.get("AVATAR_FULL_TEXTURE") == "1":      # 고성능 PC 에서 원본 화질을 쓰고 싶을 때
                limit = max(limit, 8192)
            need = False
            for t in texs:
                with Image.open(src.parent / t) as im:
                    if max(im.size) > limit:
                        need = True
            log(f"모델 텍스처 점검: GL 한도={self._gl_max_texture()}, 사용 한도={limit}, 축소 필요={need}")
            if not need:
                return model_json
            key = hashlib.md5((str(src.resolve()) + str(src.stat().st_mtime) + str(limit)).encode()).hexdigest()[:10]
            out = Path(tempfile.gettempdir()) / f"avatar_model_{key}"
            dst_json = out / src.name
            if dst_json.exists():
                step("축소 모델 캐시 사용")
                return str(dst_json)
            step(f"모델 텍스처 축소 시작 -> {limit}px")
            shutil.copytree(src.parent, out, dirs_exist_ok=True)
            for t in texs:
                f = out / t
                with Image.open(f) as im:
                    im.load()
                    if max(im.size) > limit:
                        k = limit / max(im.size)
                        small = im.resize((max(1, int(im.size[0] * k)), max(1, int(im.size[1] * k))), Image.LANCZOS)
                        small.save(f, optimize=False)
                        log(f"텍스처 축소: {t} {im.size} -> {small.size}")
            step("모델 텍스처 축소 완료")
            return str(dst_json)
        except Exception as e:
            log(f"텍스처 축소 실패(원본으로 진행): {type(e).__name__}: {e}")
            return model_json

    def _load_model(self, model_json: str):
        from crashlog import step
        step("모델 로드 1: live2d.init")
        live2d.init()
        step("모델 로드 2: live2d.glInit")
        live2d.glInit()
        step("모델 로드 3: 텍스처 점검/축소")
        model_json = self._prepare_safe_model(model_json)
        step("모델 로드 4: LoadModelJson (여기서 죽으면 네이티브 크래시)")
        self.model = live2d.Model()
        self.model.LoadModelJson(model_json)
        step("모델 로드 5: Resize/설정")
        self.model.Resize(*self.size)
        self.model.SetAutoBlink(False)       # 엔진이 담당
        self.model.SetAutoBreath(False)
        # 머리 위치(창 크기에 대한 비율). 렌더링된 알파에서 측정해 갱신한다(아래 _measure_head). 처음엔 이 모델의 실측값.
        self._head = {"top": 0.188, "center": 0.381, "chin": 0.574, "cx": 0.523}
        self._head_for_size = None          # 마지막으로 측정한 창 크기
        self._head_tries = 0
        step("모델 로드 완료")

    def _work_area(self):
        mon = glfw.get_primary_monitor()
        try:
            x, y, w, h = glfw.get_monitor_workarea(mon)
        except Exception:
            vm = glfw.get_video_mode(mon)
            x, y, w, h = 0, 0, vm.size.width, vm.size.height
        return x, y, w, h

    def _place_corner(self):
        x, y, w, h = self._work_area()
        glfw.set_window_pos(self.window, x + w - self.size[0] - self.margin, y + h - self.size[1] - self.margin)
        glfw.show_window(self.window)

    # ---------------------------------------------------------------- 입력
    def _on_mouse(self, win, button, action, mods):
        import time
        if button != glfw.MOUSE_BUTTON_LEFT:
            return
        if action == glfw.PRESS:
            x, y = glfw.get_cursor_pos(win)
            wx, wy = glfw.get_window_pos(win)
            self._drag = (x, y, wx, wy, time.time())
        elif action == glfw.RELEASE and self._drag:
            x, y = glfw.get_cursor_pos(win)
            moved = abs(x - self._drag[0]) + abs(y - self._drag[1])
            if moved < 5 and self._on_pet:
                self._on_pet(x / self.size[0], y / self.size[1])
            self._drag = None

    def _on_cursor(self, win, x, y):
        if self._drag:
            dx, dy = x - self._drag[0], y - self._drag[1]
            wx, wy = glfw.get_window_pos(win)
            glfw.set_window_pos(win, int(wx + dx), int(wy + dy))

    def _on_scroll(self, win, dx, dy):
        k = 1.06 if dy > 0 else 1 / 1.06
        w = int(min(900, max(160, self.size[0] * k)))
        h = int(w * DEFAULT_SIZE[1] / DEFAULT_SIZE[0])
        self.resize(w, h)

    def _on_key(self, win, key, sc, action, mods):
        if key == glfw.KEY_ESCAPE and action == glfw.PRESS and self._on_close:
            self._on_close()

    # ---------------------------------------------------------------- 공개 API
    def set_handlers(self, on_pet=None, on_close=None):
        self._on_pet, self._on_close = on_pet, on_close

    def resize(self, w: int, h: int):
        self.size = [w, h]
        glfw.set_window_size(self.window, w, h)
        self.model.Resize(w, h)

    def head_anchor(self) -> tuple[int, int]:
        """말풍선을 띄울 화면 좌표(머리끝 바로 위, 머리 가로 중심, 화면 픽셀)."""
        wx, wy = glfw.get_window_pos(self.window)
        return wx + int(self.size[0] * self._head["cx"]), wy + int(self.size[1] * self._head["top"])

    def head_center(self) -> tuple[int, int]:
        """생각 풍선 꼬리가 가리킬 화면 좌표(머리 중심, 화면 픽셀)."""
        wx, wy = glfw.get_window_pos(self.window)
        return wx + int(self.size[0] * self._head["cx"]), wy + int(self.size[1] * self._head["center"])

    def window_rect(self) -> tuple[int, int, int, int]:
        wx, wy = glfw.get_window_pos(self.window)
        return wx, wy, self.size[0], self.size[1]

    def should_close(self) -> bool:
        return bool(glfw.window_should_close(self.window))

    def poll(self):
        glfw.poll_events()

    def begin_frame(self, dt: float):
        glfw.make_context_current(self.window)
        fw, fh = glfw.get_framebuffer_size(self.window)
        glViewport(0, 0, fw, fh)
        live2d.clearBuffer(*self.bg)
        self.model.Update(dt)

    def end_frame(self):
        self.model.Draw()
        # 창 크기가 바뀌었거나 처음 몇 프레임엔 그려진 그림에서 머리 위치를 다시 잰다(모델·크기가 달라도 풍선이 머리에 맞는다).
        if self._head_for_size != tuple(self.size) and self._head_tries < 12:
            self._head_tries += 1
            try:
                if self._measure_head():
                    self._head_for_size = tuple(self.size); self._head_tries = 0
            except Exception:
                self._head_tries = 12                       # 읽기가 안 되는 환경은 포기하고 기본 비율을 쓴다
        glfw.swap_buffers(self.window)

    # 머리 비율: 모델이 그려진 높이(머리끝~발끝)에 대한 비율. 이 모델에서 피부색(얼굴) 분석으로 확인한 값:
    # 머리끝 y79, 이마 y110, 턱 끝 y≈238 (창 420 기준) → 머리 중심은 머리끝에서 모델 높이의 약 23.8% 아래, 턱은 약 46.6% 아래.
    HEAD_CENTER_K = 0.238
    HEAD_CHIN_K = 0.466

    def _measure_head(self) -> bool:
        """방금 그린 프레임에서 '머리끝'과 '모델이 그려진 아래 끝'만 잰다(윤곽은 안정적이다). 머리 중심·턱은 그 높이에 고정 비율을 곱해 구한다.
        (폭 프로필로 목을 찾는 방식은 어깨·땋은 머리 때문에 창 크기마다 값이 흔들려 쓰지 않는다.) 성공하면 True."""
        from OpenGL.GL import glReadPixels, GL_RGBA, GL_UNSIGNED_BYTE
        import numpy as _np
        fw, fh = glfw.get_framebuffer_size(self.window)
        if fw < 40 or fh < 40:
            return False
        raw = glReadPixels(0, 0, fw, fh, GL_RGBA, GL_UNSIGNED_BYTE)
        img = _np.frombuffer(raw, dtype=_np.uint8).reshape(fh, fw, 4)[::-1]               # 위가 0 이 되게 뒤집는다
        if self.mode in ("solid", "colorkey"):
            # 불투명 배경이면 알파가 전부 255 라서 배경색과 다른 픽셀을 모델로 본다
            bg = _np.array([int(round(c * 255)) for c in self.bg[:3]], dtype=_np.int16)
            a = _np.abs(img[:, :, :3].astype(_np.int16) - bg).sum(axis=2) > 30
        else:
            a = img[:, :, 3] > 40
        rows = a.sum(axis=1)
        ys = _np.nonzero(rows > 0)[0]
        if len(ys) < fh * 0.2:
            return False                                       # 아직 모델이 안 그려졌다
        top, bot = int(ys[0]), int(ys[-1])
        span = bot - top
        if span < fh * 0.2:
            return False
        head_xs = _np.nonzero(a[top:top + max(2, int(span * self.HEAD_CHIN_K))])[1]       # 머리(턱까지) 구간의 가로 중심
        self._head = {"top": top / fh, "center": (top + span * self.HEAD_CENTER_K) / fh,
                      "chin": (top + span * self.HEAD_CHIN_K) / fh, "cx": float(head_xs.mean()) / fw}
        return True

    def close(self):
        try:
            live2d.dispose()
        except Exception:
            pass
        glfw.terminate()


def find_model_json(base: Path) -> Optional[str]:
    """base 아래에서 *.model3.json 을 찾는다. _devtest 같은 개발용 폴더는 제외."""
    for p in sorted(Path(base).rglob("*.model3.json")):
        if "_devtest" in p.parts:
            continue
        return str(p)
    return None
