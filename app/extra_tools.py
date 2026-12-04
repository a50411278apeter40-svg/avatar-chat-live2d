"""AI 에이전트용 추가 도구 모음.

  1. 파일 관리      : LangChain FileManagementToolkit
  2. 파이썬 실행    : LangChain PythonREPLTool (langchain_experimental)
  3. 웹 브라우저    : LangChain PlayWrightBrowserToolkit (headless=False)
  4. 위키백과       : LangChain WikipediaQueryRun
  5. DuckDuckGo     : LangChain DuckDuckGoSearchRun (ddgs)
  6. google_search  : requests 직접 구현 (세션/쿠키/헤더 위장 + 차단 감지 + Bing/ddgs 자동 폴백)
  7. 화면 조작      : 현재 화면을 이미지로 Gemini 에 돌려주고, 좌표 이동/클릭/드래그/스크롤/타이핑/단축키

모든 도구는 실패해도 예외 대신 '오류 문자열'을 돌려주어 모델이 스스로 다른 방법을 고르게 한다.
"""
from __future__ import annotations

import asyncio
import base64
import io
import os
import random
import re
import sys
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional
from urllib.parse import parse_qs, quote_plus, unquote, urlparse

from langchain_core.tools import BaseTool, StructuredTool, tool


# =========================================================== 경로
def work_dir() -> Path:
    """파일 도구/파이썬 도구가 쓰는 작업 폴더 (exe 옆 workspace)."""
    base = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).resolve().parent.parent
    d = base / "workspace"
    d.mkdir(parents=True, exist_ok=True)
    return d


# =========================================================== google_search (requests 직접 구현)
_UAS = [
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36",
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0",
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15",
]


class _GoogleSession:
    """사람 브라우저처럼 보이도록 세션/쿠키/헤더/지연/재시도를 관리한다."""

    def __init__(self):
        import requests
        self.requests = requests
        self.lock = threading.Lock()
        self.last = 0.0
        self.s = None
        self._new_session()

    def _new_session(self):
        s = self.requests.Session()
        ua = random.choice(_UAS)
        s.headers.update({
            "User-Agent": ua,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language": "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7",
            "Accept-Encoding": "gzip, deflate",
            "Upgrade-Insecure-Requests": "1",
            "Sec-Fetch-Dest": "document", "Sec-Fetch-Mode": "navigate",
            "Sec-Fetch-Site": "same-origin", "Sec-Fetch-User": "?1",
            "Sec-Ch-Ua-Mobile": "?0",
            "Sec-Ch-Ua-Platform": '"Windows"',
            "DNT": "1", "Connection": "keep-alive",
        })
        # 동의 화면(consent)을 건너뛰는 쿠키
        s.cookies.set("CONSENT", "YES+cb.20240101-00-p0.ko+FX+000", domain=".google.com")
        s.cookies.set("SOCS", "CAISHAgBEhJnd3NfMjAyMzA4MTAtMF9SQzIaAmVuIAEaBgiAo_CmBg", domain=".google.com")
        self.s = s

    def get(self, url: str, params: dict, referer: Optional[str] = None):
        with self.lock:  # 요청 간격을 사람처럼 벌린다 (너무 빠른 연타가 차단의 주원인)
            wait = 1.2 + random.random() * 1.6 - (time.time() - self.last)
            if wait > 0:
                time.sleep(wait)
            self.last = time.time()
        if referer:
            self.s.headers["Referer"] = referer
        return self.s.get(url, params=params, timeout=20, allow_redirects=True)


_gsession: Optional[_GoogleSession] = None


def _blocked(resp) -> bool:
    t = resp.text[:20000]
    return (resp.status_code in (403, 429, 503)
            or "/sorry/" in resp.url or "unusual traffic" in t
            or "enablejs" in t or "recaptcha" in t.lower() or "captcha" in t.lower())


def _clean_google_url(h: str) -> str:
    if h.startswith("/url?"):
        q = parse_qs(urlparse(h).query).get("q", [""])[0]
        return unquote(q) or h
    return h


def _parse_google(html: str, limit: int) -> List[Dict[str, str]]:
    from bs4 import BeautifulSoup
    soup = BeautifulSoup(html, "lxml")
    out: List[Dict[str, str]] = []
    seen = set()
    for h3 in soup.find_all("h3"):
        a = h3.find_parent("a") or h3.find("a")
        if not a or not a.get("href"):
            continue
        url = _clean_google_url(a["href"])
        if not url.startswith("http") or "google." in urlparse(url).netloc or url in seen:
            continue
        seen.add(url)
        box = a.find_parent("div", class_=True)
        snippet = ""
        for _ in range(4):
            if box is None:
                break
            txt = box.get_text(" ", strip=True)
            if len(txt) > len(h3.get_text(strip=True)) + 30:
                snippet = txt.replace(h3.get_text(strip=True), "", 1).strip()
                break
            box = box.find_parent("div")
        out.append({"title": h3.get_text(" ", strip=True), "url": url, "snippet": snippet[:300]})
        if len(out) >= limit:
            break
    return out


def _unbing(h: str) -> str:
    """Bing 의 /ck/a?u=a1<base64url> 리디렉트를 실제 주소로 푼다."""
    q = parse_qs(urlparse(h).query).get("u", [""])[0]
    if q.startswith("a1"):
        b = q[2:]
        b += "=" * (-len(b) % 4)
        try:
            return base64.urlsafe_b64decode(b).decode()
        except Exception:
            return h
    return h


def _search_bing(sess: _GoogleSession, q: str, limit: int, lang: str) -> List[Dict[str, str]]:
    from bs4 import BeautifulSoup
    r = sess.get("https://www.bing.com/search",
                 {"q": q, "setlang": lang, "cc": "KR" if lang == "ko" else "US"}, referer="https://www.bing.com/")
    if r.status_code != 200:
        return []
    out = []
    for li in BeautifulSoup(r.text, "lxml").select("li.b_algo"):
        a = li.select_one("h2 a")
        if not a or not a.get("href"):
            continue
        p = li.select_one("p, .b_caption p")
        out.append({"title": a.get_text(" ", strip=True), "url": _unbing(a["href"]),
                    "snippet": (p.get_text(" ", strip=True) if p else "")[:300]})
        if len(out) >= limit:
            break
    return out


