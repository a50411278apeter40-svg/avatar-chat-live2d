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

ICONS = {"think": "💭", "act": "🔧", "observe": "👀", "warn": "⚠", "note": "ℹ"}
COLORS = {                    # (글자색, 아이콘 뒤 강조 없음)
    "think": "#4a3f78", "act": "#1f5f8b", "observe": "#3d6b4f", "warn": "#9a4a1c", "note": "#6b6f80",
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
        self.anchor = (0, 0)                         # 아바타 머리 화면 좌표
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

    def hide(self, after_ms: int = 0):
        if after_ms > 0:
            self._cancel_hide()
            self._hide_job = self.root.after(after_ms, self.hide)
            return
        self._cancel_hide()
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
    def _measure(self) -> Tuple[int, int, List[Tuple[str, str, int]]]:
        """각 줄의 높이를 재서 (본문 폭, 본문 높이, [(kind, text, height)]) 를 돌려준다."""
        c = self.canvas
        rows, tw, th = [], 0, 0
        for k, t in self.lines:
            tmp = c.create_text(0, 0, text=f"{ICONS[k]} {t}", font=self.font_i if k == "think" else self.font, width=self.MAX_W, anchor="nw")
            x0, y0, x1, y1 = c.bbox(tmp)
            c.delete(tmp)
            rows.append((k, t, y1 - y0))
            tw, th = max(tw, x1 - x0), th + (y1 - y0) + 4
        return max(tw, 120), th, rows

    def _render(self):
        c = self.canvas
        tw, th, rows = self._measure()
        body_w, body_h = tw + self.PAD_X * 2, th + self.PAD_Y * 2
        self._w, self._h = body_w + self.TAIL_W, body_h + self.TAIL_H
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
        # 꼬리: 점점 작아지는 동그라미 3개(아바타 쪽 아래로)
        base_y = body_h - 6
        for i, (r, ox, oy) in enumerate(((9, 0.62, 4), (6.5, 0.36, 20), (4, 0.12, 33))):
            cx = (self.TAIL_W * ox) if self._side == "left" else (body_w + self.TAIL_W * (1 - ox))
            cy = base_y + oy
            c.create_oval(cx - r, cy - r, cx + r, cy + r, fill="#f3f0ff", outline="#b9aee6", width=2)
        self._place()

    def set_anchor(self, x: int, y: int, avatar_rect: Optional[Tuple[int, int, int, int]] = None):
        """아바타 머리 화면 좌표(+ 아바타 창 사각형). 아바타가 움직일 때마다 호출."""
        changed = (x, y) != self.anchor or (avatar_rect and avatar_rect != self.avatar_rect)
        self.anchor = (x, y)
        if avatar_rect:
            self.avatar_rect = avatar_rect
        if changed and self._visible:
            self._place()

    def _place(self):
        """아바타 머리 옆(화면 공간이 넓은 쪽)에 놓는다. 말풍선은 머리 위라서 겹치지 않는다."""
        sw, sh = self.win.winfo_screenwidth(), self.win.winfo_screenheight()
        ax, ay = self.anchor
        rx, ry, rw, rh = self.avatar_rect if self.avatar_rect != (0, 0, 0, 0) else (ax - 60, ay, 120, 240)
        room_left, room_right = rx, sw - (rx + rw)
        want_left = room_left >= self._w or room_left >= room_right
        side_new = "right" if want_left else "left"              # 풍선이 아바타 왼쪽에 있으면 꼬리는 오른쪽(아바타 쪽)
        if side_new != self._side:
            self._side = side_new
            self._render()                                         # 꼬리 방향이 바뀌면 다시 그린다(_render 가 _place 를 다시 부른다)
            return
        left = (rx - self._w - 2) if want_left else (rx + rw + 2)
        top = ay - 10
        left = min(max(4, left), sw - self._w - 4)
        top = min(max(4, top), sh - self._h - 4)
        self._left, self._top = left, top
        self.win.geometry(f"{self._w}x{self._h}+{int(left)}+{int(top)}")
