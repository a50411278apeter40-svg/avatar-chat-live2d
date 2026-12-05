"""폰 안에서 도는 파이썬 코드 실행기(안드로이드는 Chaquopy, iOS는 내장 CPython 이 이 파일을 불러 쓴다).

데스크톱 Python_REPL 도구와 같은 역할: 코드를 실행하고 print 출력·마지막 식의 값·오류를 글로 돌려준다.
- 실행 사이에 변수가 유지된다(REPL 처럼). reset=True 면 새로 시작.
- 시간 제한: 코드는 작업 스레드에서 돌리고 호출자는 제한 시간만 기다린다. 넘으면 그 스레드에 시간초과 예외를 반복해서 던진다
  (sys.settrace 방식은 'while True: pass' 같은 한 줄 루프에서 줄 이벤트가 없어 영원히 안 멈추므로 쓰지 않는다).
  time.sleep 은 잘게 쪼개 끊을 수 있게 바꿔 둔다. C 함수 안에서 오래 도는 코드(예: sum(range(10**12)))는 끊지 못해도
  호출자(앱)는 제한 시간에 '시간 초과' 를 돌려받고, 그 코드는 백그라운드에 남는다는 점을 알려 준다.
- 출력이 너무 길면 자른다. input() 은 막는다(폰에는 입력할 콘솔이 없다).
"""
import ast
import builtins
import contextlib
import ctypes
import io
import sys
import threading
import time
import traceback

MAX_OUTPUT = 12000
_GLOBALS = {"__name__": "__main__", "__builtins__": builtins}
_CURRENT_CODE = ""
_STUCK = []                      # 끊지 못해 백그라운드에 남은 스레드들(다음 실행 때 알려 준다)
_LOCK = threading.Lock()         # 한 번에 하나만 실행(변수·출력이 섞이지 않게)


class _Timeout(BaseException):   # Exception 이 아니라서 사용자 코드의 'except Exception:' 에 잡히지 않는다
    pass


def _no_input(*_a, **_k):
    raise RuntimeError("폰에서는 input() 으로 입력을 받을 수 없어요. 값을 코드에 직접 넣어 주세요.")


_real_sleep = time.sleep


def _chunk_sleep(sec):
    """time.sleep 을 0.05초씩 쪼갠다. 한 번에 길게 자면 비동기 예외가 들어갈 틈이 없어 끊을 수 없다."""
    end = time.monotonic() + float(sec)
    while True:
        left = end - time.monotonic()
        if left <= 0:
            return
        _real_sleep(min(0.05, left))


def _limit(s: str) -> str:
    return s if len(s) <= MAX_OUTPUT else s[:MAX_OUTPUT] + "\n...(출력이 너무 길어 잘렸어요)"


def _user_traceback(e: BaseException) -> str:
    """사용자 코드('<폰 파이썬>') 프레임만 보여 준다(실행기 내부 줄·소스 조각이 섞이지 않게)."""
    frames = [f for f in traceback.extract_tb(e.__traceback__) if f.filename == "<폰 파이썬>"]
    code_lines = _CURRENT_CODE.splitlines()
    parts = []
    if frames:
        parts.append("Traceback (most recent call last):")
        for f in frames:
            parts.append(f'  줄 {f.lineno}, {f.name if f.name != "<module>" else "코드"}')
            if f.lineno and 1 <= f.lineno <= len(code_lines):
                parts.append("    " + code_lines[f.lineno - 1].strip())
    parts.append("".join(traceback.format_exception_only(type(e), e)).rstrip())
    return "\n".join(parts)


def _inject(tid: int, exc: type) -> bool:
    n = ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_ulong(tid), ctypes.py_object(exc))
    if n > 1:                                          # 여러 스레드에 걸렸다면 되돌린다(안전장치)
        ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_ulong(tid), None)
        return False
    return n == 1


