"""추가 도구: 업로드 파일 읽기, 계산/변환, 날짜, 날씨, 웹페이지, 번역, 텍스트/인코딩 등.

모두 API 키 없이 동작한다. 각 도구는 실패해도 예외 대신 '오류: ...' 문자열을 돌려줘 AI 가 스스로 대응하게 한다.
"""
from __future__ import annotations

import ast
import base64
import datetime as _dt
import hashlib
import json
import math
import operator
import random
import re
import urllib.parse
from pathlib import Path
from typing import Any, Callable, List, Optional

from langchain_core.tools import BaseTool, tool

from file_reader import human_size, kind_of, read_archive_member, read_file_any

UA = {"User-Agent": "Mozilla/5.0 (AvatarChat/1.0)"}


# =================================================================== 업로드 파일 도구
def build_upload_tools(files_dir_provider: Callable[[], Path]) -> List[BaseTool]:
    """files_dir_provider: 지금 대화의 업로드 폴더를 돌려주는 함수(대화를 바꿔도 항상 현재 대화 기준)."""

    def _find(name: str) -> Optional[Path]:
        """업로드 폴더 '안'의 파일만 찾는다. '..' 이나 절대경로로 폴더 밖 파일을 읽지 못하게 실제 경로를 검증한다."""
        d = files_dir_provider()
        if not d.is_dir() or not name:
            return None
        root = d.resolve()

        def inside(p: Path) -> bool:
            try:
                rp = p.resolve()
                return rp.is_file() and (root == rp.parent or root in rp.parents)
            except Exception:
                return False

        base = Path(name).name                      # 경로 부분은 버리고 파일 이름만 쓴다
        if base in ("", ".", ".."):
            return None
        cand = d / base
        if inside(cand):
            return cand
        low = base.lower()
        for f in d.iterdir():                        # 대소문자 무시 / 부분 일치(폴더 안에서만)
            if inside(f) and (f.name.lower() == low or low in f.name.lower()):
                return f
        return None

    @tool
    def list_uploaded_files() -> str:
        """이 대화에 사용자가 올린 파일 목록(이름, 종류, 크기)을 보여 준다."""
        d = files_dir_provider()
        fs = sorted(f for f in d.iterdir() if f.is_file()) if d.is_dir() else []
        if not fs:
            return "이 대화에 올린 파일이 없어요."
        return "\n".join(f"{f.name}  [{kind_of(f.name)}, {human_size(f.stat().st_size)}]" for f in fs)

    @tool
    def read_uploaded_file(name: str, start: int = 0, length: int = 12000) -> str:
        """사용자가 올린 파일의 내용을 글자로 읽는다. PDF, Word(docx), Excel(xlsx/xls), PowerPoint(pptx), HWP/HWPX(한글),
        CSV, JSON, HTML, XML, RTF, ODT, EPUB, ZIP 목록, SQLite DB, Jupyter(ipynb), 소스코드와 텍스트 등 거의 모든 형식을 읽는다.
        name=파일 이름(list_uploaded_files 로 확인). 긴 파일은 start(시작 글자 위치)와 length(최대 30000)로 나눠 읽는다.
        이미지/영상/오디오는 이 도구가 아니라 media_read 로 직접 보고 듣는다."""
        p = _find(name)
        if not p:
            return f"오류: '{name}' 파일을 찾지 못했어요. list_uploaded_files 로 이름을 확인하세요."
        return read_file_any(str(p), start, length)[0]

    @tool
    def read_uploaded_zip_member(name: str, member: str) -> str:
        """올린 ZIP 파일 안의 파일 하나를 읽는다. name=ZIP 파일 이름, member=ZIP 안의 파일 경로(또는 끝부분)."""
        p = _find(name)
        if not p:
            return f"오류: '{name}' 파일을 찾지 못했어요."
        return read_archive_member(str(p), member)

    return [list_uploaded_files, read_uploaded_file, read_uploaded_zip_member]


# =================================================================== 계산기 (안전한 식 평가)
_OPS = {ast.Add: operator.add, ast.Sub: operator.sub, ast.Mult: operator.mul, ast.Div: operator.truediv,
        ast.FloorDiv: operator.floordiv, ast.Mod: operator.mod, ast.Pow: operator.pow,
        ast.USub: operator.neg, ast.UAdd: operator.pos}
_FUNCS = {n: getattr(math, n) for n in ("sqrt", "sin", "cos", "tan", "asin", "acos", "atan", "log", "log10", "log2", "exp",
                                          "floor", "ceil", "factorial", "gcd", "radians", "degrees", "fabs", "comb", "perm")}