def _search_ddgs(q: str, limit: int, lang: str) -> List[Dict[str, str]]:
    try:
        try:
            from ddgs import DDGS
        except ImportError:
            from duckduckgo_search import DDGS
        region = "kr-kr" if lang == "ko" else "wt-wt"
        res = DDGS().text(q, region=region, max_results=limit)
        return [{"title": r.get("title", ""), "url": r.get("href") or r.get("url", ""),
                 "snippet": (r.get("body") or "")[:300]} for r in res or []]
    except Exception:
        return []


def google_search_impl(query: str, num_results: int = 8, lang: str = "ko") -> str:
    """requests 로 구글 검색. 구글이 JS 챌린지/캡차로 막으면 Bing -> ddgs 순으로 자동 폴백."""
    global _gsession
    num_results = max(1, min(int(num_results or 8), 15))
    if _gsession is None:
        _gsession = _GoogleSession()
    sess = _gsession
    used, results, notes = "", [], []

    for attempt in range(2):
        try:
            r = sess.get("https://www.google.com/search",
                         {"q": query, "hl": lang, "gl": "kr" if lang == "ko" else "us",
                          "num": num_results, "pws": "0", "safe": "off", "ie": "UTF-8", "oe": "UTF-8"},
                         referer="https://www.google.com/")
            if _blocked(r):
                notes.append(f"google 차단({r.status_code})")
                sess._new_session()          # 새 세션/UA 로 한 번 더
                continue
            results = _parse_google(r.text, num_results)
            if results:
                used = "google"
                break
            notes.append("google 파싱결과 없음")
        except Exception as e:
            notes.append(f"google 오류 {type(e).__name__}")
            break

    if not results:
        try:
            results = _search_bing(sess, query, num_results, lang)
            used = "bing(구글 대체)" if results else used
        except Exception as e:
            notes.append(f"bing 오류 {type(e).__name__}")
    if not results:
        results = _search_ddgs(query, num_results, lang)
        used = "duckduckgo(구글 대체)" if results else used
    if not results:
        return "검색 결과를 가져오지 못했습니다. (" + ", ".join(notes) + ") 잠시 후 다시 시도하거나 다른 도구를 쓰세요."

    lines = [f"[검색엔진: {used}] '{query}' 결과 {len(results)}건"]
    for i, r in enumerate(results, 1):
        lines.append(f"{i}. {r['title']}\n   {r['url']}\n   {r['snippet']}")
    return "\n".join(lines)


@tool
def duckduckgo_search_tool(query: str, max_results: int = 6) -> str:
    """DuckDuckGo 웹 검색(광고 추적 없는 검색). query=검색어. 제목/URL/요약을 돌려준다."""
    try:
        from ddgs import DDGS
        last = ""
        for backend in ("duckduckgo", "bing", "brave", "auto"):
            try:
                res = DDGS(timeout=12).text(query, region="kr-kr", max_results=max(1, min(int(max_results), 12)),
                                            backend=backend)
                if res:
                    lines = [f"[DuckDuckGo/{backend}] '{query}' 결과 {len(res)}건"]
                    for i, r in enumerate(res, 1):
                        lines.append(f"{i}. {r.get('title', '')}\n   {r.get('href') or r.get('url', '')}\n   {(r.get('body') or '')[:250]}")
                    return "\n".join(lines)
            except Exception as e:
                last = f"{backend}: {type(e).__name__}"
        return f"검색 결과가 없습니다 ({last}). google_search 를 써 보세요."
    except Exception as e:
        return f"duckduckgo_search 오류: {type(e).__name__}: {e}"


duckduckgo_search_tool.name = "duckduckgo_search"


@tool
def google_search(query: str, num_results: int = 8, lang: str = "ko") -> str:
    """구글 웹 검색. query=검색어, num_results=결과 수(1~15), lang='ko' 또는 'en'.
    최신 정보, 뉴스, 사실 확인, 사이트 찾기에 사용한다. 결과의 제목/URL/요약을 돌려준다."""
    try:
        return google_search_impl(query, num_results, lang)
    except Exception as e:
        return f"google_search 오류: {type(e).__name__}: {e}"


# =========================================================== 화면 조작 (Gemini 에게 스크린샷을 보여주고 좌표로 조작)
class ScreenControl:
    """pyautogui 로 마우스/키보드를 조작한다.

    - 좌표는 항상 '모델이 보는 스크린샷' 좌표계 (가로 최대 1280px 로 축소됨)
    - 실제 화면 좌표로의 변환은 내부에서 처리한다 (HiDPI 포함)
    - 아바타 오버레이 창이 스크린샷에 찍히지 않게 하는 훅(hide/show)을 지원한다
    """
    MAX_W = 1280

    def __init__(self):
        self._pg = None
        self.scale = 1.0           # 실제 화면 px / 스크린샷 px
        self.shot_size = (0, 0)
        self.hide_hook = None      # 스크린샷 직전에 오버레이를 숨기는 콜백
        self.show_hook = None
        self.last_cursor = (0, 0)
        self.safe_mode = True      # True: 스크린샷 후 '다음 동작 전' 확인용 정보 포함

    @property
    def pg(self):
        if self._pg is None:
            import pyautogui
            pyautogui.FAILSAFE = False   # 모서리 이동 예외 비활성(아바타가 구석에 있어 오작동 방지)
            pyautogui.PAUSE = 0.02
            self._pg = pyautogui
        return self._pg

    # ---- 스크린샷
    def screenshot_b64(self, with_cursor: bool = True) -> Dict[str, Any]:
        from PIL import Image, ImageDraw
        if self.hide_hook:
            try:
                self.hide_hook()
            except Exception:
                pass
        try:
            time.sleep(0.12)
            img = self.pg.screenshot()
        finally:
            if self.show_hook:
                try:
                    self.show_hook()
                except Exception:
                    pass
        real_w, real_h = img.size
        sw = real_w if real_w <= self.MAX_W else self.MAX_W
        self.scale = real_w / sw
        sh = int(real_h / self.scale)
        img = img.convert("RGB").resize((sw, sh), Image.LANCZOS)
        self.shot_size = (sw, sh)
        if with_cursor:
            try:
                cx, cy = self.pg.position()
                cx, cy = int(cx / self.scale), int(cy / self.scale)
                d = ImageDraw.Draw(img)
                d.ellipse((cx - 9, cy - 9, cx + 9, cy + 9), outline=(255, 40, 40), width=2)
                d.line((cx - 14, cy, cx + 14, cy), fill=(255, 40, 40), width=1)
                d.line((cx, cy - 14, cx, cy + 14), fill=(255, 40, 40), width=1)
            except Exception:
                pass
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=82)
        return {"b64": base64.b64encode(buf.getvalue()).decode(), "w": sw, "h": sh}

    def to_real(self, x: float, y: float):
        if self.shot_size == (0, 0):
            self.screenshot_b64(False)
        x = max(0, min(float(x), self.shot_size[0] - 1))
        y = max(0, min(float(y), self.shot_size[1] - 1))
        return int(x * self.scale), int(y * self.scale)


