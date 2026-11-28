@echo off
REM ===== Windows 에서 단일 exe 만들기 (Python 3.11 64bit 필요) =====
cd /d "%~dp0"
python --version || (echo Python 3.11 64bit 를 설치하세요 & exit /b 1)
python -m pip install --upgrade pip
python -m pip install -r requirements.txt || exit /b 1
if not exist models (echo models 폴더가 없습니다 & exit /b 1)
if not exist stt_models (echo stt_models 폴더가 없습니다 & exit /b 1)
python -m PyInstaller --noconfirm --clean avatar.spec || exit /b 1
echo.
echo 완료: dist\AvatarChat.exe  (단일 파일, 모델/음성인식 포함)