def _sum_args(*a):
    """sum(1,2,3) 처럼 값을 여러 개 받는다(파이썬 내장 sum 은 리스트 하나만 받아 '3 given' 오류가 났다). sum([1,2,3]) 도 된다."""
    if len(a) == 1 and isinstance(a[0], (list, tuple)):
        a = tuple(a[0])
    return sum(a)


_FUNCS.update({"abs": abs, "round": round, "min": min, "max": max, "sum": _sum_args})
_CONSTS = {"pi": math.pi, "e": math.e, "tau": math.tau}


def _eval(node):
    if isinstance(node, ast.Expression):
        return _eval(node.body)
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return node.value
    if isinstance(node, ast.Name) and node.id in _CONSTS:
        return _CONSTS[node.id]
    if isinstance(node, ast.BinOp) and type(node.op) in _OPS:
        l, r = _eval(node.left), _eval(node.right)
        if isinstance(node.op, ast.Pow) and (abs(r) > 1000 or abs(l) > 1e12):
            raise ValueError("거듭제곱이 너무 커요")
        return _OPS[type(node.op)](l, r)
    if isinstance(node, ast.UnaryOp) and type(node.op) in _OPS:
        return _OPS[type(node.op)](_eval(node.operand))
    if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id in _FUNCS and not node.keywords:
        return _FUNCS[node.func.id](*[_eval(a) for a in node.args])
    if isinstance(node, (ast.List, ast.Tuple)):
        return [_eval(x) for x in node.elts]
    raise ValueError("지원하지 않는 식이에요")


def safe_calc(expr: str):
    e = expr.replace("^", "**").replace("×", "*").replace("÷", "/").replace(",", "") if not re.search(r"\b(min|max|sum|comb|perm|gcd|round)\(", expr) \
        else expr.replace("^", "**").replace("×", "*").replace("÷", "/")
    if len(e) > 300:
        raise ValueError("식이 너무 길어요")
    return _eval(ast.parse(e.strip(), mode="eval"))


# =================================================================== 단위 변환
_LEN = {"m": 1.0, "km": 1000.0, "cm": 0.01, "mm": 0.001, "inch": 0.0254, "in": 0.0254, "ft": 0.3048, "yd": 0.9144, "mile": 1609.344, "mi": 1609.344}
_MASS = {"kg": 1.0, "g": 0.001, "mg": 1e-6, "t": 1000.0, "lb": 0.45359237, "oz": 0.028349523125}
_VOL = {"l": 1.0, "ml": 0.001, "gal": 3.785411784, "cup": 0.2365882365, "floz": 0.0295735296}
_DATA = {"b": 1.0, "kb": 1024.0, "mb": 1024.0 ** 2, "gb": 1024.0 ** 3, "tb": 1024.0 ** 4}
_TIME = {"s": 1.0, "sec": 1.0, "min": 60.0, "h": 3600.0, "hr": 3600.0, "day": 86400.0, "week": 604800.0}
_ALIAS = {"미터": "m", "킬로미터": "km", "센티미터": "cm", "밀리미터": "mm", "인치": "inch", "피트": "ft", "마일": "mile", "야드": "yd",
          "킬로그램": "kg", "그램": "g", "톤": "t", "파운드": "lb", "온스": "oz", "리터": "l", "밀리리터": "ml", "갤런": "gal",
          "초": "s", "분": "min", "시간": "h", "일": "day", "주": "week", "섭씨": "c", "화씨": "f", "켈빈": "k",
          "°c": "c", "°f": "f", "celsius": "c", "fahrenheit": "f", "kelvin": "k", "km/h": "kmh", "mph": "mph", "m/s": "ms", "kph": "kmh"}


def convert_units(value: float, frm: str, to: str) -> str:
    f = _ALIAS.get(frm.strip().lower(), frm.strip().lower())
    t = _ALIAS.get(to.strip().lower(), to.strip().lower())
    if f in ("c", "f", "k") and t in ("c", "f", "k"):
        c = value if f == "c" else (value - 32) * 5 / 9 if f == "f" else value - 273.15
        r = c if t == "c" else c * 9 / 5 + 32 if t == "f" else c + 273.15
        return f"{value:g} {frm} = {r:.4g} {to}"
    speeds = {"kmh": 1 / 3.6, "mph": 0.44704, "ms": 1.0}
    if f in speeds and t in speeds:
        return f"{value:g} {frm} = {value * speeds[f] / speeds[t]:.6g} {to}"
    for table in (_LEN, _MASS, _VOL, _DATA, _TIME):
        if f in table and t in table:
            return f"{value:g} {frm} = {value * table[f] / table[t]:.10g} {to}"
    return f"오류: '{frm}' 에서 '{to}' 로 바꾸는 방법을 몰라요. (길이, 무게, 부피, 온도, 속도, 시간, 데이터 크기를 지원해요)"


