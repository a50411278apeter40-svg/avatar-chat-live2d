"""아바타 머리 위 말풍선 (tkinter, 별도 프레임리스 창).

- 아바타 창이 움직이면(드래그/호흡이 아니라 창 이동) 머리 위를 따라다닌다.
- 화면 가장자리를 벗어나지 않도록 위치를 보정한다.
- 말하는 문장을 글자 단위로 나타낸다(타자 효과). 글자 속도는 실제 음성 길이에 맞춘다.
- 모서리 투명: Windows 는 -transparentcolor, 그 외(Linux/Wine 일부)는 불투명 둥근 배경으로 폴백.
"""
from __future__ import annotations

import sys
import tkinter as tk
import tkinter.font as tkfont
from typing import Optional

TRANSPARENT = "#ff00fe"          # 창 모서리를 투명 처리할 키 색
FONT_CANDIDATES = ["Malgun Gothic", "맑은 고딕", "Apple SD Gothic Neo", "Noto Sans CJK KR", "NanumGothic",
                   "Noto Sans KR", "Segoe UI", "TkDefaultFont"]


def _pick_font(root: tk.Misc, size: int) -> tkfont.Font:
    fams = set(tkfont.families(root))
    for f in FONT_CANDIDATES:
        if f in fams or f == "TkDefaultFont":
            return tkfont.Font(root=root, family=f, size=size)
    return tkfont.Font(root=root, size=size)


class Bubble:
    MAX_W = 340
    PAD_X, PAD_Y = 16, 12
    TAIL = 12

    def __init__(self, root: tk.Tk, font_size: int = 13):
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
            self.win.configure(bg="#ffffff")
        self.font = _pick_font(root, font_size)
        self.canvas = tk.Canvas(self.win, bg=TRANSPARENT if self.transparent_ok else "#ffffff",
                                highlightthickness=0, bd=0)
        self.canvas.pack(fill="both", expand=True)
        self.text = ""
        self.shown = 0
        self._reveal_job: Optional[str] = None
        self._visible = False
        self._hide_job: Optional[str] = None
        self.anchor = (0, 0)           # 머리 위 화면 좌표
        self._w = self._h = 0
        self.user_style = False

    # ---------------------------------------------------------------- 그리기
    def _layout(self, text: str):
        # 줄바꿈 폭을 재서 말풍선 크기를 정한다 (전체 문장 기준: 타자 중에도 크기가 흔들리지 않게)
        tmp = self.canvas.create_text(0, 0, text=text, font=self.font, width=self.MAX_W, anchor="nw")
        x0, y0, x1, y1 = self.canvas.bbox(tmp)
        self.canvas.delete(tmp)
        tw, th = x1 - x0, y1 - y0
        self._w = max(80, tw + self.PAD_X * 2)
        self._h = th + self.PAD_Y * 2 + self.TAIL
        return tw, th

    def _rounded(self, x0, y0, x1, y1, r, **kw):
        pts = [x0 + r, y0, x1 - r, y0, x1, y0, x1, y0 + r, x1, y1 - r, x1, y1, x1 - r, y1,
               x0 + r, y1, x0, y1, x0, y1 - r, x0, y0 + r, x0, y0]
        return self.canvas.create_polygon(pts, smooth=True, **kw)

    def _draw(self, visible_text: str, tail_x: int):
        c = self.canvas
        c.delete("all")
        c.configure(width=self._w, height=self._h)
        body_h = self._h - self.TAIL
        fill, line, fg = ("#7aa7ff", "#5b8cf0", "#ffffff") if self.user_style else ("#ffffff", "#c9d3ee", "#23252e")
        # 그림자
        self._rounded(3, 4, self._w - 1, body_h + 3, 18, fill="#9aa6c4" if not self.transparent_ok else "#b9c3dc", outline="")
        self._rounded(1, 1, self._w - 3, body_h, 18, fill=fill, outline=line, width=1)
        # 꼬리 (아바타 쪽을 가리킴)
        tx = min(max(tail_x, 26), self._w - 26)
        c.create_polygon(tx - 9, body_h - 1, tx + 9, body_h - 1, tx, body_h + self.TAIL, fill=fill, outline=line)
        c.create_line(tx - 8, body_h - 1, tx + 8, body_h - 1, fill=fill, width=2)
        c.create_text(self.PAD_X, self.PAD_Y, text=visible_text, font=self.font, width=self.MAX_W,
                      anchor="nw", fill=fg)

    # ---------------------------------------------------------------- 공개 API
    def show(self, text: str, duration_s: float, user: bool = False):
        """text 를 duration_s 동안 글자 단위로 나타낸다(음성 길이에 맞춤)."""
        self._cancel_jobs()
        self.user_style = user
        self.text, self.shown = text, 0
        self._layout(text)
        self._visible = True
        self._place()
        self.win.deiconify()
        self.win.lift()
        n = max(1, len(text))
        # 음성이 끝나기 조금 전에 글자가 다 나오도록(말보다 글자가 늦지 않게)
        total_ms = max(250.0, duration_s * 1000 * 0.85) if not user else 120.0
        self._step_ms = max(12.0, total_ms / n)
        self._reveal()

    def _reveal(self):
        if not self._visible:
            return
        self.shown = min(len(self.text), self.shown + 1)
        self._draw(self.text[:self.shown], self._tail_x())
        if self.shown < len(self.text):
            self._reveal_job = self.root.after(int(self._step_ms), self._reveal)

    def hide(self, after_ms: int = 0):
        if after_ms > 0:
            if self._hide_job:
                self.root.after_cancel(self._hide_job)
            self._hide_job = self.root.after(after_ms, self.hide)
            return
        self._cancel_jobs()
        self._visible = False
        self.win.withdraw()

    def _cancel_jobs(self):
        for j in (self._reveal_job, self._hide_job):
            if j:
                try:
                    self.root.after_cancel(j)
                except Exception:
                    pass
        self._reveal_job = self._hide_job = None

    def set_anchor(self, x: int, y: int):
        """머리 위 화면 좌표. 아바타가 움직일 때마다 호출."""
        if (x, y) != self.anchor:
            self.anchor = (x, y)
            if self._visible:
                self._place()

    def _tail_x(self) -> int:
        ax = self.anchor[0]
        return ax - self._left if hasattr(self, "_left") else self._w // 2

    def _place(self):
        sw, sh = self.win.winfo_screenwidth(), self.win.winfo_screenheight()
        ax, ay = self.anchor
        left = ax - self._w // 2
        left = min(max(6, left), sw - self._w - 6)           # 화면 가장자리 보정
        top = ay - self._h - 4
        if top < 6:                                           # 위가 막히면 아래쪽으로
            top = min(sh - self._h - 6, ay + 20)
        self._left = left
        self.win.geometry(f"{self._w}x{self._h}+{int(left)}+{int(top)}")
        if self._visible and self.text:
            self._draw(self.text[:self.shown], self._tail_x())
