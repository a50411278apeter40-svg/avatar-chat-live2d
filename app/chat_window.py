"""대화 관리 창: 왼쪽에 대화 목록(검색·새 대화·이름 변경·삭제), 오른쪽에 대화 내용과 업로드 파일 미리보기.

ChatGPT 처럼 대화를 나눠 보관하고, 원하는 대화를 눌러 이어서 할 수 있다. 응답 중에는 대화 전환·삭제가 막힌다.
이 모듈은 UI 만 담당한다. 데이터는 AvatarAgent(대화 목록/전환/삭제/내용 조회)를 통해서만 다룬다.
"""
from __future__ import annotations

import os
import subprocess
import sys
import tkinter as tk
from pathlib import Path
from tkinter import messagebox, simpledialog
from typing import Callable, Dict, List, Optional

BG, PANEL, FIELD, ACCENT, FG, MUTED = "#1c1f2b", "#242838", "#2b3042", "#7aa7ff", "#ffffff", "#9aa3b8"


def open_with_system(path: str):
    """파일을 운영체제 기본 프로그램으로 연다(영상·오디오·문서 미리보기용)."""
    try:
        if sys.platform.startswith("win"):
            os.startfile(path)                      # type: ignore[attr-defined]
        elif sys.platform == "darwin":
            subprocess.Popen(["open", path])
        else:
            subprocess.Popen(["xdg-open", path])
    except Exception:
        pass


class AttachmentChip(tk.Frame):
    """입력줄 위/대화 내용 안에 놓이는 파일 미리보기 카드(썸네일 + 이름/크기 + 선택적 제거 버튼)."""

    def __init__(self, master, agent, att: Dict, on_remove: Optional[Callable[[Dict], None]] = None, size: int = 72):
        super().__init__(master, bg=FIELD, padx=4, pady=4, cursor="hand2")
        self.att, self.agent = att, agent
        self._img = None
        try:
            from PIL import Image, ImageTk
            tp = agent.thumbnail(att)
            if tp:
                im = Image.open(tp)
                im.thumbnail((size, size))
                self._img = ImageTk.PhotoImage(im)
        except Exception:
            self._img = None
        if self._img:
            tk.Label(self, image=self._img, bg=FIELD).pack(side="left")
        from file_reader import human_size
        kind = {"image": "이미지", "video": "영상", "audio": "오디오"}.get(att.get("kind"), "파일")
        txt = tk.Frame(self, bg=FIELD)
        txt.pack(side="left", padx=(6, 2))
        nm = att["name"] if len(att["name"]) <= 22 else att["name"][:19] + "…"
        tk.Label(txt, text=nm, bg=FIELD, fg=FG, anchor="w", font=("TkDefaultFont", 9, "bold")).pack(anchor="w")
        tk.Label(txt, text=f"{kind} · {human_size(att.get('size', 0))}", bg=FIELD, fg=MUTED, font=("TkDefaultFont", 8)).pack(anchor="w")
        if on_remove:
            tk.Button(self, text="✕", relief="flat", bg=FIELD, fg=MUTED, bd=0, command=lambda: on_remove(att)).pack(side="right")
        for w in [self] + list(self.winfo_children()):
            if not isinstance(w, tk.Button):
                w.bind("<Button-1>", lambda e: self.preview())

    def preview(self):
        PreviewWindow(self.winfo_toplevel(), self.att)


class PreviewWindow(tk.Toplevel):
    """업로드 파일 미리보기: 이미지=원본 크기에 맞춰 보기, 영상/오디오=기본 플레이어로 열기 + 썸네일, 문서=내용 앞부분(텍스트)."""

    def __init__(self, master, att: Dict):
        super().__init__(master)
        self.title(att["name"])
        self.configure(bg=BG)
        self.attributes("-topmost", True)
        self._img = None
        kind = att.get("kind")
        path = att["path"]
        try:
            if kind == "image":
                from PIL import Image, ImageOps, ImageTk
                im = ImageOps.exif_transpose(Image.open(path)).convert("RGB")
                sw, sh = self.winfo_screenwidth(), self.winfo_screenheight()
                im.thumbnail((int(sw * 0.7), int(sh * 0.7)))
                self._img = ImageTk.PhotoImage(im)
                tk.Label(self, image=self._img, bg=BG).pack(padx=8, pady=8)
            elif kind in ("video", "audio"):
                from PIL import Image, ImageTk
                from attachments import make_thumbnail
                tp = make_thumbnail(att, Path(path).parent.parent / "thumbs")
                if tp:
                    im = Image.open(tp)
                    im.thumbnail((480, 360))
                    self._img = ImageTk.PhotoImage(im)
                    tk.Label(self, image=self._img, bg=BG).pack(padx=8, pady=8)
                tk.Button(self, text="▶ 기본 플레이어로 재생", bg=ACCENT, relief="flat", command=lambda: open_with_system(path)).pack(pady=(0, 10))
            else:
                from file_reader import read_file_any
                text, _ = read_file_any(path, 0, 6000)
                box = tk.Text(self, width=80, height=24, bg=PANEL, fg=FG, wrap="word", relief="flat", padx=8, pady=8)
                box.insert("1.0", text)
                box.configure(state="disabled")
                box.pack(padx=8, pady=8, fill="both", expand=True)
                tk.Button(self, text="기본 프로그램으로 열기", bg=FIELD, fg=FG, relief="flat", command=lambda: open_with_system(path)).pack(pady=(0, 10))
        except Exception as e:
            tk.Label(self, text=f"미리볼 수 없어요: {type(e).__name__}", bg=BG, fg=MUTED).pack(padx=20, pady=20)
        self.bind("<Escape>", lambda e: self.destroy())