SCREEN = ScreenControl()


def _image_result(text: str, shot: Dict[str, Any]):
    """텍스트 + 이미지를 함께 돌려준다. (agent.py 가 ToolMessage 로 Gemini 에게 전달)"""
    return [{"type": "text", "text": text},
            {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + shot["b64"]}}]


def build_screen_tools() -> List[BaseTool]:
    S = SCREEN

    def _after(msg: str, settle: float = 0.5):
        time.sleep(settle)
        shot = S.screenshot_b64()
        return _image_result(f"{msg} (화면 {shot['w']}x{shot['h']}, 빨간 원=현재 마우스 위치)", shot)

    @tool
    def screen_capture() -> Any:
        """현재 컴퓨터 화면 전체를 이미지로 본다. 마우스를 움직이기 전에 항상 먼저 호출해
        원하는 요소의 좌표(x,y)를 찾는다. 좌표는 돌려받은 이미지 기준 픽셀이다."""
        try:
            shot = S.screenshot_b64()
            return _image_result(f"현재 화면입니다. 크기 {shot['w']}x{shot['h']} (좌상단이 0,0). 빨간 원=마우스 위치.", shot)
        except Exception as e:
            return f"screen_capture 오류: {type(e).__name__}: {e}"

    @tool
    def mouse_move(x: int, y: int) -> Any:
        """마우스를 화면 이미지 좌표 (x,y) 로 사람처럼 부드럽게 이동한다. 이동 후 화면을 다시 보여준다."""
        try:
            rx, ry = S.to_real(x, y)
            S.pg.moveTo(rx, ry, duration=random.uniform(0.25, 0.5), tween=S.pg.easeInOutQuad)
            return _after(f"마우스를 ({x},{y}) 로 이동했습니다.", 0.2)
        except Exception as e:
            return f"mouse_move 오류: {type(e).__name__}: {e}"

    @tool
    def mouse_click(x: int, y: int, button: str = "left", clicks: int = 1) -> Any:
        """화면 이미지 좌표 (x,y) 로 이동해서 클릭한다. button='left'|'right'|'middle', clicks=1(클릭)|2(더블클릭).
        클릭 후 화면을 다시 보여주므로 결과를 확인하고 다음 동작을 정한다."""
        try:
            rx, ry = S.to_real(x, y)
            S.pg.moveTo(rx, ry, duration=random.uniform(0.2, 0.45), tween=S.pg.easeInOutQuad)
            S.pg.click(button=button if button in ("left", "right", "middle") else "left",
                       clicks=max(1, min(int(clicks), 3)), interval=0.08)
            return _after(f"({x},{y}) 에서 {button} {clicks}회 클릭했습니다.")
        except Exception as e:
            return f"mouse_click 오류: {type(e).__name__}: {e}"

    @tool
    def mouse_drag(x1: int, y1: int, x2: int, y2: int, button: str = "left") -> Any:
        """(x1,y1) 에서 버튼을 누른 채 (x2,y2) 까지 드래그한다. 창 이동, 선택, 슬라이더 조작에 쓴다."""
        try:
            ax, ay = S.to_real(x1, y1)
            bx, by = S.to_real(x2, y2)
            S.pg.moveTo(ax, ay, duration=0.3, tween=S.pg.easeInOutQuad)
            S.pg.dragTo(bx, by, duration=random.uniform(0.5, 0.9), button=button, tween=S.pg.easeInOutQuad)
            return _after(f"({x1},{y1}) -> ({x2},{y2}) 드래그 완료.")
        except Exception as e:
            return f"mouse_drag 오류: {type(e).__name__}: {e}"

    @tool
    def mouse_scroll(amount: int, x: Optional[int] = None, y: Optional[int] = None) -> Any:
        """마우스 휠 스크롤. amount>0 위로, amount<0 아래로 (보통 3~10). x,y 를 주면 그 위치에서 스크롤한다."""
        try:
            if x is not None and y is not None:
                rx, ry = S.to_real(x, y)
                S.pg.moveTo(rx, ry, duration=0.2)
            S.pg.scroll(int(amount) * 100)
            return _after(f"스크롤 {amount} 완료.", 0.4)
        except Exception as e:
            return f"mouse_scroll 오류: {type(e).__name__}: {e}"

    @tool
    def keyboard_type(text: str, press_enter: bool = False) -> Any:
        """현재 포커스된 곳에 글자를 입력한다(한글/영어/이모지 모두 가능, 클립보드 붙여넣기 방식).
        입력 전에 mouse_click 으로 입력창을 먼저 클릭해 포커스를 맞춘다. press_enter=True 면 입력 후 Enter."""
        try:
            _paste_text(S, text)
            if press_enter:
                time.sleep(0.1)
                S.pg.press("enter")
            return _after(f"'{text[:40]}' 입력 완료" + (" 후 Enter" if press_enter else "") + ".", 0.5)
        except Exception as e:
            return f"keyboard_type 오류: {type(e).__name__}: {e}"

    @tool
    def keyboard_press(keys: str) -> Any:
        """키 또는 단축키를 누른다. 예: 'enter', 'esc', 'tab', 'backspace', 'f5', 'pagedown',
        단축키는 '+' 로 연결: 'ctrl+c', 'ctrl+v', 'ctrl+a', 'ctrl+shift+t', 'alt+tab', 'alt+f4', 'win+d', 'win+r'.
        쉼표로 여러 개를 순서대로: 'ctrl+l, enter'."""
        try:
            for combo in [c.strip() for c in keys.split(",") if c.strip()]:
                parts = [_norm_key(k) for k in combo.split("+") if k.strip()]
                if len(parts) == 1:
                    S.pg.press(parts[0])
                else:
                    S.pg.hotkey(*parts)
                time.sleep(0.12)
            return _after(f"키 입력 완료: {keys}", 0.6)
        except Exception as e:
            return f"keyboard_press 오류: {type(e).__name__}: {e}"

    @tool
    def wait_seconds(seconds: float = 1.0) -> str:
        """화면이 바뀌길 기다린다 (최대 10초). 프로그램 실행/페이지 로딩 후에 사용."""
        time.sleep(max(0.0, min(float(seconds), 10.0)))
        return f"{seconds}초 기다렸습니다."

    return [screen_capture, mouse_move, mouse_click, mouse_drag, mouse_scroll,
            keyboard_type, keyboard_press, wait_seconds]


