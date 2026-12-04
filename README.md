# Avatar Chat (Python + LangChain + Live2D)

화면 구석에 작게 뜨는 Live2D 아바타 음성 챗봇. 웹페이지 없음, 순수 파이썬 데스크톱 앱.

- LLM: OpenAI API 형식 서버(`google/gemma-4-E4B-it`, 키 내장·입력 없음) + LangChain(`ChatOpenAI`), 스트리밍 응답
- 아바타: live2d-py (Cubism SDK) + 제공해주신 `models/真寻2_GG` (.moc3), 자연스러운 모션 엔진(호흡/시선/깜빡임/표정/제스처)
- AI 도구: `avatar_expression`, `avatar_gesture`, `avatar_model_motion` + 인라인 태그 `[expr:happy][gest:nod]`
  (태그가 붙은 문장의 음성이 시작되는 순간 동작 실행 → 말과 동작 일치. 규칙은 `app/prompts.py`)
- STT: faster-whisper (오프라인, 키 불필요, 무제한, 한국어+영어 자동 감지)
- TTS: edge-tts (키 불필요, 무제한), 단어 경계 + 오디오 분석 기반 립싱크
- 응답은 문장 단위로 스트리밍 → TTS → 아바타 위 말풍선

## 실행 (소스)
```
pip install -r requirements.txt
API 키는 입력하지 않습니다(AI 서버 주소·키·모델은 app/llm_config.py 에 내장).
python app/main.py
```
조작: 아바타 드래그=이동, 휠=크기, 머리 클릭=쓰다듬기, 🎤=음성 인식 켜기/끄기, ✕ 또는 ESC=종료.

## exe 만들기 (단일 파일, 모델/음성인식 포함)
- Windows: `build_exe.bat`  → `dist/AvatarChat.exe`
- Linux+wine: `./build_exe_wine.sh`

## 설정 `config.json` (exe 옆에 두면 적용)
`voice`(ko-KR-SunHiNeural / ko-KR-InJoonNeural), `stt_model`(auto|small|base), `overlay_mode`(auto|alpha|colorkey|solid),
`width`/`height`, `latency_ms`(소리와 입이 어긋나면 조정), `mic_on_start`.

## 모델 교체
`models/` 에 다른 Live2D 모델 폴더(.model3.json 포함)를 넣으면 자동 인식. 모델 고유 표정 파라미터는
모델 폴더에 `expression_map.json` (`{"happy": {"Param19": 1.0}}` 형식)으로 매핑.

## 알아둘 점
- 이 모델은 표준 눈웃음/볼 파라미터가 무반응이고 `Param19/20/14`가 표정을 담당합니다(의미는 확인 못함 → expression_map 로 지정).
- Winlator: 투명창이 안 되면 자동으로 색상키 → 단색 창으로 폴백, STT 는 자동으로 base 모델 사용.
- Live2D 모델/Cubism Core 는 Live2D 라이선스 대상입니다. 배포/상용 시 라이선스를 확인하세요.
