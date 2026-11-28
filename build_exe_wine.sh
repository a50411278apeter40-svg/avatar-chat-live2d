#!/usr/bin/env bash
# ===== Linux 에서 wine 으로 Windows 단일 exe 만들기 =====
# 사용: ./build_exe_wine.sh      (처음 한 번 윈도우용 Python 3.11 을 wine 에 설치함)
set -e
cd "$(dirname "$0")"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine-avatar}"
export WINEDEBUG=-all
export WINEARCH=win64
PYVER=3.11.9
PYEXE="$WINEPREFIX/drive_c/Python311/python.exe"
if [ ! -f "$PYEXE" ]; then
  echo "[1/4] wine 에 Windows Python $PYVER 설치"
  wineboot -u
  curl -L -o /tmp/py-win.exe "https://www.python.org/ftp/python/$PYVER/python-$PYVER-amd64.exe"
  wine /tmp/py-win.exe /quiet InstallAllUsers=1 TargetDir='C:\Python311' PrependPath=1 Include_test=0
fi
echo "[2/4] 패키지 설치"
wine "$PYEXE" -m pip install --upgrade pip
wine "$PYEXE" -m pip install -r requirements.txt
echo "[3/4] PyInstaller onefile 빌드"
wine "$PYEXE" -m PyInstaller --noconfirm --clean avatar.spec
echo "[4/4] 결과"
ls -lh dist/AvatarChat.exe
