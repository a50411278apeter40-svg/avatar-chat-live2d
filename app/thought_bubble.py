"""생각 풍선 (구름 모양, tkinter 별도 프레임리스 창).

ReAct 방식의 '추론·도구 사용·결과'를 보여 준다. 말풍선(bubble.py)과 완전히 분리돼 있어 말(TTS)과 섞이지 않는다.
- 구름 모양 윤곽 + 꼬리 쪽 점점 작아지는 동그라미 3개(만화 속 생각 풍선).
- 줄이 쌓이는 로그: 최근 MAX_LINES 줄을 보여 준다. 종류별 아이콘 💭(생각) 🔧(도구 사용) 👀(결과) ⚠(주의) ℹ(안내).
- 아바타 머리 '옆'에 놓여 말풍선(머리 위)과 겹치지 않는다. 화면 가장자리를 벗어나지 않는다.
- 모서리 투명: Windows 는 -transparentcolor, 그 외는 불투명 사각 배경으로 폴백(구름 그림은 그대로).
"""
from __future__ import annotations

import math
import tkinter as tk
import tkinter.font as tkfont
from typing import List, Optional, Tuple

from bubble import FONT_CANDIDATES, TRANSPARENT, _pick_font

ICONS = {"think": "💭", "act": "🔧", "observe": "👀", "warn": "⚠", "note": "ℹ", "wait": "💭"}
COLORS = {                    # (글자색, 아이콘 뒤 강조 없음)
    "think": "#4a3f78", "act": "#1f5f8b", "observe": "#3d6b4f", "warn": "#9a4a1c", "note": "#6b6f80", "wait": "#7a6fb0",
}
FALLBACK_BG = "#2a2d3a"        # 창 투명화가 안 되는 환경(Wine/Winlator 일부)의 바탕색: 구름(연보라)과 확실히 구분되는 어두운 색
MAX_LINES = 7                  # 한 번에 보여 줄 줄 수(넘으면 오래된 줄부터 밀려난다)
MAX_LINE_CHARS = 90            # 한 줄의 최대 글자 수(넘으면 …)


def kind_of(kind: str, text: str) -> str:
    """도구 결과가 오류·경고면 주의 표시로 바꾼다."""
    if kind == "observe" and text.startswith(("⚠", "오류", "도구 오류", "경고")):
        return "warn"
    return kind if kind in ICONS else "note"


def cloud_ellipses(w: int, h: int, seed: int = 7) -> List[Tuple[float, float, float, float]]:
    """w x h 안을 둥실한 구름 윤곽으로 채우는 타원들(x0,y0,x1,y1). 가운데 큰 타원 + 가장자리 작은 타원들이 겹쳐 물결 모양이 된다."""
    out = [(w * 0.07, h * 0.12, w * 0.93, h * 0.88)]                         # 몸통
    rng = seed
    def rnd():                                                              # 시드 고정 의사난수: 크기가 같으면 같은 구름
        nonlocal rng
        rng = (rng * 1103515245 + 12345) & 0x7fffffff
        return rng / 0x7fffffff
    r_x = w * 0.12
    n_top = max(4, int(w / (r_x * 1.5)))
    for i in range(n_top):                                                  # 위쪽 물결
        cx = w * 0.10 + (w * 0.80) * (i + 0.5) / n_top
        rr = r_x * (0.85 + 0.35 * rnd())
        out.append((cx - rr, h * 0.02, cx + rr, h * 0.02 + rr * 1.5))
    for i in range(n_top):                                                  # 아래쪽 물결
        cx = w * 0.10 + (w * 0.80) * (i + 0.5) / n_top
        rr = r_x * (0.85 + 0.35 * rnd())
        out.append((cx - rr, h * 0.98 - rr * 1.5, cx + rr, h * 0.98))
    r_y = h * 0.16
    n_side = max(2, int(h / (r_y * 1.5)))
    for i in range(n_side):                                                 # 양옆 물결
        cy = h * 0.12 + (h * 0.76) * (i + 0.5) / n_side
        rr = r_y * (0.85 + 0.3 * rnd())
        out.append((w * 0.01, cy - rr, w * 0.01 + rr * 1.5, cy + rr))
        out.append((w * 0.99 - rr * 1.5, cy - rr, w * 0.99, cy + rr))
    return out