_KEY_ALIASES = {"win": "win", "windows": "win", "cmd": "win", "super": "win", "control": "ctrl", "return": "enter",
                "escape": "esc", "del": "delete", "pgup": "pageup", "pgdn": "pagedown", "space": "space",
                "spacebar": "space", "option": "alt", "arrowup": "up", "arrowdown": "down", "arrowleft": "left",
                "arrowright": "right"}


def _norm_key(k: str) -> str:
    k = k.strip().lower()
    return _KEY_ALIASES.get(k, k)


def _paste_text(S: ScreenControl, text: str):
    """한글/유니코드 안전 입력: 클립보드에 넣고 Ctrl+V. 이후 원래 클립보드 복원."""
    old = None
    try:
        import pyperclip
        try:
            old = pyperclip.paste()
        except Exception:
            old = None
        pyperclip.copy(text)
        time.sleep(0.08)
        S.pg.hotkey("ctrl", "v")
        time.sleep(0.15)
        if old is not None:
            try:
                pyperclip.copy(old)
            except Exception:
                pass
    except Exception:
        # pyperclip 불가 시 ASCII 만 직접 타이핑
        S.pg.write(text, interval=0.02)


# =========================================================== 프로세스 관리 (psutil)
_PROTECTED = {
    "system", "system idle process", "registry", "smss.exe", "csrss.exe", "wininit.exe", "winlogon.exe",
    "services.exe", "lsass.exe", "svchost.exe", "dwm.exe", "explorer.exe", "fontdrvhost.exe", "memory compression",
    "init", "systemd", "kthreadd", "launchd", "xorg", "wineserver", "wineboot.exe",
}


def _fmt_mb(b) -> str:
    return f"{(b or 0) / 1048576:.0f}MB"


