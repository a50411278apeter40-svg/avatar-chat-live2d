"""대화에 업로드한 파일 관리.

- 파일은 대화 폴더 안 files/ 로 복사해 보관한다(원본이 지워져도 기록·미리보기가 유지된다).
- 이미지/영상/오디오는 멀티모달 블록으로 사용자 메시지에 직접 넣는다.
- 그 밖의 파일은 경로만 안내하고, AI 가 read_uploaded_file 도구(file_reader)로 읽는다.
- 미리보기용 썸네일(thumbs/)을 만든다: 이미지=축소본, 영상=첫 프레임, 그 외=아이콘 이미지.
"""
from __future__ import annotations

import hashlib
import io
import re
import shutil
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from file_reader import human_size, kind_of

MAX_UPLOAD_BYTES = 200 * 1024 * 1024        # 파일 하나 최대 200MB
THUMB = 220


def _safe_name(name: str) -> str:
    name = re.sub(r"[\\/:*?\"<>|\x00-\x1f]", "_", name).strip(" .") or "file"
    return name[:120]


def save_upload(src: str, files_dir: Path) -> Dict[str, Any]:
    """src 파일을 files_dir 로 복사하고 메타(dict)를 돌려준다. 같은 이름이면 번호를 붙인다."""
    sp = Path(src)
    if not sp.is_file():
        raise FileNotFoundError(f"파일이 없어요: {sp.name}")
    size = sp.stat().st_size
    if size > MAX_UPLOAD_BYTES:
        raise ValueError(f"파일이 너무 커요({human_size(size)}). 200MB 이하만 올릴 수 있어요.")
    files_dir.mkdir(parents=True, exist_ok=True)
    name = _safe_name(sp.name)
    dst = files_dir / name
    n = 1
    while dst.exists():
        dst = files_dir / f"{Path(name).stem}_{n}{Path(name).suffix}"
        n += 1
    shutil.copy2(sp, dst)
    return {"name": dst.name, "path": str(dst), "size": size, "kind": kind_of(dst.name),
            "t": time.strftime("%Y-%m-%d %H:%M:%S")}


# ------------------------------------------------------------------ 모델 입력 블록
def build_blocks(att: Dict[str, Any]) -> List[Dict[str, Any]]:
    """첨부 하나를 LangChain/Gemini 콘텐츠 블록 리스트로 바꾼다. 실패하면 사유를 텍스트 블록으로 돌려준다."""
    from extra_tools import _image_block, _audio_blocks, _video_blocks     # 이미 검증된 변환 재사용
    p = Path(att["path"])
    k = att.get("kind") or kind_of(p.name)
    head = f"[업로드한 파일: {p.name} ({human_size(att.get('size', 0))}, {k})]"
    try:
        if k == "image":
            return [{"type": "text", "text": head}, _image_block(p.read_bytes())]
        if k == "audio":
            blocks, note = _audio_blocks(p, 0.0, 300.0)
            return [{"type": "text", "text": f"{head} {note}"}] + blocks
        if k == "video":
            blocks, note = _video_blocks(p, 8, True, 0.0, 120.0)
            return [{"type": "text", "text": f"{head} {note}"}] + blocks
    except Exception as e:
        return [{"type": "text", "text": f"{head} (멀티모달 변환 실패: {type(e).__name__}: {str(e)[:120]}. "
                                         f"read_uploaded_file 도구로 정보를 확인하세요.)"}]
    # 일반 파일: 내용은 AI 가 도구로 읽는다. 경로를 알려 준다.
    return [{"type": "text", "text": f"{head} 이 파일은 read_uploaded_file(name='{p.name}') 도구로 읽을 수 있어요."}]


def message_content(text: str, atts: List[Dict[str, Any]]) -> Any:
    """사용자 메시지 콘텐츠: 첨부가 없으면 문자열, 있으면 [텍스트, 블록...] 리스트."""
    if not atts:
        return text
    parts: List[Dict[str, Any]] = [{"type": "text", "text": text or "(첨부 파일을 확인해 주세요)"}]
    for a in atts:
        parts += build_blocks(a)
    return parts


# ------------------------------------------------------------------ 미리보기 썸네일
def _icon_image(ext: str, size: int = THUMB):
    from PIL import Image, ImageDraw, ImageFont
    colors = {"pdf": "#e5484d", "doc": "#3b82f6", "docx": "#3b82f6", "xls": "#16a34a", "xlsx": "#16a34a", "csv": "#16a34a",
              "ppt": "#f97316", "pptx": "#f97316", "zip": "#a855f7", "hwp": "#0ea5e9", "py": "#eab308", "json": "#64748b"}
    col = colors.get(ext.lstrip(".").lower(), "#64748b")
    im = Image.new("RGB", (size, size), "#1c1f2b")
    d = ImageDraw.Draw(im)
    m = size // 6
    d.rounded_rectangle((m, m // 2, size - m, size - m // 2), radius=14, fill="#2b3042", outline=col, width=4)
    try:
        f = ImageFont.truetype("arial.ttf", size // 5)
    except Exception:
        f = ImageFont.load_default()
    label = (ext.lstrip(".").upper() or "FILE")[:5]
    bb = d.textbbox((0, 0), label, font=f)
    d.text(((size - (bb[2] - bb[0])) // 2, (size - (bb[3] - bb[1])) // 2), label, fill=col, font=f)
    return im


def make_thumbnail(att: Dict[str, Any], thumbs_dir: Path) -> Optional[Path]:
    """미리보기 PNG 를 만들어 경로를 돌려준다(이미 있으면 재사용)."""
    from PIL import Image, ImageOps
    p = Path(att["path"])
    thumbs_dir.mkdir(parents=True, exist_ok=True)
    out = thumbs_dir / (hashlib.md5(str(p).encode()).hexdigest()[:12] + ".png")
    if out.exists():
        return out
    k = att.get("kind") or kind_of(p.name)
    im = None
    try:
        if k == "image":
            with Image.open(p) as src:
                src = ImageOps.exif_transpose(src)
                if getattr(src, "is_animated", False):
                    src.seek(0)
                im = src.convert("RGB")
        elif k == "video":
            from extra_tools import _run_ffmpeg
            jpg = _run_ffmpeg(["-ss", "0.5", "-i", str(p), "-frames:v", "1", "-f", "image2pipe", "-vcodec", "mjpeg", "-q:v", "4", "-"])
            im = Image.open(io.BytesIO(jpg)).convert("RGB")
    except Exception:
        im = None
    if im is None:
        im = _icon_image(p.suffix if k == "file" else ("." + {"audio": "mp3", "video": "mp4"}.get(k, "file")))
    else:
        im.thumbnail((THUMB * 2, THUMB * 2))
    try:
        im.save(out, "PNG")
        return out
    except Exception:
        return None


def describe(att: Dict[str, Any]) -> str:
    return f"{att['name']} ({human_size(att.get('size', 0))})"
