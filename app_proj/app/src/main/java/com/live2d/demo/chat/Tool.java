package com.live2d.demo.chat;

import org.json.JSONObject;

/** AI 가 호출하는 도구. 데스크톱 exe 의 LangChain 도구와 같은 이름·같은 인자를 쓴다. */
public interface Tool {
    String name();
    String description();
    /** JSON Schema(OpenAPI 부분집합): {"type":"object","properties":{...},"required":[...]} */
    JSONObject parameters();
    /** 실행. 결과는 모델에게 돌려줄 문자열. 오류는 예외 대신 "오류: ..." 문자열로 돌려줘도 된다. */
    String run(JSONObject args) throws Exception;
}