def build_process_tools() -> List[BaseTool]:
    import psutil

    me = os.getpid()
    family = {me} | {p.pid for p in psutil.Process(me).parents()}   # 자기 자신과 상위 프로세스는 보호

    def _row(p: "psutil.Process", cpu: Optional[float] = None) -> str:
        try:
            with p.oneshot():
                return (f"PID {p.pid:>6} | {p.name()[:28]:<28} | CPU {(cpu if cpu is not None else 0):>5.1f}% "
                        f"| 메모리 {_fmt_mb(p.memory_info().rss):>7} | {p.status()}")
        except (psutil.NoSuchProcess, psutil.AccessDenied):
            return ""

    @tool
    def process_list(name_filter: str = "", sort_by: str = "memory", limit: int = 25) -> str:
        """실행 중인 프로세스 목록. name_filter 에 이름 일부를 주면 검색한다(예: 'chrome', 'notepad').
        sort_by='memory'|'cpu'|'name'|'pid', limit=최대 개수(1~60). PID, 이름, CPU, 메모리를 보여준다."""
        try:
            procs = []
            for p in psutil.process_iter(["pid", "name"]):
                p.cpu_percent(None)
                procs.append(p)
            time.sleep(0.4)   # CPU 사용률 측정 구간
            rows = []
            f = (name_filter or "").lower().strip()
            for p in procs:
                try:
                    nm = p.info.get("name") or ""
                    if f and f not in nm.lower():
                        continue
                    rows.append((p, p.cpu_percent(None), p.memory_info().rss, nm))
                except (psutil.NoSuchProcess, psutil.AccessDenied):
                    continue
            key = {"cpu": lambda r: -r[1], "name": lambda r: r[3].lower(), "pid": lambda r: r[0].pid}.get(
                sort_by, lambda r: -r[2])
            rows.sort(key=key)
            limit = max(1, min(int(limit), 60))
            lines = [f"프로세스 {len(rows)}개 중 상위 {min(limit, len(rows))}개 (정렬: {sort_by})"]
            lines += [x for x in (_row(p, c) for p, c, _, _ in rows[:limit]) if x]
            return "\n".join(lines)
        except Exception as e:
            return f"process_list 오류: {type(e).__name__}: {e}"

    @tool
    def process_info(pid: int) -> str:
        """프로세스 상세 정보: 실행 경로, 명령줄, 시작 시각, 사용자, 스레드 수, 부모/자식 프로세스, 네트워크 연결 수."""
        try:
            p = psutil.Process(int(pid))
            with p.oneshot():
                info = {
                    "이름": p.name(), "PID": p.pid, "상태": p.status(),
                    "경로": _safe(lambda: p.exe()), "명령줄": " ".join(_safe(lambda: p.cmdline(), [])[:12])[:300],
                    "시작": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(p.create_time())),
                    "사용자": _safe(lambda: p.username()), "스레드": _safe(lambda: p.num_threads()),
                    "메모리": _fmt_mb(p.memory_info().rss), "CPU": f"{p.cpu_percent(0.3):.1f}%",
                    "부모": _safe(lambda: f"{p.parent().name()}({p.ppid()})"),
                    "자식": [f"{c.name()}({c.pid})" for c in _safe(lambda: p.children(), [])[:10]],
                    "연결수": len(_safe(lambda: p.net_connections(), [])) if hasattr(p, "net_connections") else "?",
                    "보호됨": "예(종료 불가)" if (pid in family or p.name().lower() in _PROTECTED) else "아니오",
                }
            return "\n".join(f"{k}: {v}" for k, v in info.items())
        except psutil.NoSuchProcess:
            return f"PID {pid} 프로세스가 없습니다."
        except Exception as e:
            return f"process_info 오류: {type(e).__name__}: {e}"

    @tool
    def process_kill(pid: int, force: bool = False, kill_tree: bool = False) -> str:
        """프로세스를 종료한다. force=False 는 정상 종료 요청(권장), True 는 강제 종료.
        kill_tree=True 는 자식 프로세스까지 종료. 시스템 핵심 프로세스와 이 프로그램 자신은 종료되지 않는다.
        되돌릴 수 없으니 반드시 사용자에게 먼저 확인받고 호출한다."""
        try:
            pid = int(pid)
            p = psutil.Process(pid)
            nm = p.name()
            if pid in family or nm.lower() in _PROTECTED or pid <= 4:
                return f"거부: '{nm}'(PID {pid}) 는 보호된 프로세스라 종료할 수 없습니다."
            targets = [p] + (p.children(recursive=True) if kill_tree else [])
            for t in reversed(targets):
                try:
                    t.kill() if force else t.terminate()
                except psutil.NoSuchProcess:
                    pass
            gone, alive = psutil.wait_procs(targets, timeout=4)
            if alive and not force:
                return f"'{nm}'(PID {pid}) 가 아직 살아 있습니다. force=True 로 강제 종료할 수 있습니다."
            for t in alive:
                try:
                    t.kill()
                except psutil.NoSuchProcess:
                    pass
            return f"'{nm}'(PID {pid}) 종료 완료" + (f" (자식 {len(targets) - 1}개 포함)" if kill_tree else "") + "."
        except psutil.NoSuchProcess:
            return f"PID {pid} 프로세스가 없습니다."
        except psutil.AccessDenied:
            return f"권한 없음: PID {pid} 는 관리자 권한이 필요합니다."
        except Exception as e:
            return f"process_kill 오류: {type(e).__name__}: {e}"

    @tool
    def process_start(command: str, arguments: str = "", wait_seconds: float = 0.0) -> str:
        """프로그램을 실행한다(백그라운드). command=실행 파일 또는 명령(예: 'notepad', 'calc', 'C:\\\\app\\\\a.exe'),
        arguments=인자 문자열. 쉘 명령(파이프 등)은 지원하지 않는다. 실행된 PID 를 돌려준다."""
        try:
            import shlex
            import subprocess
            argv = [command] + (shlex.split(arguments, posix=(os.name != "nt")) if arguments else [])
            flags = 0
            if os.name == "nt":
                flags = subprocess.CREATE_NEW_PROCESS_GROUP | getattr(subprocess, "DETACHED_PROCESS", 0)
            proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL, creationflags=flags, cwd=str(work_dir()))
            if wait_seconds > 0:
                time.sleep(min(float(wait_seconds), 15))
            alive = proc.poll() is None
            return f"실행함: {' '.join(argv)[:120]} (PID {proc.pid}, {'실행 중' if alive else '이미 종료됨, 코드 ' + str(proc.returncode)})"
        except FileNotFoundError:
            return f"실행 파일을 찾을 수 없습니다: {command}"
        except Exception as e:
            return f"process_start 오류: {type(e).__name__}: {e}"

    @tool
    def system_status() -> str:
        """컴퓨터 전체 상태: CPU, 메모리, 디스크 사용률, 부팅 후 시간, 배터리."""
        try:
            vm, du = psutil.virtual_memory(), psutil.disk_usage(os.path.abspath(os.sep))
            lines = [f"CPU {psutil.cpu_percent(0.4):.0f}% ({psutil.cpu_count()}코어)",
                     f"메모리 {_fmt_mb(vm.used)}/{_fmt_mb(vm.total)} ({vm.percent:.0f}%)",
                     f"디스크 {du.used / 1e9:.0f}GB/{du.total / 1e9:.0f}GB ({du.percent:.0f}%)",
                     f"켜진 지 {(time.time() - psutil.boot_time()) / 3600:.1f}시간"]
            b = _safe(lambda: psutil.sensors_battery())
            if b:
                lines.append(f"배터리 {b.percent:.0f}% ({'충전 중' if b.power_plugged else '방전 중'})")
            return "\n".join(lines)
        except Exception as e:
            return f"system_status 오류: {type(e).__name__}: {e}"

    return [process_list, process_info, process_kill, process_start, system_status]


def _safe(fn, default="?"):
    try:
        return fn()
    except Exception:
        return default


