"""어떤 Windows/Wine/Winlator 에서도 '말없이 죽지 않게' 하는 안전장치.

- 창 없는 exe(console=False)는 예외가 나도 아무것도 안 보인다 -> 모든 예외를 파일에 남기고 메시지 상자로 보여 준다
- faulthandler: 파이썬 코드가 아닌 네이티브 크래시(DLL, OpenGL 드라이버)도 마지막 스택을 파일에 남긴다
- step(): 초기화 단계를 파일에 즉시 기록(fsync) -> 프로세스가 즉사해도 마지막 단계가 남아 '어디서 죽었는지' 알 수 있다
- 로그 위치: exe 옆 logs/ (쓰기 불가면 임시폴더)
"""
from __future__ import annotations

import faulthandler
import io
import os
import sys
import tempfile
import threading
import time
import traceback
from pathlib import Path

_dir: Path | None = None
_fh_file = None
_lock = threading.Lock()
_trace_path: Path | None = None
_log_path: Path | None = None


def _pick_dir() -> Path:
    cands = []
    base = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).resolve().parent.parent
    cands.append(base / "logs")
    cands.append(Path(tempfile.gettempdir()) / "AvatarChat_logs")
    cands.append(Path.home() / "AvatarChat_logs")
    for c in cands:
        try:
            c.mkdir(parents=True, exist_ok=True)
            t = c / ".w"
            t.write_text("x")
            t.unlink()
            return c
        except Exception:
            continue
    return Path(tempfile.gettempdir())


def log_dir() -> Path:
    global _dir
    if _dir is None:
        _dir = _pick_dir()
    return _dir


def _safe_stdio():
    """stdout/stderr 가 None(창 없는 exe)이거나 cp949/cp1252 여도 print 가 앱을 죽이지 않게 한다."""
    for name in ("stdout", "stderr"):
        st = getattr(sys, name, None)
        try:
            if st is None:
                setattr(sys, name, open(os.devnull, "w", encoding="utf-8"))
            elif hasattr(st, "reconfigure"):
                st.reconfigure(encoding="utf-8", errors="replace")
            else:
                setattr(sys, name, io.TextIOWrapper(st.buffer, encoding="utf-8", errors="replace", line_buffering=True))
        except Exception:
            try:
                setattr(sys, name, open(os.devnull, "w", encoding="utf-8"))
            except Exception:
                pass


def attach_console():
    """창 없는 exe 에 콘솔을 붙인다(진단용: `AvatarChat.exe --console`).
    Windows/Wine 의 AllocConsole 을 쓰고, 파이썬 stdout/stderr 를 그 콘솔(CONOUT$)로 연결한다."""
    if os.name != "nt":
        return False
    try:
        import ctypes
        k32 = ctypes.windll.kernel32
        if not k32.GetConsoleWindow():
            k32.AllocConsole()
        sys.stdout = open("CONOUT$", "w", encoding="utf-8", errors="replace", buffering=1)
        sys.stderr = sys.stdout
        try:
            sys.stdin = open("CONIN$", "r", encoding="utf-8", errors="replace")
        except Exception:
            pass
        return True
    except Exception:
        return False


def log(msg: str):
    """일반 로그(파일 + 시간)."""
    try:
        with _lock, open(_log_path or (log_dir() / "app.log"), "a", encoding="utf-8", errors="replace") as f:
            f.write(f"{time.strftime('%H:%M:%S')} {msg}\n")
    except Exception:
        pass
    if _echo:
        try:
            print(f"[log] {msg}", flush=True)
        except Exception:
            pass


HANG_SECONDS = 20          # 초기화 단계가 이 시간 넘게 안 바뀌면 '멈춤'으로 보고 모든 스레드의 스택을 남긴다
_hang_file = None


