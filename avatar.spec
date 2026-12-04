import sys
# -*- mode: python ; coding: utf-8 -*-
# PyInstaller onefile: 모델/음성인식 모델/셰이더/VAD 를 exe 하나에 모두 포함한다.
import os
from PyInstaller.utils.hooks import collect_data_files, collect_dynamic_libs, collect_submodules

HERE = os.path.abspath(SPECPATH)
datas, binaries, hidden = [], [], []

# 사용자 Live2D 모델 + 음성인식 모델 (단일 exe 안으로)
datas += [(os.path.join(HERE, "models"), "models")]
stt_dir = os.path.join(HERE, "stt_models")
for name in ("whisper-small", "whisper-base"):
    p = os.path.join(stt_dir, name)
    if os.path.isdir(p):
        datas += [(p, os.path.join("stt_models", name))]

# Supertonic 3 로컬 TTS 모델(ONNX, 약 385MB)을 exe 안에 포함한다. 런타임에는 SUPERTONIC_CACHE_DIR 로 이 경로를 가리킨다.
_st_cache = os.environ.get("SUPERTONIC_CACHE_DIR") or os.path.expanduser("~/.cache/supertonic3")
if not os.path.isdir(os.path.join(_st_cache, "onnx")):
    try:            # 빌드 머신에 모델이 없으면 여기서 받아 둔다(최초 1회, 약 385MB)
        print("[spec] downloading supertonic3 model to:", _st_cache)
        from supertonic import TTS as _STDownload
        _STDownload(auto_download=True)
    except Exception as _e:
        print("[spec] WARN supertonic3 model prepare failed:", type(_e).__name__, _e)
if os.path.isdir(_st_cache):
    datas += [(_st_cache, "supertonic3")]
else:
    print("[spec] WARN supertonic3 cache not found:", _st_cache)

# Playwright 브라우저(Chromium, headless=False 용 풀 크로미움 + ffmpeg)를 exe 안에 포함한다.
# headless shell 은 쓰지 않으므로 제외해 용량을 줄인다.
# 빌드 머신에 브라우저가 없으면 여기서 직접 내려받는다 (워크플로/로컬 빌드 어느 쪽이든 한 번에 동작).
def _pw_has_chromium(root):
    return os.path.isdir(root) and any(
        n.startswith("chromium-") and os.path.isdir(os.path.join(root, n)) for n in os.listdir(root))

pw_root = os.environ.get("PLAYWRIGHT_BROWSERS_PATH") or os.path.join(HERE, "ms-playwright")
if not _pw_has_chromium(pw_root):
    import subprocess
    os.makedirs(pw_root, exist_ok=True)
    env = dict(os.environ, PLAYWRIGHT_BROWSERS_PATH=pw_root)
    print("[build] downloading Playwright Chromium to:", pw_root, flush=True)
    r = subprocess.run([sys.executable, "-m", "playwright", "install", "chromium", "ffmpeg"], env=env)
    if r.returncode != 0 or not _pw_has_chromium(pw_root):
        raise SystemExit("[build aborted] Playwright Chromium install failed. Check internet. path: " + pw_root)
_found = False
for name in sorted(os.listdir(pw_root)):
    full = os.path.join(pw_root, name)
    if os.path.isdir(full) and (name.startswith("chromium-") or name.startswith("ffmpeg-")):
        datas += [(full, os.path.join("ms-playwright", name))]      # chromium_headless_shell-* 는 접두사가 달라 제외됨
        _found = _found or name.startswith("chromium-")
print("[build] bundling browsers:", [d[1] for d in datas if "ms-playwright" in d[1]], flush=True)

if os.path.exists(os.path.join(HERE, "config.json")):
    datas += [(os.path.join(HERE, "config.json"), ".")]

for pkg in ("imageio_ffmpeg", "arxiv", "playwright", "langchain_community", "langchain_experimental", "wikipedia", "ddgs", "pyautogui", "pyscreeze", "pytweening", "pymsgbox", "live2d", "faster_whisper", "ctranslate2", "onnxruntime", "miniaudio", "glfw", "edge_tts", "certifi", "tokenizers"):
    try:
        datas += collect_data_files(pkg)
        binaries += collect_dynamic_libs(pkg)
    except Exception:
        pass

hidden += collect_submodules("langchain_openai") + collect_submodules("openai") + collect_submodules("tiktoken_ext") + collect_submodules("OpenGL")
hidden += collect_submodules("langchain_community.tools.playwright") + collect_submodules("langchain_community.agent_toolkits") + collect_submodules("langchain_experimental.tools") + collect_submodules("playwright") + collect_submodules("ddgs") + collect_submodules("wikipedia") + collect_submodules("pyautogui") + ["pyperclip", "extra_tools", "file_reader", "attachments", "conversations", "more_tools", "chat_window", "pypdf", "docx", "openpyxl", "pptx", "striprtf", "chardet", "xlrd", "olefile", "pyscreeze", "pymsgbox", "pytweening", "mouseinfo", "arxiv", "feedparser", "psutil", "imageio_ffmpeg", "bs4", "lxml", "lxml.etree", "lxml.html"]
hidden += ["crashlog", "chat_history", "supertonic", "onnxruntime", "OpenGL.platform.win32", "OpenGL.platform.glx", "tkinter", "tkinter.font", "sounddevice", "_cffi_backend",
           "avatar_tools", "prompts", "stream_parser", "agent", "tts", "stt", "player", "lipsync", "motion_engine", "overlay", "bubble"]

a = Analysis([os.path.join(HERE, "app", "main.py")], pathex=[os.path.join(HERE, "app")],
             binaries=binaries, datas=datas, hiddenimports=hidden, excludes=["matplotlib", "PyQt5", "PyQt6", "PySide2", "PySide6", "IPython", "pytest"],
             noarchive=False)
pyz = PYZ(a.pure)
# 창 없는 exe(console=False). 진단이 필요하면 `AvatarChat.exe --console` 로 실행하면 콘솔 창이 붙는다
# (crashlog.attach_console). Wine/Winlator 에서 오류를 눈으로 보기 위한 옵션.
exe = EXE(pyz, a.scripts, a.binaries, a.datas, [], name="AvatarChat", debug=False, bootloader_ignore_signals=False,
          strip=False, upx=False, runtime_tmpdir=None, console=False, disable_windowed_traceback=False)