# =========================================================== 멀티미디어 읽기 (이미지/영상/오디오 -> Gemini 멀티모달)
_IMG_EXT = {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif", ".tif", ".tiff", ".heic"}
_AUD_EXT = {".mp3", ".wav", ".m4a", ".aac", ".ogg", ".oga", ".flac", ".opus", ".wma", ".amr"}
_VID_EXT = {".mp4", ".mov", ".avi", ".mkv", ".webm", ".wmv", ".flv", ".m4v", ".mpeg", ".mpg", ".3gp"}
_MAX_BYTES_PER_MEDIA = 14 * 1024 * 1024   # 인라인 전송 한도 여유


def _resolve_media_path(path: str) -> Path:
    """절대경로 그대로, 상대경로면 workspace 기준. 따옴표/file:// 정리."""
    path = path.strip().strip('"').strip("'")
    if path.startswith("file://"):
        path = unquote(urlparse(path).path)
        if os.name == "nt" and re.match(r"^/[A-Za-z]:", path):
            path = path[1:]
    pth = Path(os.path.expandvars(os.path.expanduser(path)))
    if not pth.is_absolute():
        pth = work_dir() / pth
    return pth


def _ffmpeg() -> str:
    import imageio_ffmpeg
    return imageio_ffmpeg.get_ffmpeg_exe()


def _run_ffmpeg(args: List[str], timeout: int = 120) -> bytes:
    import subprocess
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0) if os.name == "nt" else 0
    r = subprocess.run([_ffmpeg(), "-hide_banner", "-loglevel", "error", *args], capture_output=True,
                       timeout=timeout, creationflags=flags)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.decode("utf-8", "ignore")[:300] or "ffmpeg 실패")
    return r.stdout


def _probe_duration(path: Path) -> float:
    import subprocess
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0) if os.name == "nt" else 0
    r = subprocess.run([_ffmpeg(), "-hide_banner", "-i", str(path)], capture_output=True, timeout=60, creationflags=flags)
    m = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)", r.stderr.decode("utf-8", "ignore"))
    return int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3)) if m else 0.0


def _image_block(img_bytes: bytes, max_side: int = 1568, quality: int = 85) -> Dict[str, Any]:
    from PIL import Image, ImageOps
    im = Image.open(io.BytesIO(img_bytes))
    im = ImageOps.exif_transpose(im)
    if getattr(im, "is_animated", False):
        im.seek(0)
    if im.mode in ("RGBA", "LA", "P"):
        bg = Image.new("RGB", im.size, (255, 255, 255))
        im = im.convert("RGBA")
        bg.paste(im, mask=im.split()[-1])
        im = bg
    else:
        im = im.convert("RGB")
    w, h = im.size
    if max(w, h) > max_side:
        k = max_side / max(w, h)
        im = im.resize((int(w * k), int(h * k)), Image.LANCZOS)
    buf = io.BytesIO()
    im.save(buf, "JPEG", quality=quality)
    return {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + base64.b64encode(buf.getvalue()).decode()}}


def _audio_blocks(path: Path, start: float, max_seconds: float) -> tuple[List[Dict[str, Any]], str]:
    """오디오를 16kHz 모노 MP3/WAV 로 바꿔 인라인(data URI) 전달."""
    dur = _probe_duration(path)
    start = max(0.0, float(start or 0))
    take = max(1.0, min(float(max_seconds or 300), 600.0))   # 최대 10분
    args = ["-ss", str(start), "-t", str(take), "-i", str(path), "-vn", "-ac", "1", "-ar", "16000",
            "-c:a", "libmp3lame", "-b:a", "48k", "-f", "mp3", "-"]
    try:
        data = _run_ffmpeg(args)
        mime = "audio/mp3"
    except Exception:
        data = _run_ffmpeg(["-ss", str(start), "-t", str(take), "-i", str(path), "-vn", "-ac", "1", "-ar", "16000",
                            "-f", "wav", "-"])
        mime = "audio/wav"
    if not data:
        raise RuntimeError("오디오 트랙이 없습니다.")
    if len(data) > _MAX_BYTES_PER_MEDIA:
        raise RuntimeError(f"오디오가 너무 큽니다({len(data) // 1048576}MB). max_seconds 를 줄이세요.")
    got = min(take, max(0.0, dur - start)) if dur else take
    note = f"오디오 {start:.0f}초부터 {got:.0f}초 분량 (전체 {dur:.0f}초)"
    # 이 서버는 오디오를 audio_url(data URI)로 받는다(OpenAI 의 input_audio 형식은 처리하지 않는다).
    return [{"type": "audio_url", "audio_url": {"url": f"data:{mime};base64," + base64.b64encode(data).decode()}}], note


def _video_blocks(path: Path, max_frames: int, with_audio: bool, start: float, max_seconds: float
                  ) -> tuple[List[Dict[str, Any]], str]:
    """영상: 균등 간격 프레임(JPEG) 여러 장 + 오디오 트랙(선택)."""
    dur = _probe_duration(path)
    start = max(0.0, float(start or 0))
    span = (dur - start) if dur else float(max_seconds or 60)
    span = max(1.0, min(span, float(max_seconds or 120)))
    n = max(2, min(int(max_frames or 8), 16))
    blocks: List[Dict[str, Any]] = []
    for i in range(n):
        t = start + span * (i + 0.5) / n
        try:
            jpg = _run_ffmpeg(["-ss", f"{t:.2f}", "-i", str(path), "-frames:v", "1", "-f", "image2pipe",
                               "-vcodec", "mjpeg", "-q:v", "3", "-"])
        except Exception:
            continue
        if jpg:
            blocks.append({"type": "text", "text": f"[프레임 {len(blocks) + 1}/{n} @ {t:.1f}초]"})
            blocks.append(_image_block(jpg, max_side=1024, quality=80))
    if not any(b["type"] == "image_url" for b in blocks):
        raise RuntimeError("프레임을 추출하지 못했습니다(코덱 미지원).")
    note = f"영상 {dur:.0f}초 중 {start:.0f}~{start + span:.0f}초 구간에서 프레임 {n}장"
    if with_audio:
        try:
            ab, an = _audio_blocks(path, start, min(span, 300))
            blocks += ab
            note += " + 소리 트랙"
        except Exception as e:
            note += f" (소리 없음/추출 실패: {str(e)[:60]})"
    return blocks, note


