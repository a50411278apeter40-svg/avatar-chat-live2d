"""Avatar Chat - 파이썬 데스크톱 앱 (Live2D + LangChain + Gemini 3.5 + 무료 STT/TTS).

실행:  python main.py        (exe 로 빌드해도 동일)
키:    GEMINI_API_KEY 환경변수, 또는 exe/스크립트 옆의 .env / config.json, 또는 첫 실행 시 입력창.
"""
from __future__ import annotations


import traceback
import crashlog
from crashlog import step, log, log_dir, optional
crashlog.install()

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
    "gemini_api_key": "", "model": "gemma-4-26b-a4b-it", "voice": "ko-KR-SunHiNeural",
    "stt_model": "auto",            # auto | small | base
    "mic_on_start": False, "overlay_mode": "auto", "width": 300, "height": 420,
    "latency_ms": 60, "tts_rate": "+0%", "persona": "",
    "tts_engine": "supertonic", "supertonic_voice": "F1",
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
    # 예전 기본 모델이 설정 파일에 남아 있으면 새 기본 모델로 옮긴다(사용자가 직접 고른 다른 모델은 건드리지 않는다).
    if str(cfg.get("model", "")).strip() in ("gemini-3.5-flash", "gemini-3.8-flash", "gemma-4-31b-it", ""):
        cfg["model"] = DEFAULT_CFG["model"]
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



class _NullModel:
    def __getattr__(self, name):
        return lambda *a, **k: None