class ChatWindow(tk.Toplevel):
    def __init__(self, master, agent, on_switched: Optional[Callable[[], None]] = None):
        super().__init__(master)
        self.agent, self.on_switched = agent, on_switched
        self.title("대화")
        self.configure(bg=BG)
        self.geometry("860x560")
        self.minsize(640, 400)
        self._chips: List[AttachmentChip] = []
        self._selected: str = agent.current_id()
        self._ids: List[str] = []

        left = tk.Frame(self, bg=PANEL, width=250)
        left.pack(side="left", fill="y")
        left.pack_propagate(False)
        tk.Button(left, text="＋ 새 대화", bg=ACCENT, fg="#101420", relief="flat", font=("TkDefaultFont", 10, "bold"),
                  command=self.new_chat).pack(fill="x", padx=10, pady=(10, 6), ipady=4)
        self.q = tk.StringVar()
        ent = tk.Entry(left, textvariable=self.q, bg=FIELD, fg=FG, insertbackground=FG, relief="flat")
        ent.pack(fill="x", padx=10, pady=(0, 6), ipady=4)
        ent.bind("<KeyRelease>", lambda e: self.refresh())
        tk.Label(left, text="검색 (제목·내용)", bg=PANEL, fg=MUTED, font=("TkDefaultFont", 8)).pack(anchor="w", padx=12)
        self.lb = tk.Listbox(left, bg=PANEL, fg=FG, selectbackground="#39406a", selectforeground=FG, relief="flat",
                             highlightthickness=0, activestyle="none", font=("TkDefaultFont", 10))
        self.lb.pack(fill="both", expand=True, padx=6, pady=6)
        self.lb.bind("<<ListboxSelect>>", self._on_select)
        self.lb.bind("<Double-Button-1>", lambda e: self.open_selected())
        self.lb.bind("<Delete>", lambda e: self.delete_selected())
        row = tk.Frame(left, bg=PANEL)
        row.pack(fill="x", padx=10, pady=(0, 10))
        tk.Button(row, text="이름 변경", bg=FIELD, fg=FG, relief="flat", command=self.rename_selected).pack(side="left", expand=True, fill="x", padx=(0, 4))
        tk.Button(row, text="삭제", bg="#5b2a33", fg=FG, relief="flat", command=self.delete_selected).pack(side="left", expand=True, fill="x")

        right = tk.Frame(self, bg=BG)
        right.pack(side="left", fill="both", expand=True)
        self.title_lbl = tk.Label(right, text="", bg=BG, fg=FG, anchor="w", font=("TkDefaultFont", 12, "bold"))
        self.title_lbl.pack(fill="x", padx=14, pady=(12, 2))
        self.sub_lbl = tk.Label(right, text="", bg=BG, fg=MUTED, anchor="w", font=("TkDefaultFont", 9))
        self.sub_lbl.pack(fill="x", padx=14)
        wrap = tk.Frame(right, bg=BG)
        wrap.pack(fill="both", expand=True, padx=10, pady=8)
        self.canvas = tk.Canvas(wrap, bg=BG, highlightthickness=0)
        sb = tk.Scrollbar(wrap, orient="vertical", command=self.canvas.yview)
        self.canvas.configure(yscrollcommand=sb.set)
        sb.pack(side="right", fill="y")
        self.canvas.pack(side="left", fill="both", expand=True)
        self.body = tk.Frame(self.canvas, bg=BG)
        self._win = self.canvas.create_window((0, 0), window=self.body, anchor="nw")
        self.body.bind("<Configure>", lambda e: self.canvas.configure(scrollregion=self.canvas.bbox("all")))
        self.canvas.bind("<Configure>", lambda e: self.canvas.itemconfigure(self._win, width=e.width))
        self.canvas.bind_all("<MouseWheel>", self._wheel)
        self.open_btn = tk.Button(right, text="이 대화 이어서 하기", bg=ACCENT, fg="#101420", relief="flat",
                                  font=("TkDefaultFont", 10, "bold"), command=self.open_selected)
        self.open_btn.pack(fill="x", padx=14, pady=(0, 12), ipady=5)
        self.refresh()
        self.show(self._selected)
        self.bind("<Escape>", lambda e: self.destroy())

    # ---- 목록
    def _wheel(self, e):
        try:
            self.canvas.yview_scroll(int(-e.delta / 120), "units")
        except Exception:
            pass

    def refresh(self):
        items = self.agent.conversations(self.q.get().strip())
        self._ids = [x["id"] for x in items]
        self.lb.delete(0, "end")
        for x in items:
            mark = "● " if x["id"] == self.agent.current_id() else "   "
            self.lb.insert("end", f"{mark}{x['title']}")
        if self._selected in self._ids:
            i = self._ids.index(self._selected)
            self.lb.selection_set(i)
            self.lb.see(i)

    def _on_select(self, _e=None):
        sel = self.lb.curselection()
        if sel:
            self._selected = self._ids[sel[0]]
            self.show(self._selected)

    # ---- 내용
    def show(self, cid: str):
        for w in self.body.winfo_children():
            w.destroy()
        self._chips.clear()
        it = next((x for x in self.agent.conversations() if x["id"] == cid), None)
        if not it:
            return
        self.title_lbl.config(text=it["title"])
        self.sub_lbl.config(text=f"최근 {it.get('updated', '')} · 메시지 {it.get('count', 0)}개" + ("  ·  지금 대화 중" if cid == self.agent.current_id() else ""))
        msgs = self.agent.chat_messages_for_view(cid)
        if not msgs:
            tk.Label(self.body, text="아직 대화가 없어요.", bg=BG, fg=MUTED).pack(pady=30)
        for m in msgs:
            self._bubble(m)
        self.canvas.update_idletasks()
        self.canvas.yview_moveto(1.0)
        busy = self.agent.busy
        self.open_btn.config(state="disabled" if (cid == self.agent.current_id()) else "normal",
                             text="지금 이 대화예요" if cid == self.agent.current_id() else "이 대화 이어서 하기")
        if busy and cid != self.agent.current_id():
            self.open_btn.config(state="disabled", text="응답 중에는 바꿀 수 없어요")

    def _bubble(self, m: Dict):
        user = m["role"] == "user"
        row = tk.Frame(self.body, bg=BG)
        row.pack(fill="x", pady=4)
        box = tk.Frame(row, bg="#2d4a78" if user else FIELD, padx=10, pady=8)
        box.pack(side="right" if user else "left", padx=(60, 4) if user else (4, 60))
        tk.Label(box, text="나" if user else "AI", bg=box["bg"], fg="#bcd3ff" if user else MUTED, font=("TkDefaultFont", 8, "bold")).pack(anchor="w")
        for a in m.get("atts") or []:
            if Path(a.get("path", "")).is_file():
                chip = AttachmentChip(box, self.agent, a)
                chip.pack(anchor="w", pady=(2, 4))
                self._chips.append(chip)
            else:
                tk.Label(box, text=f"📎 {a.get('name', '?')} (원본 파일이 없어요)", bg=box["bg"], fg=MUTED, font=("TkDefaultFont", 9)).pack(anchor="w")
        tk.Label(box, text=m["text"], bg=box["bg"], fg=FG, justify="left", wraplength=430, anchor="w").pack(anchor="w")

    # ---- 동작
    def new_chat(self):
        if not self.agent.new_chat():
            messagebox.showinfo("대화", "응답 중에는 새 대화를 만들 수 없어요.", parent=self)
            return
        self._selected = self.agent.current_id()
        self.refresh()
        self.show(self._selected)
        if self.on_switched:
            self.on_switched()

    def open_selected(self):
        cid = self._selected
        if cid == self.agent.current_id():
            return
        if not self.agent.switch_chat(cid):
            messagebox.showinfo("대화", "응답 중에는 대화를 바꿀 수 없어요.", parent=self)
            return
        self.refresh()
        self.show(cid)
        if self.on_switched:
            self.on_switched()

    def rename_selected(self):
        cid = self._selected
        it = next((x for x in self.agent.conversations() if x["id"] == cid), None)
        if not it:
            return
        t = simpledialog.askstring("이름 변경", "새 이름:", initialvalue=it["title"], parent=self)
        if t:
            self.agent.rename_chat(cid, t)
            self.refresh()
            self.show(cid)

    def delete_selected(self):
        cid = self._selected
        it = next((x for x in self.agent.conversations() if x["id"] == cid), None)
        if not it:
            return
        if cid == self.agent.current_id() and self.agent.busy:
            messagebox.showinfo("대화", "응답 중인 대화는 지울 수 없어요.", parent=self)
            return
        n_files = len(list(self.agent.store.files_dir(cid).glob("*"))) if self.agent.store.files_dir(cid).exists() else 0
        extra = f"\n업로드한 파일 {n_files}개도 함께 지워져요." if n_files else ""
        if not messagebox.askyesno("대화 삭제", f"'{it['title']}' 대화를 지울까요?{extra}\n지운 대화는 되돌릴 수 없어요.", icon="warning", parent=self):
            return
        was_current = cid == self.agent.current_id()
        if not self.agent.delete_chat(cid):
            messagebox.showinfo("대화", "지우지 못했어요.", parent=self)
            return
        self._selected = self.agent.current_id()
        self.refresh()
        self.show(self._selected)
        if was_current and self.on_switched:
            self.on_switched()