def build_media_tools() -> List[BaseTool]:
    @tool
    def media_read(path: str, kind: str = "auto", max_frames: int = 8, start_seconds: float = 0.0,
                   max_seconds: float = 120.0, with_audio: bool = True) -> Any:
        """이미지, 영상, 오디오 파일을 직접 보고/듣고 이해한다(멀티모달). path=파일 경로(절대경로 또는 workspace 기준).
        - 이미지(jpg/png/webp/gif/bmp...): 그대로 본다.
        - 영상(mp4/mov/avi/mkv/webm...): 균등 간격 프레임 max_frames(2~16)장 + 소리를 함께 본다.
          start_seconds/max_seconds 로 구간을 지정해 긴 영상은 나눠 본다.
        - 오디오(mp3/wav/m4a/flac/ogg...): 소리를 직접 듣는다(음성 내용, 음악, 소리 종류 파악). 한 번에 최대 10분.
        kind='auto'|'image'|'video'|'audio'. 확장자로 자동 판별한다."""
        try:
            pth = _resolve_media_path(path)
            if not pth.exists():
                return f"파일이 없습니다: {pth}"
            ext = pth.suffix.lower()
            k = kind if kind in ("image", "video", "audio") else (
                "image" if ext in _IMG_EXT else "audio" if ext in _AUD_EXT else "video" if ext in _VID_EXT else "")
            if not k:
                return f"지원하지 않는 형식입니다: {ext} (이미지/영상/오디오만 가능)"
            size_mb = pth.stat().st_size / 1048576
            if k == "image":
                blocks, note = [_image_block(pth.read_bytes())], "이미지"
            elif k == "audio":
                blocks, note = _audio_blocks(pth, start_seconds, max_seconds)
            else:
                blocks, note = _video_blocks(pth, max_frames, with_audio, start_seconds, max_seconds)
            return [{"type": "text", "text": f"'{pth.name}' ({size_mb:.1f}MB) {note}를 전달합니다. 내용을 직접 보고/듣고 답하세요."}] + blocks
        except Exception as e:
            return f"media_read 오류: {type(e).__name__}: {str(e)[:300]}"

    @tool
    def media_info(path: str) -> str:
        """미디어 파일 정보(종류, 크기, 길이, 해상도)만 빠르게 확인한다. 긴 영상/오디오를 나눠 볼 계획을 세울 때 사용."""
        try:
            pth = _resolve_media_path(path)
            if not pth.exists():
                return f"파일이 없습니다: {pth}"
            ext = pth.suffix.lower()
            kind = "이미지" if ext in _IMG_EXT else "오디오" if ext in _AUD_EXT else "영상" if ext in _VID_EXT else "알 수 없음"
            out = [f"파일: {pth}", f"종류: {kind}", f"크기: {pth.stat().st_size / 1048576:.2f}MB"]
            if kind == "이미지":
                from PIL import Image
                with Image.open(pth) as im:
                    out.append(f"해상도: {im.size[0]}x{im.size[1]}")
            elif kind in ("오디오", "영상"):
                out.append(f"길이: {_probe_duration(pth):.1f}초")
            return "\n".join(out)
        except Exception as e:
            return f"media_info 오류: {type(e).__name__}: {e}"

    return [media_read, media_info]


# =========================================================== Playwright 브라우저 (headless=False)
def _setup_bundled_browser():
    """exe 에 포함된 Chromium(ms-playwright)을 쓰도록 경로를 지정한다."""
    if getattr(sys, "frozen", False):
        root = Path(getattr(sys, "_MEIPASS", Path(sys.executable).parent))
        cand = root / "ms-playwright"
        if cand.exists():
            os.environ["PLAYWRIGHT_BROWSERS_PATH"] = str(cand)
            os.environ["PLAYWRIGHT_SKIP_BROWSER_GC"] = "1"



class _BrowserRuntime:
    """PlayWrightBrowserToolkit 은 비동기 전용이라, 전용 이벤트 루프 스레드에서 돌리고
    동기 StructuredTool 로 감싸 에이전트(동기)에서 호출한다."""

    def __init__(self):
        _setup_bundled_browser()
        self.loop: Optional[asyncio.AbstractEventLoop] = None
        self.thread: Optional[threading.Thread] = None
        self.tools: List[BaseTool] = []
        self.error: Optional[str] = None
        self._ready = threading.Event()

    def start(self):
        if self.thread:
            return
        self.thread = threading.Thread(target=self._run, daemon=True, name="playwright-loop")
        self.thread.start()
        self._ready.wait(timeout=120)

    def _run(self):
        if sys.platform == "win32":
            asyncio.set_event_loop_policy(asyncio.WindowsProactorEventLoopPolicy())
        self.loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self.loop)
        try:
            self.loop.run_until_complete(self._init())
        except Exception as e:
            self.error = f"{type(e).__name__}: {e}"
        finally:
            self._ready.set()
        self.loop.run_forever()

    async def _init(self):
        from langchain_community.agent_toolkits import PlayWrightBrowserToolkit
        from playwright.async_api import async_playwright
        # headless=False: 사용자가 보는 실제 브라우저 창이 뜬다
        self.pw = await async_playwright().start()
        launch = {"headless": False, "args": ["--start-maximized", "--disable-blink-features=AutomationControlled"]}
        try:
            browser = await self.pw.chromium.launch(**launch)
        except Exception:
            # 번들에 chromium 이 없으면 PC 에 설치된 Edge/Chrome 을 사용한다
            last = None
            for ch in ("msedge", "chrome"):
                try:
                    browser = await self.pw.chromium.launch(channel=ch, **launch)
                    break
                except Exception as e:
                    last = e
            else:
                raise last
        self.async_tools = PlayWrightBrowserToolkit.from_browser(async_browser=browser).get_tools()
        for t in self.async_tools:          # 기본 1초 타임아웃은 실제 웹페이지에서 너무 짧다
            if hasattr(t, "playwright_timeout"):
                t.playwright_timeout = 8000.0
            # 최신 Playwright 는 'visible=1' 을 'visible=False' 로 해석해 클릭이 항상 실패한다 -> 끈다
            if hasattr(t, "visible_only"):
                t.visible_only = False

    def call(self, tool_obj: BaseTool, args: dict, timeout: float = 90.0) -> str:
        if self.error or not self.loop:
            return f"브라우저를 시작하지 못했습니다: {self.error}"
        fut = asyncio.run_coroutine_threadsafe(tool_obj.ainvoke(args), self.loop)
        try:
            return str(fut.result(timeout=timeout))
        except Exception as e:
            fut.cancel()
            return f"브라우저 도구 오류: {type(e).__name__}: {str(e)[:300]}"


