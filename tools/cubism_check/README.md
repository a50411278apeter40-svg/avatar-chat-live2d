# 모델 파일 검사 도구

Live2D 모델 파일(moc3, physics3.json 등)을 수정한 뒤 **앱에 넣기 전에** 공식 Cubism 코드로 검사한다.

- `moc_check.py` : 공식 Cubism Core 의 `csmHasMocConsistency` 로 moc3 를 검사한다.
- `json_check.cpp` : 공식 Cubism Framework 의 JSON 파서로 model3/physics3/cdi3 를 검사한다.
  주의: 이 파서는 **한 줄로 압축된 JSON 을 거부한다**(`Json parse error : @line 1`). 반드시 줄바꿈·들여쓰기가 있는 형식으로 저장할 것.
- `moc3lib.py` : moc3(V5_0) 읽기/쓰기와 아트메시·파라미터·회전 디포머 추가 함수.

실제로 한 줄 JSON 으로 저장한 physics3.json 때문에 앱에서 물리가 통째로 꺼진 적이 있다(에뮬레이터 로그의 `Failed to LoadPhysics()` 로 발견).