def _arm_watchdog():
    """다음 단계가 오기 전까지의 시한을 건다. 시한이 지나면 파이썬이 모든 스레드의 현재 위치를 hang_stacks.txt 에 적는다.
    (즉사하는 크래시는 native_crash.txt 에, 죽지 않고 멈춘 교착은 여기에 남는다. 에뮬레이터 위에서는 후자가 흔하다.)"""
    global _hang_file
    try:
        if _hang_file is None:
            _hang_file = open(log_dir() / "hang_stacks.txt", "a", encoding="utf-8", errors="replace")
        _hang_file.write(f"\n===== {time.strftime('%H:%M:%S')} 이 시각에 시한을 걸었다(다음 단계가 {HANG_SECONDS}초 안에 안 오면 아래에 스택이 적힌다) =====\n")
        _hang_file.flush()
        faulthandler.cancel_dump_traceback_later()
        faulthandler.dump_traceback_later(HANG_SECONDS, repeat=False, file=_hang_file, exit=False)
    except Exception:
        pass


def disarm_watchdog():
    """초기화가 끝났다(창이 뜬 뒤 등): 이후의 정상적인 대기는 멈춤으로 보지 않는다."""
    try:
        faulthandler.cancel_dump_traceback_later()
    except Exception:
        pass


def step(name: str):
    """초기화 단계 기록. 즉시 디스크에 반영한다(프로세스가 바로 죽어도 남도록)."""
    _arm_watchdog()
    try:
        with _lock, open(_trace_path or (log_dir() / "trace.txt"), "a", encoding="utf-8", errors="replace") as f:
            f.write(f"{time.strftime('%H:%M:%S')} {name}\n")
            f.flush()
            os.fsync(f.fileno())
    except Exception:
        pass
    if _echo:
        try:
            print(f"[단계] {name}", flush=True)
        except Exception:
            pass


def fatal(title: str, text: str):
    """사용자에게 보이는 오류 창. tkinter -> Windows MessageBox -> 파일만 순서로 시도."""
    log(f"[FATAL] {title}: {text[:2000]}")
    shown = False
    try:
        import tkinter as tk
        from tkinter import messagebox
        r = tk.Tk()
        r.withdraw()
        messagebox.showerror(title, text[:1800])
        r.destroy()
        shown = True
    except Exception:
        pass
    if not shown and os.name == "nt":
        try:
            import ctypes
            ctypes.windll.user32.MessageBoxW(0, text[:1800], title, 0x10)
            shown = True
        except Exception:
            pass
    return shown


def _phone_visible_dir():
    """에뮬레이터(Winlator 등)에서 폰의 파일 앱으로 열어 볼 수 있는 폴더를 찾는다. 못 찾으면 None.
    Winlator 는 안드로이드의 Download 폴더를 D: 등으로 연결해 두는 것이 일반적이다. 쓸 수 있는 첫 곳을 쓴다."""
    cands = []
    for drive in ("D", "E", "F", "G", "H"):
        cands.append(Path(f"{drive}:/"))
    for z in ("Z:/sdcard/Download", "Z:/storage/emulated/0/Download", "Z:/storage/emulated/0", "Z:/sdcard"):
        cands.append(Path(z))
    for base in cands:
        try:
            if not base.exists():
                continue
            d = base / "AvatarChat_logs"
            d.mkdir(parents=True, exist_ok=True)
            t = d / ".w"
            t.write_text("x")
            t.unlink()
            return d
        except Exception:
            continue
    return None


def mirror_logs(reason: str = ""):
    """현재 로그 파일들을 폰에서 보이는 폴더에 복사한다(실패해도 조용히 넘어간다). 위치는 로그에 남긴다."""
    try:
        import shutil
        dst = _phone_visible_dir()
        if dst is None:
            return None
        src = log_dir()
        for name in ("trace.txt", "trace_prev.txt", "app.log", "native_crash.txt", "hang_stacks.txt", "errors.log"):
            f = src / name
            if f.exists():
                try:
                    shutil.copyfile(f, dst / name)
                except Exception:
                    pass
        try:
            (dst / "읽어보세요.txt").write_text(
                "Avatar Chat 진단 파일입니다.\n"
                "trace.txt: 시작 단계 기록(마지막 줄이 멈춘/죽은 단계)\n"
                "native_crash.txt: 프로그램이 즉사한 원인\n"
                "hang_stacks.txt: 죽지는 않고 멈췄을 때 각 스레드가 있던 위치\n"
                "app.log: 일반 기록\n" + (f"\n복사 시점: {time.strftime('%H:%M:%S')} {reason}\n" if reason else ""),
                encoding="utf-8")
        except Exception:
            pass
        return dst
    except Exception:
        return None


