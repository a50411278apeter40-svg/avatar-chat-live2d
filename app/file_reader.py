"""업로드한 파일을 AI 가 읽을 수 있게 하는 파일 리더.

- 이미지/영상/오디오는 멀티모달 블록으로 모델에 직접 넣는다(attachments.py).
- 그 밖의 모든 확장자는 이 모듈의 read_file_any() 가 확장자별 리더로 텍스트로 바꿔 돌려준다.
  긴 파일은 start/length 로 구간을 나눠 읽을 수 있다(모델 입력 폭주 방지).
알 수 없는 확장자는 바이너리 여부를 판별해 텍스트면 읽고, 바이너리면 종류와 헥스 미리보기를 알려 준다.
"""
from __future__ import annotations

import csv
import io
import json
import os
import re
import tarfile
import zipfile
from pathlib import Path
from typing import List, Tuple

MAX_CHARS = 12000                 # 한 번에 돌려주는 최대 글자 수
IMAGE_EXT = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".heic", ".heif", ".tif", ".tiff", ".avif"}
VIDEO_EXT = {".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v", ".3gp", ".wmv", ".flv", ".mpeg", ".mpg"}
AUDIO_EXT = {".mp3", ".wav", ".m4a", ".aac", ".ogg", ".oga", ".opus", ".flac", ".wma", ".amr", ".aiff"}


def kind_of(path: str) -> str:
    """image | video | audio | file"""
    e = Path(path).suffix.lower()
    if e in IMAGE_EXT:
        return "image"
    if e in VIDEO_EXT:
        return "video"
    if e in AUDIO_EXT:
        return "audio"
    return "file"


def human_size(n: int) -> str:
    for u in ("B", "KB", "MB", "GB"):
        if n < 1024 or u == "GB":
            return f"{n:.0f}{u}" if u == "B" else f"{n:.1f}{u}"
        n /= 1024.0
    return f"{n}B"


