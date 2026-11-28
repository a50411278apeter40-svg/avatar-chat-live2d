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
if os.path.exists(os.path.join(HERE, "config.json")):
    datas += [(os.path.join(HERE, "config.json"), ".")]

for pkg in ("live2d", "faster_whisper", "ctranslate2", "onnxruntime", "miniaudio", "glfw", "edge_tts", "certifi", "tokenizers"):
    try:
        datas += collect_data_files(pkg)
        binaries += collect_dynamic_libs(pkg)
    except Exception:
        pass

hidden += collect_submodules("langchain_google_genai") + collect_submodules("google.genai") + collect_submodules("OpenGL")
hidden += ["OpenGL.platform.win32", "OpenGL.platform.glx", "tkinter", "tkinter.font", "sounddevice", "_cffi_backend",
           "avatar_tools", "prompts", "stream_parser", "agent", "tts", "stt", "player", "lipsync", "motion_engine", "overlay", "bubble"]

a = Analysis([os.path.join(HERE, "app", "main.py")], pathex=[os.path.join(HERE, "app")],
             binaries=binaries, datas=datas, hiddenimports=hidden, excludes=["matplotlib", "PyQt5", "PyQt6", "PySide2", "PySide6", "IPython", "pytest"],
             noarchive=False)
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, a.binaries, a.datas, [], name="AvatarChat", debug=False, bootloader_ignore_signals=False,
          strip=False, upx=False, runtime_tmpdir=None, console=False, disable_windowed_traceback=False)
