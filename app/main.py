"""Avatar Chat - 파이썬 데스크톱 앱 (Live2D + LangChain + Gemini 3.5 + 무료 STT/TTS).

실행:  python main.py        (exe 로 빌드해도 동일)
키:    GEMINI_API_KEY 환경변수, 또는 exe/스크립트 옆의 .env / config.json, 또는 첫 실행 시 입력창.
"""
from __future__ import annotations

import io as _io, sys as _sys


def _safe_stdio():
    """창 없는(console=False) exe 는 stdout 이 None 이고, 콘솔은 cp949/cp1252 라 한글 print 가 예외를 낸다.
    어떤 경우에도 print 때문에 앱이 죽지 않게 UTF-8 + errors=replace 로 감싼다."""
    for name in ("stdout", "stderr"):
        st = getattr(_sys, name, None)
        try:
            if st is None:
                setattr(_sys, name, open(__import__("os").devnull, "w", encoding="utf-8"))
            elif hasattr(st, "reconfigure"):
                st.reconfigure(encoding="utf-8", errors="replace")
            else:
                setattr(_sys, name, _io.TextIOWrapper(st.buffer, encoding="utf-8", errors="replace", line_buffering=True))
        except Exception:
            pass


_safe_stdio()

import json
import os
import platform
import queue
import sys
import threading
import time
import tkinter as tk
from tkinter import messagebox, simpledialog
from pathlib import Path


# ------------------------------------------------------------------ 경로 (onefile 대응)
def resource_dir() -> Path:
    """번들된 읽기 전용 리소스(모델, STT 모델) 위치."""
    if getattr(sys, "frozen", False):
        return Path(getattr(sys, "_MEIPASS", Path(sys.executable).parent))
    return Path(__file__).resolve().parent.parent


def user_dir() -> Path:
    """설정/키 저장 위치(쓰기 가능). exe 옆."""
    if getattr(sys, "frozen", False):
        return Path(sys.executable).parent
    return Path(__file__).resolve().parent.parent


sys.path.insert(0, str(Path(__file__).resolve().parent))
RES, USR = resource_dir(), user_dir()


def is_wine() -> bool:
    if sys.platform != "win32":
        return False
    try:
        import ctypes
        return hasattr(ctypes.windll.ntdll, "wine_get_version")
    except Exception:
        return bool(os.environ.get("WINEPREFIX") or os.environ.get("WINELOADER"))


# ------------------------------------------------------------------ 설정
DEFAULT_CFG = {
    "gemini_api_key": "", "model": "gemini-3.5-flash", "voice": "ko-KR-SunHiNeural",
    "stt_model": "auto",            # auto | small | base
    "mic_on_start": False, "overlay_mode": "auto", "width": 300, "height": 420,
    "latency_ms": 60, "tts_rate": "+0%", "persona": "",
}


def load_cfg() -> dict:
    cfg = dict(DEFAULT_CFG)
    for base in (RES, USR):
        p = base / "config.json"
        if p.exists():
            try:
                cfg.update(json.loads(p.read_text(encoding="utf-8")))
            except Exception:
                pass
    env = USR / ".env"
    if env.exists():
        for line in env.read_text(encoding="utf-8").splitlines():
            if "=" in line and not line.strip().startswith("#"):
                k, v = line.split("=", 1)
                os.environ.setdefault(k.strip(), v.strip().strip('"').strip("'"))
    key = os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY")
    if key:
        cfg["gemini_api_key"] = key
    return cfg


def save_key(key: str):
    (USR / ".env").write_text(f"GEMINI_API_KEY={key}\n", encoding="utf-8")


