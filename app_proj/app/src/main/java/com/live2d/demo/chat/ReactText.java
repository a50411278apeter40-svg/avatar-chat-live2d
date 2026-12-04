package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ReAct '행동·관찰'을 생각 풍선에 보여 줄 한국어 문장으로 만든다 (데스크톱 agent.py 의 describe_call / summarize_result 와 같은 규칙).
 * 순수 JVM 코드(안드로이드 클래스 없음)라 샌드박스 JVM 에서 파이썬 구현과 결과를 대조해 시험할 수 있다.
 */
public final class ReactText {
    private ReactText() { }

    private static final Map<String, String> TOOL_KO = new LinkedHashMap<>();
    static {
        String[] kv = {
            "google_search", "구글에서 검색", "duckduckgo_search", "덕덕고에서 검색", "wikipedia", "위키백과 찾기", "arxiv", "논문 찾기",
            "read_file", "파일 읽기", "write_file", "파일 쓰기", "list_directory", "폴더 보기", "file_search", "파일 찾기",
            "copy_file", "파일 복사", "move_file", "파일 옮기기", "file_delete", "파일 지우기",
            "Python_REPL", "파이썬 실행", "navigate_browser", "웹페이지 열기", "click_element", "웹페이지 클릭", "extract_text", "웹페이지 글 읽기",
            "extract_hyperlinks", "웹페이지 링크 보기", "get_elements", "웹페이지 요소 찾기", "current_webpage", "현재 웹페이지 확인", "previous_webpage", "뒤로 가기",
            "screen_capture", "화면 보기", "mouse_move", "마우스 이동", "mouse_click", "마우스 클릭", "mouse_drag", "마우스 끌기", "mouse_scroll", "마우스 스크롤",
            "keyboard_type", "글자 입력", "keyboard_press", "키 누르기", "wait_seconds", "잠시 기다리기",
            "process_list", "실행 중인 프로그램 보기", "process_info", "프로그램 정보 보기", "process_kill", "프로그램 끄기", "process_start", "프로그램 실행", "system_status", "컴퓨터 상태 보기",
            "media_read", "이미지·영상·소리 확인", "media_info", "미디어 정보 보기",
            "list_uploaded_files", "올린 파일 목록 보기", "read_uploaded_file", "올린 파일 읽기", "read_uploaded_zip_member", "압축 파일 안 읽기",
            "calculator", "계산", "unit_convert", "단위 바꾸기", "datetime_info", "날짜·시간 확인", "weather", "날씨 확인", "fetch_webpage", "웹페이지 본문 읽기",
            "translate_text", "번역", "text_stats", "글자 수 세기", "random_pick", "무작위 고르기", "encode_decode", "인코딩·해시",
            "avatar_expression", "표정 바꾸기", "avatar_gesture", "동작 하기", "avatar_model_motion", "모션 재생",
        };
        for (int i = 0; i < kv.length; i += 2) TOOL_KO.put(kv[i], kv[i + 1]);
    }

    private static final String[] KEY_ARGS = {"query", "url", "file_path", "dir_path", "name", "expression", "place", "text", "command", "code",
            "source_path", "pattern", "key", "keys", "member", "x"};

    private static String clean(String s) { return s.replace("\n", " "); }

    private static String clip(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 3) + "…"; }

    /** 도구 호출을 한국어 한 줄로: '구글에서 검색: 서울 날씨'. 긴 값은 줄여서 보여 준다. */
    public static String describeCall(String name, JSONObject args) {
        String label = TOOL_KO.containsKey(name) ? TOOL_KO.get(name) : name;
        String shown = "";
        if (args != null) {
            for (String k : KEY_ARGS) {
                if (args.has(k) && !String.valueOf(args.opt(k)).trim().isEmpty()) { shown = clean(String.valueOf(args.opt(k)).trim()); break; }
            }
            if (shown.isEmpty() && args.length() > 0) {
                java.util.List<String> ks = new java.util.ArrayList<>();
                Iterator<String> it = args.keys();
                while (it.hasNext()) ks.add(it.next());
                java.util.Collections.sort(ks);                      // 키 순서는 구현마다 다르니(iOS 사전은 순서가 없다) 정렬한 첫 키를 쓴다
                shown = ks.get(0) + "=" + args.opt(ks.get(0));
            }
        }
        shown = clip(shown, 60);
        return shown.isEmpty() ? label : label + ": " + shown;
    }

    /** 도구 결과를 생각 풍선에 맞게 짧게. */
    public static String summarizeResult(String name, String content) {
        String t = content == null ? "" : clean(content.trim());
        if (t.isEmpty()) return "결과가 비어 있어요";
        if (t.startsWith("도구 오류") || t.startsWith("오류") || t.startsWith("경고")) return t.length() <= 90 ? "⚠ " + t : "⚠ " + t.substring(0, 87) + "…";
        return "결과(" + t.length() + "자): " + clip(t, 80);
    }
}