# =================================================================== 날씨 (Open-Meteo, 지명은 OSM)
_WMO = {0: "맑음", 1: "대체로 맑음", 2: "구름 조금", 3: "흐림", 45: "안개", 48: "서리 안개", 51: "약한 이슬비", 53: "이슬비", 55: "강한 이슬비",
        61: "약한 비", 63: "비", 65: "강한 비", 66: "약한 어는 비", 67: "강한 어는 비", 71: "약한 눈", 73: "눈", 75: "강한 눈", 77: "싸락눈",
        80: "약한 소나기", 81: "소나기", 82: "강한 소나기", 85: "약한 눈 소나기", 86: "강한 눈 소나기", 95: "천둥번개", 96: "우박 동반 천둥번개", 99: "강한 우박 천둥번개"}


def _geocode(place: str):
    import requests
    try:    # 한글 지명은 Open-Meteo 지오코딩이 못 찾으므로 OSM Nominatim 을 먼저 쓴다
        r = requests.get("https://nominatim.openstreetmap.org/search",
                         params={"q": place, "format": "json", "limit": 1, "accept-language": "ko"}, headers=UA, timeout=12)
        j = r.json()
        if j:
            return float(j[0]["lat"]), float(j[0]["lon"]), j[0]["display_name"].split(",")[0].strip()
    except Exception:
        pass
    r = requests.get("https://geocoding-api.open-meteo.com/v1/search", params={"name": place, "count": 1, "language": "ko"}, timeout=12).json()
    if r.get("results"):
        x = r["results"][0]
        return x["latitude"], x["longitude"], x["name"]
    return None


def weather_report(place: str, days: int = 3) -> str:
    import requests
    g = _geocode(place)
    if not g:
        return f"오류: '{place}' 위치를 찾지 못했어요. 도시 이름을 더 정확히 알려 주세요."
    lat, lon, name = g
    days = max(1, min(int(days or 3), 7))
    w = requests.get("https://api.open-meteo.com/v1/forecast", params={
        "latitude": lat, "longitude": lon, "timezone": "auto", "forecast_days": days,
        "current": "temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code,precipitation",
        "daily": "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"}, timeout=15).json()
    c, d = w["current"], w["daily"]
    out = [f"[{name}] 지금: {_WMO.get(c['weather_code'], '알 수 없음')}, {c['temperature_2m']}°C (체감 {c['apparent_temperature']}°C), "
           f"습도 {c['relative_humidity_2m']}%, 바람 {c['wind_speed_10m']}km/h, 강수 {c['precipitation']}mm"]
    for i, day in enumerate(d["time"]):
        out.append(f"{day}: {_WMO.get(d['weather_code'][i], '?')}, {d['temperature_2m_min'][i]}~{d['temperature_2m_max'][i]}°C, "
                   f"강수확률 {d['precipitation_probability_max'][i]}%")
    return "\n".join(out)


# =================================================================== 웹페이지 본문
def fetch_page_text(url: str, max_chars: int = 8000) -> str:
    import requests
    from bs4 import BeautifulSoup
    if not re.match(r"^https?://", url):
        url = "https://" + url
    r = requests.get(url, headers={**UA, "Accept-Language": "ko,en;q=0.8"}, timeout=20)
    if r.status_code != 200:
        return f"오류: 페이지 응답 {r.status_code}"
    ctype = r.headers.get("content-type", "")
    if "html" not in ctype and "text" not in ctype and "xml" not in ctype:
        return f"오류: 글자로 읽을 수 없는 형식이에요({ctype or '알 수 없음'})."
    r.encoding = r.apparent_encoding if (r.encoding or "").lower() in ("iso-8859-1", "") else r.encoding
    soup = BeautifulSoup(r.text, "lxml")
    for t in soup(["script", "style", "noscript", "nav", "footer", "header", "aside", "form", "iframe"]):
        t.decompose()
    title = soup.title.string.strip() if soup.title and soup.title.string else ""
    main = soup.find("article") or soup.find("main") or soup.body or soup
    text = re.sub(r"\n{3,}", "\n\n", re.sub(r"[ \t]+", " ", main.get_text("\n"))).strip()
    return f"[{title}] {r.url}\n" + text[:max_chars] + ("\n...(잘림)" if len(text) > max_chars else "")