class ThoughtBubble:
    MAX_W = 360
    PAD_X, PAD_Y = 30, 26
    TAIL_W, TAIL_H = 44, 40                       # 꼬리(점점 작아지는 동그라미) 영역

    def __init__(self, root: tk.Tk, font_size: int = 11):
        self.root = root
        self.win = tk.Toplevel(root)
        self.win.withdraw()
        self.win.overrideredirect(True)
        self.win.attributes("-topmost", True)
        self.transparent_ok = False
        try:
            self.win.attributes("-transparentcolor", TRANSPARENT)
            self.win.configure(bg=TRANSPARENT)
            self.transparent_ok = True
        except tk.TclError:
            self.win.configure(bg=FALLBACK_BG)
        self.font = _pick_font(root, font_size)
        try:
            self.font_i = tkfont.Font(root=root, family=self.font.actual("family"), size=font_size, slant="italic")
        except Exception:
            self.font_i = self.font
        self.canvas = tk.Canvas(self.win, bg=TRANSPARENT if self.transparent_ok else FALLBACK_BG, highlightthickness=0, bd=0)
        self.canvas.pack(fill="both", expand=True)
        self.lines: List[Tuple[str, str]] = []      # [(kind, text)]
        self._visible = False
        self._hide_job: Optional[str] = None
        self.anchor = (0, 0)                         # 아바타 머리끝 바로 위 화면 좌표(말풍선 기준)
        self.head_center = (0, 0)                    # 아바타 머리 중심 화면 좌표(생각 풍선 꼬리가 가리킬 곳)
        self._tail_y = None                          # 꼬리 첫 동그라미의 풍선 안 세로 위치(머리 높이에 맞춘다)
        self._rows = (120, 0, [])                    # 마지막으로 잰 (본문 폭, 본문 높이, 줄들)
        self.waiting = False                         # 서버 응답을 기다리는 중이면 맨 아래에 '생각중...' 줄을 보인다(기록에는 남지 않는 임시 줄)
        self._dots = 3                               # 점 개수 애니메이션(1~3)
        self._wait_job: Optional[str] = None
        self.avatar_rect = (0, 0, 0, 0)              # 아바타 창 (x, y, w, h): 옆에 놓기 위해
        self._w = self._h = 0
        self._left = self._top = 0
        self._side = "left"                          # 꼬리 방향(아바타가 풍선의 어느 쪽에 있나): left/right

    # ---------------------------------------------------------------- 내용
    @staticmethod
    def _clip(text: str) -> str:
        t = " ".join(text.split())
        return t if len(t) <= MAX_LINE_CHARS else t[:MAX_LINE_CHARS - 1] + "…"

    def add(self, kind: str, text: str):
        """한 줄 추가(최근 MAX_LINES 줄만 유지)."""
        k = kind_of(kind, text)
        self.lines.append((k, self._clip(text)))
        self.lines = self.lines[-MAX_LINES:]
        self._cancel_hide()
        self._visible = True
        self._render()
        self.win.deiconify()
        self.win.lift()

    def clear(self):
        self.lines = []

    # ---------------------------------------------------------------- 응답 대기('생각중...')
    def wait_start(self):
        """사용자 요청을 서버로 보내고 응답을 기다리기 시작: '생각중...' 을 보인다(점이 0.4초마다 움직인다)."""
        if self.waiting:
            return
        self.waiting = True
        self._dots = 3
        self._cancel_hide()
        self._visible = True
        self._render()
        self.win.deiconify()
        self.win.lift()
        self._schedule_dots()

    def wait_end(self):
        """응답(첫 글자·도구 호출)이 왔다: '생각중...' 을 지운다. 내용이 하나도 없으면 풍선도 닫는다."""
        if not self.waiting:
            return
        self.waiting = False
        if self._wait_job:
            try:
                self.root.after_cancel(self._wait_job)
            except Exception:
                pass
            self._wait_job = None
        if self.lines:
            self._render()
        else:
            self._visible = False
            self.win.withdraw()

    def _schedule_dots(self):
        if not self.waiting:
            return
        self._wait_job = self.root.after(400, self._tick_dots)

    def _tick_dots(self):
        self._wait_job = None
        if not self.waiting:
            return
        self._dots = self._dots % 3 + 1                       # 1→2→3→1 …
        self._render()
        self._schedule_dots()

    def hide(self, after_ms: int = 0):
        if after_ms > 0:
            self._cancel_hide()
            self._hide_job = self.root.after(after_ms, self.hide)
            return
        self._cancel_hide()
        self.waiting = False
        if self._wait_job:
            try:
                self.root.after_cancel(self._wait_job)
            except Exception:
                pass
            self._wait_job = None
        self._visible = False
        self.win.withdraw()
        self.lines = []                               # 다음 질문은 새 생각으로 시작

    def _cancel_hide(self):
        if self._hide_job:
            try:
                self.root.after_cancel(self._hide_job)
            except Exception:
                pass
            self._hide_job = None

    # ---------------------------------------------------------------- 그리기
    WAIT_TEXT = "생각중"

    def _visible_lines(self) -> List[Tuple[str, str]]:
        """화면에 그릴 줄: 기록된 줄 + (응답 대기 중이면) 점이 움직이는 '생각중...' 임시 줄."""
        out = list(self.lines)
        if self.waiting:
            out.append(("wait", self.WAIT_TEXT + "." * self._dots))
        return out

    def _measure(self) -> Tuple[int, int, List[Tuple[str, str, int]]]:
        """각 줄의 높이를 재서 (본문 폭, 본문 높이, [(kind, text, height)]) 를 돌려준다."""
        c = self.canvas
        rows, tw, th = [], 0, 0
        for k, t in self._visible_lines():
            tmp = c.create_text(0, 0, text=f"{ICONS[k]} {t}", font=self.font_i if k == "think" else self.font, width=self.MAX_W, anchor="nw")
            x0, y0, x1, y1 = c.bbox(tmp)
            c.delete(tmp)
            rows.append((k, t, y1 - y0))
            tw, th = max(tw, x1 - x0), th + (y1 - y0) + 4
        return max(tw, 120), th, rows

    def _render(self):
        """줄 내용이 바뀌었을 때: 크기를 다시 재고 그린 뒤 위치를 맞춘다."""
        tw, th, rows = self._measure()
        self._rows = (tw, th, rows)
        self._w, self._h = tw + self.PAD_X * 2 + self.TAIL_W, th + self.PAD_Y * 2 + self.TAIL_H
        self._draw()
        self._place()

    def _draw(self):
        """구름·글·꼬리를 그린다(크기와 방향·꼬리 높이는 이미 정해져 있다)."""
        c = self.canvas
        tw, th, rows = self._rows
        body_w, body_h = tw + self.PAD_X * 2, th + self.PAD_Y * 2
        c.delete("all")
        c.configure(width=self._w, height=self._h)
        bx = self.TAIL_W if self._side == "left" else 0            # 꼬리가 왼쪽이면 구름을 오른쪽으로 민다
        # 구름: 테두리색으로 크게 → 채움색으로 살짝 작게 (안쪽 타원 경계선이 안 보이게)
        ell = cloud_ellipses(body_w, body_h)
        for x0, y0, x1, y1 in ell:
            c.create_oval(bx + x0, y0, bx + x1, y1, fill="#b9aee6", outline="#b9aee6")
        for x0, y0, x1, y1 in ell:
            c.create_oval(bx + x0 + 2.2, y0 + 2.2, bx + x1 - 2.2, y1 - 2.2, fill="#f3f0ff", outline="#f3f0ff")
        # 글
        y = self.PAD_Y
        for k, t, h in rows:
            c.create_text(bx + self.PAD_X, y, text=f"{ICONS[k]} {t}", font=self.font_i if k == "think" else self.font,
                          width=self.MAX_W, anchor="nw", fill=COLORS[k])
            y += h + 4
        # 꼬리: 점점 작아지는 동그라미 3개. 머리 중심 높이를 향해 풍선 옆면에서 아바타 쪽으로 이어진다(만화의 생각 풍선).
        ty = self._tail_y if self._tail_y is not None else body_h - 6
        ty = min(max(ty, 16), body_h - 16)                                   # 풍선 몸통 세로 범위 안으로
        for i, (r, ox) in enumerate(((9, 0.66), (6.5, 0.38), (4, 0.12))):
            cx = (self.TAIL_W * ox) if self._side == "left" else (body_w + self.TAIL_W * (1 - ox))
            cy = ty + i * 3                                                   # 아바타에 가까울수록 살짝 아래로(머리 쪽으로 내려오는 느낌)
            c.create_oval(cx - r, cy - r, cx + r, cy + r, fill="#f3f0ff", outline="#b9aee6", width=2)

    def set_anchor(self, x: int, y: int, avatar_rect: Optional[Tuple[int, int, int, int]] = None, head_center: Optional[Tuple[int, int]] = None):
        """아바타 머리끝 화면 좌표(+ 아바타 창 사각형 + 머리 중심). 아바타가 움직일 때마다 호출."""
        hc = head_center or (x, y)
        changed = (x, y) != self.anchor or (avatar_rect and avatar_rect != self.avatar_rect) or hc != self.head_center
        self.anchor = (x, y)
        self.head_center = hc
        if avatar_rect:
            self.avatar_rect = avatar_rect
        if changed and self._visible:
            self._place()

    def _layout(self) -> Tuple[int, int, int]:
        """풍선 창의 화면 위치(left, top)와 꼬리 높이(풍선 안 y)를 계산한다. 크기(_w,_h)는 이미 정해져 있어야 한다. 그리지는 않는다."""
        sw, sh = self.win.winfo_screenwidth(), self.win.winfo_screenheight()
        ax, ay = self.anchor
        rx, ry, rw, rh = self.avatar_rect if self.avatar_rect != (0, 0, 0, 0) else (ax - 60, ay, 120, 240)
        room_left, room_right = rx, sw - (rx + rw)
        want_left = room_left >= self._w or room_left >= room_right
        left = (rx - self._w - 2) if want_left else (rx + rw + 2)
        body_h = self._h - self.TAIL_H
        hy = self.head_center[1] if self.head_center != (0, 0) else ay
        top = hy - int(body_h * 0.4)                       # 머리 중심이 풍선 몸통의 위쪽 40% 지점에 오게(줄이 늘어도 꼬리는 머리 높이)
        left = min(max(4, left), sw - self._w - 4)
        top = min(max(4, top), sh - self._h - 4)
        return int(left), int(top), int(hy - top)

    def _side_for_anchor(self) -> str:
        """풍선이 아바타 왼쪽에 있으면 꼬리는 오른쪽(아바타 쪽): 'right', 반대면 'left'."""
        sw = self.win.winfo_screenwidth()
        rx, ry, rw, rh = self.avatar_rect if self.avatar_rect != (0, 0, 0, 0) else (self.anchor[0] - 60, self.anchor[1], 120, 240)
        room_left, room_right = rx, sw - (rx + rw)
        return "right" if (room_left >= self._w or room_left >= room_right) else "left"

    def _place(self):
        """아바타 머리 옆(화면 공간이 넓은 쪽)에 놓는다. 방향·꼬리 높이가 바뀌면 한 번 다시 그리고(재귀 없음) 위치를 맞춘다."""
        side = self._side_for_anchor()
        left, top, tail = self._layout()
        if side != self._side or self._tail_y is None or abs(tail - self._tail_y) > 3:
            self._side, self._tail_y = side, tail
            self._draw()                                       # 그리기만(위치 계산을 다시 부르지 않는다)
            left, top, _ = self._layout()
        self._left, self._top = left, top
        self._apply_geometry(left, top)

    def _apply_geometry(self, left: int, top: int):
        """크기와 위치를 적용한다. 이미 떠 있는 창은 크기·위치를 한꺼번에 바꾸면 위치가 무시될 때가 있어(tk), 적용 후 실제 위치를 확인해 다르면 한 번 더 맞춘다."""
        spec = f"{self._w}x{self._h}+{left}+{top}"
        self.win.geometry(spec)
        try:
            self.win.update_idletasks()
            if (self.win.winfo_x(), self.win.winfo_y()) != (left, top):
                self.win.geometry(spec)
                self.win.update_idletasks()
        except tk.TclError:
            pass
