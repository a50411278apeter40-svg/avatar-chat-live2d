# 옛 시험(서버로 tools 를 보내던 시절)
2026-12-08 에 도구 호출을 서버의 네이티브 방식(tools·tool_calls·tool_choice·role:tool)에서 글 속 `<tool_call>` 방식으로 바꿨다.
실서버 시험에서 네이티브 방식은 같은 요청 5번 모두 추론만 하고 tool_calls 가 비어 왔고(서버 파싱 불안정), 글 방식은 49개 도구 8/8·연속 호출 성공이었다.
이 폴더의 시험은 `tools` 필드·`tool_choice`·질문별 도구 선별·`role:tool` 을 기대하므로 새 방식에서는 실패한다(의도된 변경).
각 시험이 지키던 사용자 요구는 `tools/tool_text_e2e.py`(대신 실행 금지·직접 호출 지시·평문 추론 비누출·reasoning_content 표시·{input} 인자·없는 도구·끊김·동시 호출·후속 질문·max_tokens)로 옮겼다.