def start_mirror_thread(period_s: float = 5.0):
    """백그라운드에서 몇 초마다 로그를 사본 폴더에 복사한다(프로세스가 갑자기 죽어도 직전 상태가 폰에 남게)."""
    def run():
        shown = False
        while True:
            try:
                dst = mirror_logs()
                if dst is not None and not shown:
                    shown = True
                    log(f"진단 파일 사본 위치(폰 파일 앱에서 열 수 있음): {dst}")
            except Exception:
                pass
            time.sleep(period_s)
    try:
        th = threading.Thread(target=run, name="log-mirror", daemon=True)
        th.start()
    except Exception:
        pass


_installed = False
_echo = False          # --console 일 때 로그를 콘솔에도 출력


def install():
    """프로그램 맨 처음에 한 번 호출. 여러 번 불려도 처음 한 번만 동작한다(추적 기록 보존)."""
    global _trace_path, _log_path, _fh_file, _installed
    if _installed:
        return
    _installed = True
    global _echo
    if "--console" in sys.argv:
        _echo = attach_console()
    else:
        _safe_stdio()
    d = log_dir()
    _trace_path = d / "trace.txt"
    _log_path = d / "app.log"
    try:                                   # 새 실행마다 이전 추적을 보관하고 새로 시작
        if _trace_path.exists():
            prev = d / "trace_prev.txt"
            try:
                prev.unlink()
            except Exception:
                pass
            _trace_path.rename(prev)
    except Exception:
        pass
    try:
        _fh_file = open(d / "native_crash.txt", "a", encoding="utf-8", errors="replace")
        _fh_file.write(f"\n===== 실행 {time.strftime('%Y-%m-%d %H:%M:%S')} =====\n")
        _fh_file.flush()
        faulthandler.enable(file=_fh_file, all_threads=True)    # SIGSEGV/SIGABRT/예외 코드 시 스택 기록
    except Exception:
        pass

    def _hook(et, ev, tb):
        txt = "".join(traceback.format_exception(et, ev, tb))
        log("[UNCAUGHT]\n" + txt)
        fatal("Avatar Chat 오류", f"예기치 않은 오류가 발생했습니다.\n\n{ev}\n\n자세한 내용: {d}")

    def _thook(args):
        log(f"[THREAD {getattr(args.thread, 'name', '?')}]\n" + "".join(
            traceback.format_exception(args.exc_type, args.exc_value, args.exc_traceback)))

    sys.excepthook = _hook
    threading.excepthook = _thook
    log(f"시작 | frozen={getattr(sys, 'frozen', False)} | python={sys.version.split()[0]} | os={os.name} | "
        f"wine={'WINEPREFIX' in os.environ or 'WINELOADER' in os.environ} | exe={sys.executable}")
    step("0.crashlog 설치 완료")
    start_mirror_thread()


def optional(name: str, fn, fallback=None):
    """실패해도 앱이 계속 뜨게 하는 선택 단계. 예외는 로그에 남기고 fallback 을 돌려준다."""
    step(f"선택 단계 시작: {name}")
    try:
        r = fn()
        step(f"선택 단계 성공: {name}")
        return r
    except BaseException as e:             # SystemExit 제외한 모든 예외
        if isinstance(e, (KeyboardInterrupt,)):
            raise
        log(f"[선택 단계 실패] {name}: {type(e).__name__}: {e}\n{traceback.format_exc()}")
        step(f"선택 단계 실패(계속 진행): {name}: {type(e).__name__}")
        return fallback