class NullOverlay:
    """OpenGL 창을 못 만들었을 때 쓰는 대체물: 같은 인터페이스, 아무것도 그리지 않는다.
    (아바타 없이도 입력창/말풍선/대화는 계속 동작하게 하기 위함)"""
    window = None
    model = _NullModel()
    mode = "none"

    def __init__(self, size=(400, 520)):
        self.size = list(size)
        self._on_close = None

    def set_handlers(self, on_pet=None, on_close=None):
        self._on_close = on_close

    def poll(self): pass
    def should_close(self): return False
    def begin_frame(self, dt): pass
    def end_frame(self): pass
    def close(self): pass
    def resize(self, w, h): pass
    def head_anchor(self): return (self.size[0] // 2, 120)
    def window_rect(self):
        try:
            import tkinter as _tk
            r = _tk._default_root
            sw, sh = r.winfo_screenwidth(), r.winfo_screenheight()
        except Exception:
            sw, sh = 1280, 720
        return (sw - self.size[0] - 24, sh - self.size[1] - 80, self.size[0], self.size[1])



class NullTTS:
    """TTS 를 못 쓸 때(네트워크/오디오 라이브러리 문제): 소리 없이 텍스트만 보여 준다."""
    def synth(self, text):
        return None
    def __getattr__(self, name):
        return lambda *a, **k: None


class NullPlayer:
    """오디오 재생을 못 쓸 때의 대체물. 소리는 안 나지만 앱은 계속 동작한다."""
    busy = False
    def set_callbacks(self, **k): pass
    def enqueue(self, clip): pass
    def stop(self): pass
    def close(self): pass
    def lip_state(self): return (0.0, 0.0, False)
    def __getattr__(self, name):
        return lambda *a, **k: None


class NullEngine:
    speaking = False
    def __getattr__(self, name):
        return lambda *a, **k: None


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
        # GL 컨텍스트가 켜지기 '전에' 네이티브 확장(numpy, PyOpenGL 의 numpy 핸들러)을 미리 올려 둔다.
        # Wine/Winlator 에서는 컨텍스트가 켜진 뒤 처음 하는 import 가 치명 예외로 즉사한 사례가 있다.
        step("1b.네이티브 확장 사전 로드: numpy")
        try:
            import numpy  # noqa: F401
            step("1c.사전 로드: PyOpenGL numpy 핸들러")
            from OpenGL.arrays import numpymodule  # noqa: F401
            step("1d.사전 로드 완료")
        except Exception as e:
            log(f"사전 로드 실패(계속 진행): {type(e).__name__}: {e}")
        step("2.오버레이(OpenGL) 창 생성 시도")
        self.overlay = optional("오버레이(OpenGL 아바타 창)",
                                lambda: Overlay(mj, size=(self.cfg["width"], self.cfg["height"]), mode=self.cfg["overlay_mode"]))
        self.avatar_ok = self.overlay is not None
        if not self.avatar_ok:
            self.overlay = NullOverlay((self.cfg["width"], self.cfg["height"]))
            self._overlay_failed_note = ("이 환경의 OpenGL 로는 아바타 창을 만들 수 없어 아바타 없이 실행합니다. "
                                         f"자세한 원인: {log_dir()}")
            log("아바타 없이 계속 진행")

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
        step("3.모션 엔진")
        self.engine = (optional("모션 엔진", lambda: MotionEngine(self.overlay.model, emap)) if self.avatar_ok else None) or NullEngine()
        if self.avatar_ok:
            from motion_engine import find_ad_part_ids
            ads = find_ad_part_ids(mj) + list(self.cfg.get("hide_parts", []))
            self.engine.hidden_parts = ads
            log(f"숨길 파츠(광고/배너): {ads}")

        from bubble import Bubble
        from thought_bubble import ThoughtBubble
        self.bubble = Bubble(self.root)
        self.thought = ThoughtBubble(self.root)            # ReAct 추론·도구 사용을 보여 주는 구름 모양 생각 풍선(말풍선과 별개)

        step("4.TTS/오디오 플레이어")

        def _mk_tts():
            from tts import TTS
            return TTS(voice=self.cfg["voice"], rate=self.cfg["tts_rate"],
                       engine=self.cfg.get("tts_engine", "supertonic"),
                       supertonic_voice=self.cfg.get("supertonic_voice", "F1"))

        def _mk_player():
            from player import Player
            return Player(latency_ms=int(self.cfg["latency_ms"]))

        self.tts = optional("TTS(음성 합성)", _mk_tts) or NullTTS()
        try:   # 로컬 신경망 모델은 첫 합성에 3~4초 걸리므로 백그라운드에서 미리 올린다
            if hasattr(self.tts, "warmup"):
                import threading
                threading.Thread(target=self.tts.warmup, daemon=True).start()
        except Exception:
            pass
        self.player = optional("오디오 재생", _mk_player) or NullPlayer()
        self.audio_ok = not isinstance(self.player, NullPlayer)
        self.player.set_callbacks(on_start=lambda c: self.events.put(("clip_start", c)),
                                  on_end=lambda c: self.events.put(("clip_end", c)))

        step("5.AI 에이전트(LangChain/도구 로드)")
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

        step("6.입력창 구성")
        self.overlay.set_handlers(on_pet=self._on_pet, on_close=self.shutdown)
        self._build_input_window()
        self.work: "queue.Queue[tuple]" = queue.Queue()
        threading.Thread(target=self._worker, daemon=True).start()
        threading.Thread(target=self._load_stt, daemon=True).start()

        self.last = time.time()
        n = getattr(self.agent, "restored", 0)
        hello = "다시 만나서 반가워요! 지난 대화를 기억하고 있어요." if (n or self.agent.chat.summary) else "안녕하세요! 말을 걸어 주세요."
        if getattr(self, "_overlay_failed_note", None):
            hello = "아바타 화면을 띄우지 못했어요. 대화는 할 수 있어요. 원인은 logs 폴더에 있어요."
        self.bubble.show(hello, 1.5)
        self.bubble.hide(after_ms=6000 if not self.avatar_ok else 3500)
        step("7.초기화 완료, 메인 루프 시작")

    # ---------------------------------------------------------------- 스크린샷용 숨김/복원 (UI 스레드에서 실행)
    def _on_ui(self, fn, timeout: float = 3.0):
        done = threading.Event()
        self._ui_calls.put((fn, done))
        done.wait(timeout)

    def _hide_ui(self):
        import glfw
        try:
            if self.overlay.window is not None: glfw.hide_window(self.overlay.window)
        except Exception:
            pass
        for w in (self.input_win, self.bubble.win, self.thought.win):
            try:
                w.withdraw()
            except Exception:
                pass
        self.root.update_idletasks()

    def _show_ui(self):
        import glfw
        try:
            if self.overlay.window is not None: glfw.show_window(self.overlay.window)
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
        tk.Button(f, text="📎", width=3, relief="flat", bg="#2b3042", fg="white",
                  command=self.pick_files).pack(side="left", padx=(0, 6))
        self.entry = tk.Entry(f, width=26, bg="#2b3042", fg="white", insertbackground="white", relief="flat")
        self.entry.pack(side="left", ipady=5)
        self.entry.bind("<Return>", lambda e: self._submit())
        tk.Button(f, text="↵", width=3, relief="flat", bg="#7aa7ff", command=self._submit).pack(side="left", padx=(6, 0))
        tk.Button(f, text="💬", width=3, relief="flat", bg="#2b3042", fg="white",
                  command=self.open_chats).pack(side="left", padx=(6, 0))
        tk.Button(f, text="✕", width=2, relief="flat", bg="#2b3042", fg="white", command=self.shutdown).pack(side="left", padx=(6, 0))
        self.chip_row = tk.Frame(w, bg="#1c1f2b")          # 보낼 첨부 파일 미리보기 줄 (비어 있으면 숨김)
        self.heard = tk.Label(w, text="", bg="#1c1f2b", fg="#9fc2ff", font=("TkDefaultFont", 9))
        self.heard.pack(fill="x")
        self.pending: list = []                            # 아직 보내지 않은 첨부 [att,...]
        self._chat_win = None
        w.bind("<Control-v>", lambda e: None)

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
        if not t and not self.pending:
            return
        self.entry.delete(0, "end")
        if t in ("/새대화", "/new"):
            self.new_chat()
            return
        if t in ("/대화", "/대화목록", "/chats"):
            self.open_chats()
            return
        if t in ("/초기화", "/reset", "/기억초기화"):
            self.agent.reset()                      # 모델이 기억하는 대화만 비움 (history/log.jsonl 은 보관)
            self.bubble.show("대화 기억을 초기화했어요. (기록 파일은 보관돼요)", 1.5)
            self.bubble.hide(after_ms=3000)
            return
        self.ask(t)

    # ---------------------------------------------------------------- 첨부 / 대화 목록
    def pick_files(self):
        """파일 선택 창을 열어 현재 대화 폴더로 복사하고, 입력창 아래에 미리보기 칩으로 보여 준다."""
        from tkinter import filedialog
        paths = filedialog.askopenfilenames(parent=self.input_win, title="AI 에게 보낼 파일 선택 (이미지·영상·오디오·문서·압축 등 모두)")
        for p in paths:
            try:
                att = self.agent.add_upload(p)
            except Exception as e:
                self.heard.config(text=f"첨부 실패: {type(e).__name__}: {str(e)[:80]}")
                continue
            self.pending.append(att)
        self._render_chips()

    def _render_chips(self):
        from chat_window import AttachmentChip
        for c in self.chip_row.winfo_children():
            c.destroy()
        if not self.pending:
            self.chip_row.pack_forget()
            self._place_input()
            return
        self.chip_row.pack(fill="x", padx=6, pady=(0, 4), before=self.heard)
        for att in self.pending:
            AttachmentChip(self.chip_row, self.agent, att, on_remove=self._remove_pending, size=56).pack(side="left", padx=3)
        self._place_input()

    def _remove_pending(self, att):
        self.pending = [a for a in self.pending if a is not att and a.get("name") != att.get("name")]
        self._render_chips()

    def open_chats(self):
        if self._chat_win is not None:
            try:
                if self._chat_win.winfo_exists():
                    self._chat_win.lift()
                    self._chat_win.focus_force()
                    return
            except Exception:
                pass
        from chat_window import ChatWindow
        self._chat_win = ChatWindow(self.root, self.agent, on_switched=self._after_switch)

    def _after_switch(self):
        """대화를 바꾸거나 새로 만든 뒤: 보낼 첨부를 비우고 인사 말풍선."""
        self.pending = []
        self._render_chips()
        self.bubble.show(f"'{self.agent.conversations()[0]['title'] if self.agent.conversations() else '대화'}' 로 이동했어요.", 1.2)
        self.bubble.hide(after_ms=2500)

    def new_chat(self):
        if self.busy or self.agent.busy:
            self.bubble.show("답하는 중이라 잠시 뒤에 새 대화를 만들 수 있어요.", 1.2)
            self.bubble.hide(after_ms=2500)
            return
        if self.agent.new_chat():
            self._after_switch()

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
                           on_final=lambda t, l: self.events.put(("heard_final", t)),
                           on_status=lambda s: self.events.put(("stt_status", s)))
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
            # 원인을 사용자가 읽을 수 있게 그대로 보여 준다(장치 없음/사용 중/권한 등)
            self.heard.config(text=str(e)[:160])
            log(f"마이크 열기 실패: {type(e).__name__}: {e}")
            return
        self.mic_on = on
        self.mic_btn.config(bg="#ff5d6c" if on else "#2b3042")
        if not on:
            self.heard.config(text="")

    # ---------------------------------------------------------------- 대화
    def ask(self, text: str):
        self.player.stop()
        self.agent.cancel()
        atts, self.pending = list(self.pending), []
        shown = text or ("(파일 " + str(len(atts)) + "개)")
        self.bubble.show(shown + (f"  📎{len(atts)}" if atts else ""), 0.0, user=True)
        self.bubble.hide(after_ms=1400)
        self.engine.set_expression("thinking", 0.5)
        self.thought.hide()                                # 새 질문: 지난 생각은 지우고 새로 시작
        self._render_chips()
        self.work.put((text, atts))

    def _worker(self):
        """LLM 스트리밍 + TTS 합성(문장 단위 파이프라인). UI 는 건드리지 않고 events 로만 알린다."""
        while True:
            item = self.work.get()
            # 쌓인 입력이 있으면 마지막 것만 처리 (단, 첨부가 있는 이전 입력은 버리지 않고 합친다)
            while not self.work.empty():
                nxt = self.work.get_nowait()
                if isinstance(item, tuple) and item[1]:
                    nxt = (nxt[0] if isinstance(nxt, tuple) else nxt, item[1] + (nxt[1] if isinstance(nxt, tuple) else []))
                item = nxt
            text, atts = item if isinstance(item, tuple) else (item, [])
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
                self.agent.stream_reply(text, on_segment=lambda s: seg_q.put(s), attachments=atts,
                                         on_thought=lambda k, t: self.events.put(("thought", k, t)))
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
        elif kind == "thought":
            self.thought.add(ev[1], ev[2])                 # 추론·도구 사용·결과 → 구름 모양 생각 풍선(TTS 로 읽지 않는다)
        elif kind == "turn_done":
            self._pending_turn_done = True
        elif kind == "stt_status":
            if ev[1]:
                self.heard.config(text=ev[1][:150])
            elif self.mic_on:
                self.heard.config(text="🎤 듣는 중")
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
        self.engine.hide_parts()                           # 광고/배너 파츠 숨김 (Update 이후)
        if speaking:
            self.overlay.model.SetParamById("ParamMouthOpenY", float(o))   # 립싱크는 최종 덮어쓰기
        self.overlay.end_frame()                           # Draw

        self.bubble.set_anchor(*self.overlay.head_anchor())
        self.thought.set_anchor(*self.overlay.head_anchor(), self.overlay.window_rect())
        self._place_input()

        if self._pending_turn_done and not self.player.busy:
            self._pending_turn_done = False
            self.bubble.hide(after_ms=2600)
            self.thought.hide(after_ms=7000)               # 생각 풍선은 말풍선보다 오래 남겨 읽을 시간을 준다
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
    crashlog.install()
    if "--version" in sys.argv:
        print("avatar-chat 1.0")
        return
    try:
        step("1.App 초기화 시작")
        App().run()
        step("정상 종료")
    except SystemExit:
        raise
    except BaseException as e:
        txt = traceback.format_exc()
        log("[main 치명적 오류]\n" + txt)
        step(f"치명적 오류: {type(e).__name__}: {e}")
        crashlog.fatal("Avatar Chat 시작 실패",
                       f"{type(e).__name__}: {e}\n\n로그 위치:\n{log_dir()}\n\n(이 폴더의 trace.txt, app.log, native_crash.txt 를 보내 주세요)")
        sys.exit(1)


if __name__ == "__main__":
    main()