def run(code: str, timeout: float = 20.0, reset: bool = False) -> str:
    """코드를 실행하고 결과 글을 돌려준다. 예외를 밖으로 던지지 않는다."""
    global _GLOBALS, _CURRENT_CODE
    if reset:
        wd = _GLOBALS.get("WORKDIR")
        _GLOBALS = {"__name__": "__main__", "__builtins__": builtins}
        if wd:
            _GLOBALS["WORKDIR"] = wd
    code = code or ""
    _CURRENT_CODE = code
    timeout = max(0.5, float(timeout))

    # 이전에 끊지 못한 스레드가 아직 돌고 있으면 변수·출력이 섞일 수 있어 먼저 알려 준다
    _STUCK[:] = [t for t in _STUCK if t.is_alive()]
    if _STUCK:
        return ("이전에 실행한 코드가 아직 끝나지 않고 백그라운드에서 돌고 있어요(끊지 못했어요). "
                "그 코드가 끝나길 기다리거나 앱을 다시 시작해 주세요.")

    try:
        tree = ast.parse(code, mode="exec")
    except SyntaxError as e:
        return _limit(f"문법 오류: {e.msg} (줄 {e.lineno}, 칸 {e.offset})\n{(e.text or '').rstrip()}")

    last_expr = None                                   # 마지막 문장이 식이면 그 값을 REPL 처럼 보여 준다
    if tree.body and isinstance(tree.body[-1], ast.Expr):
        last_expr = ast.Expression(tree.body.pop().value)
        ast.fix_missing_locations(last_expr)

    out = io.StringIO()
    box = {"end": None, "value": None, "err": None}

    def work():
        _GLOBALS["input"] = _no_input
        old_sleep = time.sleep
        time.sleep = _chunk_sleep
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                exec(compile(tree, "<폰 파이썬>", "exec"), _GLOBALS)
                if last_expr is not None:
                    v = eval(compile(last_expr, "<폰 파이썬>", "eval"), _GLOBALS)
                    if v is not None:
                        box["value"] = repr(v)
            box["end"] = "ok"
        except _Timeout:
            box["end"] = "timeout"
        except SystemExit as e:
            box["end"] = "exit"; box["err"] = e.code
        except BaseException as e:
            box["end"] = "error"; box["err"] = _user_traceback(e)
        finally:
            time.sleep = old_sleep
            _GLOBALS.pop("input", None)

    with _LOCK:
        th = threading.Thread(target=work, name="avatar-pyexec", daemon=True)
        th.start()
        th.join(timeout)
        if th.is_alive():
            # 시간 초과: 끊을 때까지(최대 3초) 0.15초마다 예외를 던진다. 한 번 잡혀 버려도 다시 던진다.
            stop_by = time.monotonic() + 3.0
            while th.is_alive() and time.monotonic() < stop_by:
                _inject(th.ident, _Timeout)
                th.join(0.15)
            if th.is_alive():
                _STUCK.append(th)
                return _limit(out.getvalue() + f"\n시간 초과: {timeout:g}초 안에 끝나지 않았고 코드를 멈추지도 못했어요. "
                              "(긴 계산이 C 함수 안에서 돌고 있을 수 있어요. 그 코드는 백그라운드에서 계속 돌 수 있어요.)")

    end = box["end"]
    text = out.getvalue()
    if end == "timeout":
        return _limit(text + f"\n시간 초과: {timeout:g}초 안에 끝나지 않아 멈췄어요(무한 반복이 있는지 확인해 주세요).")
    if end == "exit":
        return _limit(text + f"\n(프로그램이 exit({box['err']}) 로 끝났어요)")
    if end == "error":
        return _limit(text + "\n오류:\n" + box["err"])
    if box["value"]:
        text = text + ("\n" if text and not text.endswith("\n") else "") + box["value"]
    return _limit(text) if text.strip() else "(출력 없음: 실행은 끝났어요. 결과를 보려면 print() 를 쓰세요)"


def set_workdir(path: str) -> str:
    """작업 폴더를 정한다(앱의 workspace 폴더). 코드가 상대 경로로 파일을 만들면 여기에 생기고, 변수 WORKDIR 로도 쓸 수 있다."""
    import os
    try:
        os.makedirs(path, exist_ok=True)
        os.chdir(path)
        _GLOBALS["WORKDIR"] = path
        return path
    except OSError as e:
        return f"작업 폴더를 정하지 못했어요: {e}"


def info() -> str:
    """실행기 정보(파이썬 버전·사용 가능한 주요 모듈)."""
    import importlib.util
    mods = [m for m in ("math", "statistics", "json", "re", "datetime", "random", "collections", "itertools", "fractions", "decimal", "sqlite3", "csv", "hashlib", "urllib")
            if importlib.util.find_spec(m) is not None]
    return f"Python {sys.version.split()[0]} ({sys.platform}) | 쓸 수 있는 모듈: {', '.join(mods)}"