_BROWSER = _BrowserRuntime()


def build_browser_tools() -> List[BaseTool]:
    """브라우저는 첫 사용 때 지연 기동한다(앱 시작을 느리게 하지 않기 위해).
    LangChain 도구 이름/설명/스키마는 그대로 유지하고 실행만 동기 래핑한다."""
    # 스키마/이름은 브라우저 없이도 얻을 수 있다 (도구 클래스를 검증 없이 생성)
    from langchain_community.tools.playwright import (
        ClickTool, CurrentWebPageTool, ExtractHyperlinksTool, ExtractTextTool,
        GetElementsTool, NavigateBackTool, NavigateTool)
    proto: List[BaseTool] = []
    for cls in (ClickTool, NavigateTool, NavigateBackTool, ExtractTextTool,
                ExtractHyperlinksTool, GetElementsTool, CurrentWebPageTool):
        proto.append(cls.model_construct(name=cls.model_fields["name"].default,
                                         description=cls.model_fields["description"].default,
                                         args_schema=cls.model_fields["args_schema"].default))
    wrapped: List[BaseTool] = []

    def make(pt: BaseTool) -> BaseTool:
        def run(**kwargs) -> str:
            _BROWSER.start()
            real = next((t for t in getattr(_BROWSER, "async_tools", []) if t.name == pt.name), None)
            if real is None:
                return f"브라우저를 시작하지 못했습니다: {_BROWSER.error}"
            return _BROWSER.call(real, kwargs)
        return StructuredTool.from_function(func=run, name=pt.name, description=pt.description + " (실제 브라우저 창이 열립니다)",
                                            args_schema=pt.args_schema)

    for pt in proto:
        wrapped.append(make(pt))
    return wrapped


# =========================================================== 조립
def build_extra_tools(enable: Optional[Dict[str, bool]] = None) -> tuple[List[BaseTool], Dict[str, str]]:
    """(도구 리스트, {도구그룹: 실패사유}) 를 돌려준다. 한 그룹이 실패해도 나머지는 계속 쓴다."""
    en = {"files": True, "python": True, "browser": True, "wikipedia": True,
          "duckduckgo": True, "google": True, "screen": True,
          "process": True, "media": True, "arxiv": True}
    if enable:
        en.update(enable)
    tools: List[BaseTool] = []
    errors: Dict[str, str] = {}

    def add(group: str, fn):
        if not en.get(group):
            return
        try:
            tools.extend(fn())
        except Exception as e:
            errors[group] = f"{type(e).__name__}: {str(e)[:160]}"

    def files():
        from langchain_community.agent_toolkits import FileManagementToolkit
        return FileManagementToolkit(root_dir=str(work_dir())).get_tools()

    def python():
        from langchain_experimental.tools import PythonREPLTool
        t = PythonREPLTool()
        t.description = ("파이썬 코드를 실행한다(계산, 데이터 처리, 파일 생성 등). 결과는 반드시 print() 로 출력해야 보인다. "
                         "상태는 호출 사이에 유지되지 않는다. 입력: 실행할 파이썬 코드.")
        return [t]

    def wiki():
        from langchain_community.tools import WikipediaQueryRun
        from langchain_community.utilities import WikipediaAPIWrapper
        import wikipedia as _wp
        import wikipedia.wikipedia as _wpm

        # wikipedia 라이브러리는 http:// 로 호출한다(많은 네트워크에서 80포트가 막힘) -> https 로 강제
        def _https_request(params):
            global_headers = {"User-Agent": "AvatarChat/1.0 (https://github.com; desktop assistant)"}
            params = dict(params)
            params["format"] = "json"
            params.setdefault("action", "query")
            import requests as _rq
            r = _rq.get(_wpm.API_URL.replace("http://", "https://"), params=params, headers=global_headers, timeout=15)
            r.raise_for_status()
            return r.json()

        _wpm._wiki_request = _https_request
        _wp.set_lang("ko")

        class _SafeWiki(WikipediaQueryRun):
            def _run(self, query: str, run_manager=None) -> str:      # 장애 시에도 예외 대신 문자열
                try:
                    return super()._run(query, run_manager)
                except Exception as e:
                    return f"위키백과 조회 실패({type(e).__name__}). google_search 를 써 보세요."

        return [_SafeWiki(api_wrapper=WikipediaAPIWrapper(lang="ko", top_k_results=2, doc_content_chars_max=2500))]

    def ddg():
        return [duckduckgo_search_tool]

    def arxiv_tool():
        from langchain_community.tools import ArxivQueryRun
        from langchain_community.utilities import ArxivAPIWrapper

        class _SafeArxiv(ArxivQueryRun):
            def _run(self, query: str, run_manager=None) -> str:      # 장애 시에도 예외 대신 문자열
                try:
                    return super()._run(query, run_manager)
                except Exception as e:
                    return f"arXiv 조회 실패({type(e).__name__}). 잠시 후 다시 시도하거나 google_search 를 쓰세요."

        t = _SafeArxiv(api_wrapper=ArxivAPIWrapper(top_k_results=3, doc_content_chars_max=1800,
                                                    load_max_docs=3, load_all_available_meta=False))
        t.description = ("arXiv 논문 검색(물리/수학/컴퓨터과학/AI/통계/생물/금융 등 학술 논문). 입력: 영어 검색어 또는 "
                         "논문 ID(예: '2005.14165'). 제목, 저자, 발행일, 초록을 돌려준다. 한국어 질문은 영어 키워드로 바꿔서 검색한다.")
        return [t]

    add("files", files)
    add("python", python)
    add("browser", build_browser_tools)
    add("wikipedia", wiki)
    add("duckduckgo", ddg)
    add("arxiv", arxiv_tool)
    add("google", lambda: [google_search])
    add("screen", build_screen_tools)
    add("process", build_process_tools)
    add("media", build_media_tools)
    return tools, errors
