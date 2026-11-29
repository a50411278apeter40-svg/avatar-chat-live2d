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

    def _load_model(self, model_json: str):
        live2d.init()
        live2d.glInit()
        self.model = live2d.Model()
        self.model.LoadModelJson(model_json)
        self.model.Resize(*self.size)
        self.model.SetAutoBlink(False)       # 엔진이 담당
        self.model.SetAutoBreath(False)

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
        """말풍선을 띄울 화면 좌표(머리 위 중앙, 화면 픽셀)."""
        wx, wy = glfw.get_window_pos(self.window)
        return wx + self.size[0] // 2, wy + int(self.size[1] * 0.10)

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
        glfw.swap_buffers(self.window)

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