# ------------------------------------------------------------------ 앱
class App:
    def __init__(self):
        self.cfg = load_cfg()
        self.root = tk.Tk()
        self.root.withdraw()
        self.events: "queue.Queue[tuple]" = queue.Queue()      # 작업 스레드 -> UI 스레드
        self.busy = False
        self.mic_on = False
        self.stt = None
        self._closing = False

        key = self.cfg["gemini_api_key"]
        if not key:
            key = simpledialog.askstring("Gemini API 키", "Gemini API 키를 입력하세요 (aistudio.google.com 에서 무료 발급):",
                                         parent=self.root)
            if not key:
                messagebox.showerror("Avatar Chat", "API 키가 없어 종료합니다.")
                sys.exit(1)
            save_key(key.strip())
            self.cfg["gemini_api_key"] = key.strip()

        from overlay import Overlay, find_model_json
        mj = find_model_json(RES / "models") or find_model_json(USR / "models")
        if not mj:
            messagebox.showerror("Avatar Chat", "models 폴더에서 *.model3.json 을 찾지 못했습니다.")
            sys.exit(1)
        self.model_json = mj
        self.overlay = Overlay(mj, size=(self.cfg["width"], self.cfg["height"]), mode=self.cfg["overlay_mode"])

        from avatar_tools import scan_model
        from motion_engine import MotionEngine
        self.catalog = scan_model(Path(mj).parent)
        emap = {}
        mp = Path(mj).parent / "expression_map.json"
        if mp.exists():
            try:
                emap = json.loads(mp.read_text(encoding="utf-8"))
            except Exception:
                pass
        self.engine = MotionEngine(self.overlay.model, emap)

        from bubble import Bubble
        self.bubble = Bubble(self.root)

        from tts import TTS
        from player import Player
        self.tts = TTS(voice=self.cfg["voice"], rate=self.cfg["tts_rate"])
        self.player = Player(latency_ms=int(self.cfg["latency_ms"]))
        self.player.set_callbacks(on_start=lambda c: self.events.put(("clip_start", c)),
                                  on_end=lambda c: self.events.put(("clip_end", c)))

        from agent import AvatarAgent
        self.agent = AvatarAgent(self.cfg["gemini_api_key"], self.catalog, model=self.cfg["model"])
        # 스크린샷에 아바타/말풍선/입력창이 찍히지 않도록: 작업 스레드 -> UI 스레드로 숨김/복원 요청
        self._ui_calls: "queue.Queue" = queue.Queue()
        from extra_tools import SCREEN
        SCREEN.hide_hook = lambda: self._on_ui(self._hide_ui)
        SCREEN.show_hook = lambda: self._on_ui(self._show_ui)
        if self.agent.extra_errors:
            print("[추가 도구 로드 실패]", self.agent.extra_errors)
        # 도구/태그로 들어온 동작은 '문장 재생 시작 시점'에 실행되도록 클립에 붙여 둔다
        self._clip_actions: dict[int, list] = {}
        self._pending_turn_done = False

        self.overlay.set_handlers(on_pet=self._on_pet, on_close=self.shutdown)
        self._build_input_window()
        self.work: "queue.Queue[str]" = queue.Queue()
        threading.Thread(target=self._worker, daemon=True).start()
        threading.Thread(target=self._load_stt, daemon=True).start()

        self.last = time.time()
        n = getattr(self.agent, "restored", 0)
        hello = "다시 만나서 반가워요! 지난 대화를 기억하고 있어요." if (n or self.agent.chat.summary) else "안녕하세요! 말을 걸어 주세요."
        self.bubble.show(hello, 1.5)
        self.bubble.hide(after_ms=3500)

    # ---------------------------------------------------------------- 스크린샷용 숨김/복원 (UI 스레드에서 실행)
    def _on_ui(self, fn, timeout: float = 3.0):
        done = threading.Event()
        self._ui_calls.put((fn, done))
        done.wait(timeout)

    def _hide_ui(self):
        import glfw
        try:
            glfw.hide_window(self.overlay.window)
        except Exception:
            pass
        for w in (self.input_win, self.bubble.win):
            try:
                w.withdraw()
            except Exception:
                pass
        self.root.update_idletasks()

    def _show_ui(self):
        import glfw
        try:
            glfw.show_window(self.overlay.window)
        except Exception:
            pass
        try:
            self.input_win.deiconify()
        except Exception:
            pass

    # ---------------------------------------------------------------- 입력창 / 마이크 버튼
    def _build_input_window(self):
        w = tk.Toplevel(self.root)
        w.overrideredirect(True)
        w.attributes("-topmost", True)
        w.configure(bg="#1c1f2b")
        self.input_win = w
        f = tk.Frame(w, bg="#1c1f2b", padx=6, pady=6)
        f.pack()
        self.mic_btn = tk.Button(f, text="🎤", width=3, relief="flat", bg="#2b3042", fg="white",
                                 activebackground="#ff5d6c", command=self.toggle_mic)
        self.mic_btn.pack(side="left", padx=(0, 6))
        self.entry = tk.Entry(f, width=26, bg="#2b3042", fg="white", insertbackground="white", relief="flat")
        self.entry.pack(side="left", ipady=5)
        self.entry.bind("<Return>", lambda e: self._submit())
        tk.Button(f, text="↵", width=3, relief="flat", bg="#7aa7ff", command=self._submit).pack(side="left", padx=(6, 0))
        tk.Button(f, text="✕", width=2, relief="flat", bg="#2b3042", fg="white", command=self.shutdown).pack(side="left", padx=(6, 0))
        self.heard = tk.Label(w, text="", bg="#1c1f2b", fg="#9fc2ff", font=("TkDefaultFont", 9))
        self.heard.pack(fill="x")

    def _place_input(self):
        x, y, w, h = self.overlay.window_rect()
        self.input_win.update_idletasks()
        iw, ih = self.input_win.winfo_reqwidth(), self.input_win.winfo_reqheight()
        sx, sy = self.root.winfo_screenwidth(), self.root.winfo_screenheight()
        px = min(max(0, x + w // 2 - iw // 2), sx - iw)
        py = y + h + 4
        if py + ih > sy:
            py = max(0, y - ih - 4)
        self.input_win.geometry(f"+{px}+{py}")

    def _submit(self):
        t = self.entry.get().strip()
        if not t:
            return
        self.entry.delete(0, "end")
        if t in ("/초기화", "/reset", "/기억초기화"):
            self.agent.reset()                      # 모델이 기억하는 대화만 비움 (history/log.jsonl 은 보관)
            self.bubble.show("대화 기억을 초기화했어요. (기록 파일은 보관돼요)", 1.5)
            self.bubble.hide(after_ms=3000)
            return
        self.ask(t)

    # ---------------------------------------------------------------- STT
    def _load_stt(self):
        try:
            from stt import STT, model_present
            want = self.cfg["stt_model"]
            if want == "auto":
                want = "base" if is_wine() or (os.cpu_count() or 2) <= 2 else "small"
            d = RES / "stt_models" / f"whisper-{want}"
            if not model_present(d):
                alt = RES / "stt_models" / ("whisper-base" if want == "small" else "whisper-small")
                d = alt if model_present(alt) else d
            if not model_present(d):
                self.events.put(("heard", "음성 인식 모델 없음 (글로만 대화)"))
                return
            self.stt = STT(d, on_partial=lambda t: self.events.put(("heard", t)),
                           on_final=lambda t, l: self.events.put(("heard_final", t)))
            self.events.put(("heard", ""))
            if self.cfg["mic_on_start"]:
                self.events.put(("mic", True))
        except Exception as e:
            self.events.put(("heard", f"음성 인식 사용 불가: {type(e).__name__}"))

    def toggle_mic(self):
        self.set_mic(not self.mic_on)

    def set_mic(self, on: bool):
        if on and not self.stt:
            self.heard.config(text="음성 인식 모델 로딩 중…")
            return
        try:
            if on:
                self.stt.start()
                if self.busy or self.player.busy:
                    self.stt.pause()
            elif self.stt:
                self.stt.stop()
        except Exception as e:
            self.heard.config(text=f"마이크 오류: {type(e).__name__}")
            return
        self.mic_on = on
        self.mic_btn.config(bg="#ff5d6c" if on else "#2b3042")
        if not on:
            self.heard.config(text="")

    # ---------------------------------------------------------------- 대화
    def ask(self, text: str):
        self.player.stop()
        self.agent.cancel()
        self.bubble.show(text, 0.0, user=True)
        self.bubble.hide(after_ms=1400)
        self.engine.set_expression("thinking", 0.5)
        self.work.put(text)

    def _worker(self):
        """LLM 스트리밍 + TTS 합성(문장 단위 파이프라인). UI 는 건드리지 않고 events 로만 알린다."""
        while True:
            text = self.work.get()
            # 쌓인 입력이 있으면 마지막 것만 처리
            while not self.work.empty():
                text = self.work.get_nowait()
            self.busy = True
            if self.stt and self.mic_on:
                self.stt.pause()
            seg_q: "queue.Queue" = queue.Queue()

            def synth_loop():
                while True:
                    seg = seg_q.get()
                    if seg is None:
                        return
                    clip = self.tts.synth(seg.text) if seg.text else None
                    self.events.put(("segment", seg, clip))

            th = threading.Thread(target=synth_loop, daemon=True)
            th.start()
            try:
                self.agent.stream_reply(text, on_segment=lambda s: seg_q.put(s))
            except Exception as e:
                self.events.put(("error", f"{type(e).__name__}: {str(e)[:120]}"))
            seg_q.put(None)
            th.join()
            self.events.put(("turn_done",))
            self.busy = False

    # ---------------------------------------------------------------- 이벤트 처리 (UI 스레드)
    def _on_pet(self, nx: float, ny: float):
        if ny < 0.4:
            self.engine.set_expression("shy", 0.8)
            self.engine.play_gesture("tilt_head", 0.6)
            self.root.after(2600, lambda: self.engine.set_expression("neutral"))

    def _handle(self, ev):
        kind = ev[0]
        if kind == "segment":
            _, seg, clip = ev
            if clip is None:                       # 음성 합성 실패: 말풍선+동작만
                for a in seg.actions:
                    self._apply(a)
                if seg.text:
                    self.bubble.show(seg.text, max(1.5, len(seg.text) * 0.12))
                    self.bubble.hide(after_ms=int(max(2500, len(seg.text) * 160)))
                return
            self._clip_actions[id(clip)] = seg.actions
            self.player.enqueue(clip)
        elif kind == "clip_start":
            clip = ev[1]
            for a in self._clip_actions.pop(id(clip), []):
                self._apply(a)                     # 소리가 나기 시작하는 순간에 동작 실행
            self.bubble.show(clip.text, clip.duration)
            self.engine.set_speaking(True)
        elif kind == "clip_end":
            if not self.player.busy:
                self.engine.set_speaking(False)
        elif kind == "turn_done":
            self._pending_turn_done = True
        elif kind == "heard":
            self.heard.config(text=("🎤 " + ev[1]) if ev[1] else "")
        elif kind == "heard_final":
            self.heard.config(text="")
            if not (self.busy or self.player.busy):
                self.ask(ev[1])
        elif kind == "mic":
            self.set_mic(ev[1])
        elif kind == "error":
            self.bubble.show("오류: " + ev[1], 2.0)
            self.bubble.hide(after_ms=6000)

    def _apply(self, a: dict):
        t = a.get("type")
        if t == "expression":
            self.engine.set_expression(a["name"], a.get("intensity", 0.7))
        elif t == "gesture":
            self.engine.play_gesture(a["name"], a.get("intensity", 0.6))
        elif t == "motion":
            try:
                self.overlay.model.StartMotion(a["group"], a.get("index", 0), 3)
            except Exception:
                pass

    # ---------------------------------------------------------------- 메인 루프
    def _frame(self):
        if self._closing:
            return
        now = time.time()
        dt = min(0.05, max(1 / 240, now - self.last))
        self.last = now
        try:
            while True:
                self._handle(self.events.get_nowait())
        except queue.Empty:
            pass

        try:
            while True:
                fn, done = self._ui_calls.get_nowait()
                try:
                    fn()
                finally:
                    done.set()
        except queue.Empty:
            pass
        self.overlay.poll()
        if self.overlay.should_close():
            return self.shutdown()
        self.overlay.begin_frame(dt)                       # Update
        o, f, speaking = self.player.lip_state()           # 재생 위치 기준 입 모양
        self.engine.set_speaking(speaking or self.engine.speaking and self.player.busy)
        self.engine.update(dt)                             # SetParam (Update 이후)
        if speaking:
            self.overlay.model.SetParamById("ParamMouthOpenY", float(o))   # 립싱크는 최종 덮어쓰기
        self.overlay.end_frame()                           # Draw

        self.bubble.set_anchor(*self.overlay.head_anchor())
        self._place_input()

        if self._pending_turn_done and not self.player.busy:
            self._pending_turn_done = False
            self.bubble.hide(after_ms=2600)
            self.engine.set_expression("neutral")
            if self.stt and self.mic_on:
                self.stt.resume()
        self.root.after(8, self._frame)

    def run(self):
        self.root.after(10, self._frame)
        self.root.mainloop()

    def shutdown(self):
        if self._closing:
            return
        self._closing = True
        try:
            if self.stt:
                self.stt.stop()
            self.player.close()
            self.overlay.close()
        finally:
            self.root.quit()
            self.root.destroy()


def main():
    if "--version" in sys.argv:
        print("avatar-chat 1.0")
        return
    App().run()


if __name__ == "__main__":
    main()