# ------------------------------------------------------------------ 텍스트 읽기
def _decode(data: bytes) -> str:
    for enc in ("utf-8-sig", "utf-8"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            pass
    try:
        import chardet
        g = chardet.detect(data[:200000]) or {}
        if g.get("encoding"):
            return data.decode(g["encoding"], errors="replace")
    except Exception:
        pass
    for enc in ("cp949", "euc-kr", "cp1252"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            pass
    return data.decode("utf-8", errors="replace")


def _looks_binary(data: bytes) -> bool:
    if not data:
        return False
    if b"\x00" in data[:4096]:
        return True
    sample = data[:4096]
    bad = sum(1 for b in sample if b < 9 or (13 < b < 32 and b != 27))
    return bad / max(1, len(sample)) > 0.12


# ------------------------------------------------------------------ 형식별 리더 (각각 전체 텍스트를 돌려준다)
def _read_pdf(p: Path) -> str:
    from pypdf import PdfReader
    r = PdfReader(str(p))
    if r.is_encrypted:
        try:
            r.decrypt("")
        except Exception:
            return "(암호가 걸린 PDF라 읽을 수 없어요)"
    out = []
    for i, pg in enumerate(r.pages, 1):
        try:
            t = (pg.extract_text() or "").strip()
        except Exception:
            t = ""
        out.append(f"--- {i}쪽 ---\n{t}" if t else f"--- {i}쪽 --- (텍스트 없음: 스캔 이미지일 수 있어요)")
    return f"[PDF {len(r.pages)}쪽]\n" + "\n".join(out)


def _read_docx(p: Path) -> str:
    import docx
    d = docx.Document(str(p))
    out = []
    for para in d.paragraphs:
        if para.text.strip():
            st = (para.style.name or "") if para.style is not None else ""
            out.append(("# " if st.startswith("Heading") or st == "Title" else "") + para.text)
    for ti, t in enumerate(d.tables, 1):
        out.append(f"\n[표 {ti}]")
        for row in t.rows:
            out.append(" | ".join(c.text.strip().replace("\n", " ") for c in row.cells))
    return "\n".join(out)


def _read_xlsx(p: Path) -> str:
    import openpyxl
    wb = openpyxl.load_workbook(str(p), data_only=True, read_only=True)
    out = []
    for ws in wb.worksheets:
        out.append(f"[시트: {ws.title}]")
        n = 0
        for row in ws.iter_rows(values_only=True):
            if all(c is None for c in row):
                continue
            out.append(" | ".join("" if c is None else str(c) for c in row))
            n += 1
            if n >= 5000:
                out.append("...(5000행에서 잘림)")
                break
    return "\n".join(out)


def _read_xls(p: Path) -> str:
    import xlrd
    wb = xlrd.open_workbook(str(p))
    out = []
    for sh in wb.sheets():
        out.append(f"[시트: {sh.name}]")
        for r in range(min(sh.nrows, 5000)):
            out.append(" | ".join(str(c.value) for c in sh.row(r)))
    return "\n".join(out)


def _read_pptx(p: Path) -> str:
    from pptx import Presentation
    pr = Presentation(str(p))
    out = []
    for i, s in enumerate(pr.slides, 1):
        out.append(f"--- 슬라이드 {i} ---")
        for sh in s.shapes:
            if getattr(sh, "has_text_frame", False) and sh.text_frame.text.strip():
                out.append(sh.text_frame.text.strip())
            if getattr(sh, "has_table", False) and sh.has_table:
                for row in sh.table.rows:
                    out.append(" | ".join(c.text.strip() for c in row.cells))
        if s.has_notes_slide and s.notes_slide.notes_text_frame.text.strip():
            out.append("[메모] " + s.notes_slide.notes_text_frame.text.strip())
    return "\n".join(out)


def _read_csv(p: Path, delim=None) -> str:
    text = _decode(p.read_bytes())
    if delim is None:
        try:
            delim = csv.Sniffer().sniff(text[:4096], delimiters=",;\t|").delimiter
        except Exception:
            delim = ","
    rows = list(csv.reader(io.StringIO(text), delimiter=delim))
    head = f"[표 {len(rows)}행 x {max((len(r) for r in rows), default=0)}열]\n"
    return head + "\n".join(" | ".join(r) for r in rows[:5000])


def _read_json(p: Path) -> str:
    text = _decode(p.read_bytes())
    try:
        return json.dumps(json.loads(text), ensure_ascii=False, indent=2)
    except Exception:
        return text


def _read_html(p: Path) -> str:
    from bs4 import BeautifulSoup
    soup = BeautifulSoup(_decode(p.read_bytes()), "lxml")
    for t in soup(["script", "style", "noscript"]):
        t.decompose()
    title = soup.title.string.strip() if soup.title and soup.title.string else ""
    body = re.sub(r"\n{3,}", "\n\n", soup.get_text("\n"))
    return (f"[제목] {title}\n" if title else "") + body


def _read_xml(p: Path) -> str:
    from bs4 import BeautifulSoup
    text = _decode(p.read_bytes())
    try:
        return BeautifulSoup(text, "xml").prettify()
    except Exception:
        return text


def _read_rtf(p: Path) -> str:
    from striprtf.striprtf import rtf_to_text
    return rtf_to_text(_decode(p.read_bytes()))


def _read_odf(p: Path) -> str:
    """odt/ods/odp: zip 안의 content.xml 텍스트."""
    from bs4 import BeautifulSoup
    with zipfile.ZipFile(p) as z:
        xml = z.read("content.xml").decode("utf-8", "replace")
    return BeautifulSoup(xml, "xml").get_text("\n")


def _read_epub(p: Path) -> str:
    from bs4 import BeautifulSoup
    out = []
    with zipfile.ZipFile(p) as z:
        for n in sorted(z.namelist()):
            if n.lower().endswith((".xhtml", ".html", ".htm")):
                out.append(BeautifulSoup(z.read(n).decode("utf-8", "replace"), "lxml").get_text("\n"))
    return "\n\n".join(out)


def _read_zip(p: Path) -> str:
    with zipfile.ZipFile(p) as z:
        infos = z.infolist()
        lines = [f"[ZIP {len(infos)}개 항목]"]
        for i in infos[:300]:
            lines.append(f"{i.filename}  ({human_size(i.file_size)})")
        if len(infos) > 300:
            lines.append(f"...외 {len(infos) - 300}개")
        lines.append("(내용을 읽으려면 read_archive_member 도구로 안의 파일 이름을 지정하세요)")
    return "\n".join(lines)


def _read_tar(p: Path) -> str:
    with tarfile.open(p) as t:
        ms = t.getmembers()
        lines = [f"[TAR {len(ms)}개 항목]"]
        for m in ms[:300]:
            lines.append(f"{m.name}  ({human_size(m.size)})")
    return "\n".join(lines)


def _read_sqlite(p: Path) -> str:
    import sqlite3
    con = sqlite3.connect(f"file:{p}?mode=ro", uri=True)
    try:
        out = []
        for (name,) in con.execute("select name from sqlite_master where type='table' order by name"):
            cols = [r[1] for r in con.execute(f'pragma table_info("{name}")')]
            n = con.execute(f'select count(*) from "{name}"').fetchone()[0]
            out.append(f"[테이블 {name}] {n}행, 열: {', '.join(cols)}")
            for row in con.execute(f'select * from "{name}" limit 5'):
                out.append("  " + " | ".join(str(c)[:60] for c in row))
        return "\n".join(out) or "(테이블 없음)"
    finally:
        con.close()


def _read_ipynb(p: Path) -> str:
    nb = json.loads(_decode(p.read_bytes()))
    out = []
    for i, c in enumerate(nb.get("cells", []), 1):
        src = "".join(c.get("source", []))
        out.append(f"--- 셀 {i} ({c.get('cell_type')}) ---\n{src}")
        for o in c.get("outputs", []) or []:
            t = "".join(o.get("text", [])) if "text" in o else ""
            if t:
                out.append("[출력]\n" + t)
    return "\n".join(out)


def _read_pdf_like_epub(p: Path) -> str:
    return _read_epub(p)


def _read_ole_text(p: Path) -> str:
    """구형 .doc/.ppt: 정식 파서가 없어 문자열을 추출한다(한글은 UTF-16)."""
    data = p.read_bytes()
    chunks: List[str] = []
    for m in re.finditer(rb"(?:[\x20-\x7e]\x00){6,}", data):
        chunks.append(m.group().decode("utf-16-le", "ignore"))
    for m in re.finditer(rb"(?:[\xea-\xed][\x80-\xbf][\x80-\xbf]|[\x20-\x7e]){8,}", data):
        chunks.append(m.group().decode("utf-8", "ignore"))
    txt = "\n".join(dict.fromkeys(c.strip() for c in chunks if c.strip()))
    return "(구형 문서에서 글자만 추출한 결과예요. 서식은 사라졌을 수 있어요)\n" + txt


def _read_hwp(p: Path) -> str:
    """HWP(한글): OLE 안의 PrvText 미리보기 스트림(UTF-16)을 읽는다. 본문 전체가 아니라 앞부분 요약일 수 있다."""
    import olefile
    if not olefile.isOleFile(str(p)):
        return _read_hwpx(p)
    with olefile.OleFileIO(str(p)) as ole:
        if ole.exists("PrvText"):
            t = ole.openstream("PrvText").read().decode("utf-16-le", "ignore")
            return "(HWP 미리보기 텍스트예요. 본문 전체가 아닐 수 있어요)\n" + t
    return "(이 HWP에서 텍스트를 꺼내지 못했어요)"


def _read_hwpx(p: Path) -> str:
    from bs4 import BeautifulSoup
    out = []
    with zipfile.ZipFile(p) as z:
        for n in sorted(z.namelist()):
            if n.startswith("Contents/section") and n.endswith(".xml"):
                out.append(BeautifulSoup(z.read(n).decode("utf-8", "replace"), "xml").get_text("\n"))
    return "\n".join(out)


READERS = {
    ".pdf": _read_pdf, ".docx": _read_docx, ".docm": _read_docx, ".xlsx": _read_xlsx, ".xlsm": _read_xlsx,
    ".xls": _read_xls, ".pptx": _read_pptx, ".csv": _read_csv, ".tsv": lambda p: _read_csv(p, "\t"),
    ".json": _read_json, ".jsonl": lambda p: _decode(p.read_bytes()), ".html": _read_html, ".htm": _read_html,
    ".xml": _read_xml, ".svg": _read_xml, ".rtf": _read_rtf, ".odt": _read_odf, ".ods": _read_odf, ".odp": _read_odf,
    ".epub": _read_epub, ".zip": _read_zip, ".jar": _read_zip, ".apk": _read_zip, ".tar": _read_tar, ".tgz": _read_tar,
    ".gz": _read_tar, ".db": _read_sqlite, ".sqlite": _read_sqlite, ".sqlite3": _read_sqlite, ".ipynb": _read_ipynb,
    ".doc": _read_ole_text, ".ppt": _read_ole_text, ".hwp": _read_hwp, ".hwpx": _read_hwpx,
}


def read_file_any(path: str, start: int = 0, length: int = MAX_CHARS) -> Tuple[str, dict]:
    """파일을 텍스트로 읽는다. (본문, 메타{total,start,end,type}) 를 돌려준다. 이미지/영상/오디오는 안내만 한다."""
    p = Path(path)
    if not p.is_file():
        return f"오류: 파일이 없어요: {p.name}", {}
    size = p.stat().st_size
    ext = p.suffix.lower()
    k = kind_of(path)
    if k in ("image", "video", "audio"):
        return (f"이 파일은 {k}이라 글자로 읽을 수 없어요. media_read 도구로 내용을 직접 보세요.", {"type": k})

    text = None
    err = None
    reader = READERS.get(ext)
    if reader:
        try:
            text = reader(p)
        except Exception as e:      # 손상/암호/형식 오류는 일반 읽기로 한 번 더 시도
            err = f"{type(e).__name__}: {str(e)[:160]}"
    if text is None:
        data = p.read_bytes() if size <= 30_000_000 else p.open("rb").read(30_000_000)
        if _looks_binary(data):
            head = data[:48].hex(" ")
            msg = f"바이너리 파일이라 글자로 읽을 수 없어요. 확장자 '{ext or '없음'}', 크기 {human_size(size)}, 앞 48바이트: {head}"
            if err:
                msg += f"\n(전용 리더 오류: {err})"
            return msg, {"type": "binary"}
        text = _decode(data)

    text = text.replace("\r\n", "\n")
    total = len(text)
    start = max(0, int(start or 0))
    length = max(200, min(int(length or MAX_CHARS), 30000))
    chunk = text[start:start + length]
    end = start + len(chunk)
    meta = {"type": ext or "text", "total": total, "start": start, "end": end}
    head = f"[{p.name} | {human_size(size)} | 전체 {total}자 중 {start}~{end}자]\n"
    tail = f"\n...(이어서 읽으려면 start={end} 로 다시 호출하세요)" if end < total else "\n(끝)"
    if not chunk:
        return head + "(이 범위에는 내용이 없어요)", meta
    return head + chunk + tail, meta


def read_archive_member(path: str, member: str, length: int = MAX_CHARS) -> str:
    """zip 안의 파일 하나를 읽는다."""
    p = Path(path)
    try:
        with zipfile.ZipFile(p) as z:
            names = z.namelist()
            m = member if member in names else next((n for n in names if n.endswith(member)), None)
            if not m:
                return f"오류: ZIP 안에 '{member}' 가 없어요."
            data = z.read(m)
    except Exception as e:
        return f"오류: {type(e).__name__}: {e}"
    if _looks_binary(data):
        return f"'{m}' 은 바이너리({human_size(len(data))})라 글자로 읽을 수 없어요."
    t = _decode(data)
    return f"[{m} | 전체 {len(t)}자]\n" + t[:length] + ("\n...(잘림)" if len(t) > length else "")
