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
# Playwright 브라우저(Chromium, headless=False 용 풀 크로미움 + ffmpeg)를 exe 안에 포함한다.
# headless shell 은 쓰지 않으므로 제외해 용량을 줄인다. (빌드 전에 `playwright install chromium ffmpeg` 필요)
pw_root = os.environ.get("PLAYWRIGHT_BROWSERS_PATH") or os.path.join(HERE, "ms-playwright")
if not os.path.isdir(pw_root):
    pw_root = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "ms-playwright") \
        if os.name == "nt" else os.path.expanduser("~/.cache/ms-playwright")
_found = False
if os.path.isdir(pw_root):
    for name in sorted(os.listdir(pw_root)):
        full = os.path.join(pw_root, name)
        if os.path.isdir(full) and (name.startswith("chromium-") or name.startswith("ffmpeg-")) \
                and not name.startswith("chromium_headless_shell"):
            datas += [(full, os.path.join("ms-playwright", name))]
            _found = _found or name.startswith("chromium-")
if not _found:
    raise SystemExit("[빌드 중단] Playwright Chromium 을 찾지 못했습니다. 먼저 `python -m playwright install chromium ffmpeg` 를 실행하세요. 경로: " + pw_root)

if os.path.exists(os.path.join(HERE, "config.json")):
    datas += [(os.path.join(HERE, "config.json"), ".")]

for pkg in ("imageio_ffmpeg", "arxiv", "playwright", "langchain_community", "langchain_experimental", "wikipedia", "ddgs", "pyautogui", "pyscreeze", "pytweening", "pymsgbox", "live2d", "faster_whisper", "ctranslate2", "onnxruntime", "miniaudio", "glfw", "edge_tts", "certifi", "tokenizers"):
    try:
        datas += collect_data_files(pkg)
        binaries += collect_dynamic_libs(pkg)
    except Exception:
        pass

hidden += collect_submodules("langchain_google_genai") + collect_submodules("google.genai") + collect_submodules("OpenGL")
hidden += collect_submodules("langchain_community.tools.playwright") + collect_submodules("langchain_community.agent_toolkits") + collect_submodules("langchain_experimental.tools") + collect_submodules("playwright") + collect_submodules("ddgs") + collect_submodules("wikipedia") + collect_submodules("pyautogui") + ["pyperclip", "extra_tools", "pyscreeze", "pymsgbox", "pytweening", "mouseinfo", "arxiv", "feedparser", "psutil", "imageio_ffmpeg", "bs4", "lxml", "lxml.etree", "lxml.html"]
hidden += ["chat_history", "OpenGL.platform.win32", "OpenGL.platform.glx", "tkinter", "tkinter.font", "sounddevice", "_cffi_backend",
           "avatar_tools", "prompts", "stream_parser", "agent", "tts", "stt", "player", "lipsync", "motion_engine", "overlay", "bubble"]

a = Analysis([os.path.join(HERE, "app", "main.py")], pathex=[os.path.join(HERE, "app")],
             binaries=binaries, datas=datas, hiddenimports=hidden, excludes=["matplotlib", "PyQt5", "PyQt6", "PySide2", "PySide6", "IPython", "pytest"],
             noarchive=False)
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, a.binaries, a.datas, [], name="AvatarChat", debug=False, bootloader_ignore_signals=False,
          strip=False, upx=False, runtime_tmpdir=None, console=False, disable_windowed_traceback=False)