# =================================================================== 번역 (구글 gtx, 키 불필요)
def translate(text: str, to: str = "ko", source: str = "auto") -> str:
    import requests
    if len(text) > 4500:
        return "오류: 한 번에 번역하기엔 글이 너무 길어요(4500자 이하)."
    r = requests.get("https://translate.googleapis.com/translate_a/single",
                     params={"client": "gtx", "sl": source, "tl": to, "dt": "t", "q": text}, headers=UA, timeout=15)
    if r.status_code != 200:
        return f"오류: 번역 서비스 응답 {r.status_code}"
    j = r.json()
    out = "".join(seg[0] for seg in j[0] if seg and seg[0])
    return f"[{j[2]} -> {to}] {out}"


# =================================================================== 도구 조립
def build_more_tools(files_dir_provider: Optional[Callable[[], Path]] = None) -> List[BaseTool]:
    tools: List[BaseTool] = []
    if files_dir_provider:
        tools += build_upload_tools(files_dir_provider)

    @tool
    def calculator(expression: str) -> str:
        """수학 식을 정확히 계산한다. 사칙연산, 거듭제곱(^ 또는 **), 괄호, sqrt/sin/cos/log/factorial/min/max/round 등과 pi, e 를 쓸 수 있다.
        예: '(12.5*8+3)^2', 'sqrt(144)+log10(1000)'. 암산하지 말고 숫자 계산은 이 도구를 써라."""
        try:
            v = safe_calc(expression)
            return f"{expression} = {v:,}" if isinstance(v, int) and abs(v) >= 10000 else f"{expression} = {v}"
        except ZeroDivisionError:
            return "오류: 0으로 나눌 수 없어요."
        except Exception as e:
            return f"오류: {e}"

    @tool
    def unit_convert(value: float, from_unit: str, to_unit: str) -> str:
        """단위를 바꾼다. 길이(m,km,cm,mm,inch,ft,yd,mile), 무게(kg,g,mg,t,lb,oz), 부피(l,ml,gal,cup), 온도(C,F,K, 섭씨/화씨/켈빈),
        속도(km/h,mph,m/s), 시간(s,min,h,day,week), 데이터(B,KB,MB,GB,TB). 한글 단위명(킬로미터, 파운드 등)도 된다."""
        return convert_units(float(value), from_unit, to_unit)

    @tool
    def datetime_info(action: str = "now", date: str = "", days: int = 0, tz: str = "Asia/Seoul", date2: str = "") -> str:
        """날짜·시간을 다룬다. action='now'(지금 시각, tz 시간대), 'weekday'(date 의 요일), 'add'(date 에 days 일 더하거나 뺌),
        'diff'(date 와 date2 사이 일수), 'dday'(오늘부터 date 까지 남은 일수). 날짜는 YYYY-MM-DD. tz 예: Asia/Seoul, UTC, America/New_York."""
        try:
            from zoneinfo import ZoneInfo
            now = _dt.datetime.now(ZoneInfo(tz))
        except Exception:
            now = _dt.datetime.now()
        wd = "월화수목금토일"
        try:
            if action == "now":
                return f"{now:%Y-%m-%d %H:%M:%S} ({wd[now.weekday()]}요일, {tz})"
            d1 = _dt.date.fromisoformat(date) if date else now.date()
            if action == "weekday":
                return f"{d1} 은 {wd[d1.weekday()]}요일이에요."
            if action == "add":
                r = d1 + _dt.timedelta(days=int(days))
                return f"{d1} 에서 {int(days)}일 {'후' if days >= 0 else '전'}은 {r} ({wd[r.weekday()]}요일)이에요."
            if action == "diff":
                d2 = _dt.date.fromisoformat(date2)
                return f"{d1} 와 {d2} 사이는 {abs((d2 - d1).days)}일이에요."
            if action == "dday":
                n = (d1 - now.date()).days
                return f"{d1} 까지 {n}일 남았어요." if n > 0 else (f"{d1} 는 오늘이에요." if n == 0 else f"{d1} 는 {-n}일 지났어요.")
            return "오류: action 은 now, weekday, add, diff, dday 중 하나여야 해요."
        except Exception as e:
            return f"오류: 날짜 형식은 YYYY-MM-DD 여야 해요. ({e})"

    @tool
    def weather(place: str, days: int = 3) -> str:
        """도시의 현재 날씨와 며칠간 예보(최대 7일)를 알려 준다. place 는 한글/영문 지명(예: 서울, 부산, Tokyo). 키 불필요."""
        try:
            return weather_report(place, days)
        except Exception as e:
            return f"오류: 날씨 정보를 가져오지 못했어요({type(e).__name__}). 잠시 뒤 다시 시도하세요."

    @tool
    def fetch_webpage(url: str, max_chars: int = 8000) -> str:
        """웹페이지 주소의 본문 글을 가져온다(광고·메뉴 제거). 검색 결과의 링크를 실제로 읽을 때 쓴다. max_chars 최대 20000."""
        try:
            return fetch_page_text(url, min(int(max_chars or 8000), 20000))
        except Exception as e:
            return f"오류: 페이지를 읽지 못했어요({type(e).__name__}: {str(e)[:100]})"

    @tool
    def translate_text(text: str, to_language: str = "ko", from_language: str = "auto") -> str:
        """글을 번역한다. to_language 는 언어 코드(ko, en, ja, zh-CN, es, fr, de 등). from_language 를 비우면 자동 감지. 키 불필요."""
        try:
            return translate(text, to_language, from_language)
        except Exception as e:
            return f"오류: 번역하지 못했어요({type(e).__name__})."

    @tool
    def text_stats(text: str) -> str:
        """글의 글자 수(공백 포함/제외), 단어 수, 줄 수, 문장 수와 자주 나오는 단어를 센다."""
        words = re.findall(r"[\w가-힣]+", text)
        from collections import Counter
        top = Counter(w.lower() for w in words if len(w) > 1).most_common(8)
        sents = [s for s in re.split(r"[.!?。！？]+\s*|\n+", text) if s.strip()]
        no_space = len(re.sub(r"\s", "", text))          # f-string 밖에서 계산(백슬래시는 f-string 식 안에 못 쓴다)
        lines = text.count("\n") + 1
        tops = ", ".join("%s(%d)" % (w, n) for w, n in top)
        return "글자 %d자(공백 제외 %d자), 단어 %d개, 줄 %d줄, 문장 %d개\n자주 나온 단어: %s" % (
            len(text), no_space, len(words), lines, len(sents), tops)

    @tool
    def random_pick(action: str = "number", minimum: int = 1, maximum: int = 100, options: str = "", count: int = 1) -> str:
        """무작위 선택. action='number'(minimum~maximum 정수 count 개), 'choice'(options 를 쉼표로 나열해 하나 고름), 'dice'(주사위 count 개), 'coin'(동전)."""
        try:
            if action == "choice":
                opts = [o.strip() for o in options.split(",") if o.strip()]
                return random.choice(opts) if opts else "오류: options 에 쉼표로 선택지를 적어 주세요."
            if action == "dice":
                r = [random.randint(1, 6) for _ in range(max(1, min(int(count), 20)))]
                return f"주사위: {r} (합 {sum(r)})"
            if action == "coin":
                return random.choice(["앞면", "뒷면"])
            lo, hi = int(minimum), int(maximum)
            return ", ".join(str(random.randint(lo, hi)) for _ in range(max(1, min(int(count), 50))))
        except Exception as e:
            return f"오류: {e}"

    @tool
    def encode_decode(action: str, text: str) -> str:
        """인코딩·해시 도구. action: base64_encode, base64_decode, url_encode, url_decode, md5, sha1, sha256, json_pretty, json_minify."""
        try:
            b = text.encode("utf-8")
            if action == "base64_encode":
                return base64.b64encode(b).decode()
            if action == "base64_decode":
                return base64.b64decode(text + "=" * (-len(text) % 4)).decode("utf-8", "replace")
            if action == "url_encode":
                return urllib.parse.quote(text, safe="")
            if action == "url_decode":
                return urllib.parse.unquote(text)
            if action in ("md5", "sha1", "sha256"):
                return hashlib.new(action, b).hexdigest()
            if action == "json_pretty":
                return json.dumps(json.loads(text), ensure_ascii=False, indent=2)
            if action == "json_minify":
                return json.dumps(json.loads(text), ensure_ascii=False, separators=(",", ":"))
            return "오류: 지원하지 않는 action 이에요."
        except Exception as e:
            return f"오류: {type(e).__name__}: {str(e)[:100]}"

    tools += [calculator, unit_convert, datetime_info, weather, fetch_webpage, translate_text, text_stats, random_pick, encode_decode]
    return tools
