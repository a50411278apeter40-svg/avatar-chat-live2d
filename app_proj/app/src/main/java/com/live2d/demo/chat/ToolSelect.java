package com.live2d.demo.chat;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 질문에 맞는 도구만 골라 모델에 보낸다(파이썬 tool_select.py 와 같은 규칙, 패턴은 파이썬에서 그대로 옮겼다).
 * 작은 모델은 도구 정의가 수십 개면 헷갈려 도구를 안 부르고 지어내거나 엉뚱한 것을 부른다.
 * 핵심 도구는 항상 두고, 질문의 키워드가 가리키는 그룹만 더한다. 아무 그룹도 안 걸리면 핵심만(일반 대화).
 * 호출하는 쪽의 안전장치: 도구가 이미 실행됐으면 전체를 보내고, 필수 도구는 반드시 넣고, 목록에 없는 도구를 모델이 부르면 전체로 다시 요청한다.
 */
public final class ToolSelect {
    private ToolSelect() { }

    static final String[] CORE = { "avatar_gesture", "avatar_expression", "datetime_info", "calculator" };
    private static final String[][] GROUPS = {
        { "파일", "(파일|폴더|디렉터리|디렉토리|경로|저장해|저장\\s*해|만들어\\s*줘.*(?:txt|md|py|json|csv)|지워|삭제|복사|이동|옮겨|열어\\s*봐|읽어\\s*줘|file|folder|directory|\\.txt|\\.py|\\.md|\\.json|\\.csv)", "read_file,write_file,list_directory,file_search,copy_file,move_file,file_delete" },
        { "검색", "(검색|찾아\\s*줘|찾아\\s*봐|알려\\s*줘.*(?:누구|언제|어디)|누구야|누구인지|최신|뉴스|위키|논문|search|wikipedia|arxiv|google|구글|덕덕고)", "google_search,duckduckgo_search,wikipedia,arxiv,fetch_webpage" },
        { "웹", "(웹\\s*페이지|웹사이트|사이트|링크|url|http|www\\.|브라우저|열어|접속|들어가|클릭|페이지)", "navigate_browser,click_element,extract_text,extract_hyperlinks,get_elements,current_webpage,previous_webpage,fetch_webpage" },
        { "화면", "((?<!바탕)화면|스크린|마우스|클릭|키보드|입력해|타이핑|단축키|스크롤|드래그|눌러|screen|mouse|keyboard)", "screen_capture,mouse_move,mouse_click,mouse_drag,mouse_scroll,keyboard_type,keyboard_press,wait_seconds" },
        { "프로세스", "(프로세스|프로그램|실행\\s*중|실행해|꺼\\s*줘|종료|끄|켜\\s*줘|앱\\s*열|process|task|메모장|계산기\\s*열)", "process_list,process_info,process_kill,process_start,system_status,terminal" },
        { "기기", "(배터리|메모리|저장\\s*공간|와이파이|wifi|네트워크|cpu|기기\\s*상태|시스템|battery)", "system_status" },
        { "파이썬", "(파이썬|python|코드|스크립트|실행\\s*해\\s*봐|계산\\s*코드|프로그래밍|터미널|명령어|pip|repl|알고리즘)", "Python_REPL,terminal" },
        { "업로드", "(업로드|올린|첨부|이\\s*파일|이\\s*사진|이\\s*문서|이\\s*pdf|zip|압축|docx|xlsx|pptx|hwp|pdf|이미지|사진|영상|비디오|오디오|음성\\s*파일)", "list_uploaded_files,read_uploaded_file,read_uploaded_zip_member,media_read,media_info" },
        { "날씨", "(날씨|기온|비\\s*올|눈\\s*올|weather|temperature|미세먼지)", "weather" },
        { "번역", "(번역|영어로|한국어로|일본어로|중국어로|translate)", "translate_text" },
        { "변환", "(단위|변환|몇\\s*(?:km|kg|cm|m|리터|도|마일|파운드)|환산|인코딩|디코딩|base64|해시|md5|sha|글자\\s*수|단어\\s*수|무작위|랜덤|뽑아|골라\\s*줘|주사위|동전)", "unit_convert,encode_decode,text_stats,random_pick" },
    };
    private static final List<Pattern> COMPILED = new ArrayList<>();
    static { for (String[] g : GROUPS) COMPILED.add(Pattern.compile(g[1], Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)); }

    /** question 에 맞는 도구 이름들(allNames 에 있는 것만, 원래 순서 유지). forced 는 필수 도구(없으면 null). */
    public static List<String> selectNames(String question, List<String> allNames, String forced) {
        Set<String> have = new HashSet<>(allNames);
        Set<String> chosen = new HashSet<>();
        for (String t : CORE) if (have.contains(t)) chosen.add(t);
        String q = question == null ? "" : question;
        for (int i = 0; i < GROUPS.length; i++) {
            if (!COMPILED.get(i).matcher(q).find()) continue;
            for (String t : GROUPS[i][2].split(",")) if (have.contains(t)) chosen.add(t);
        }
        if (forced != null && have.contains(forced)) chosen.add(forced);
        List<String> out = new ArrayList<>();
        for (String n : allNames) if (chosen.contains(n)) out.add(n);
        return out;
    }

    // '다시 해 봐'·'계속'·'그거' 처럼 앞 대화를 잇는 표현(파이썬 tool_select._FOLLOWUP_RE 와 같은 패턴). 짧다고 후속이 아니다('안녕', '고마워' 는 새 질문).
    private static final Pattern FOLLOWUP = Pattern.compile("(다시\\s*(?:해|한\\s*번|시도|열|눌|실행|해봐|해\\s*봐)?|계속|이어서|또\\s*해|그거|그걸|아까|방금|똑같이|한\\s*번\\s*더|마저|retry|again|continue)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** 키워드 없이 앞 대화를 잇는 후속 질문인가(이어 말하기 표현이 있고 도구 그룹 키워드는 없다). */
    public static boolean isFollowup(String question) {
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) return false;
        if (!FOLLOWUP.matcher(q).find()) return false;
        for (Pattern p : COMPILED) if (p.matcher(q).find()) return false;
        return true;
    }

    /** 같은 질문 목록(extra)을 함께 보내는 선택: 후속 질문에서 직전에 쓰던 도구가 사라지지 않게 한다. */
    public static List<String> selectNames(String question, List<String> allNames, String forced, Collection<String> extra) {
        List<String> base = selectNames(question, allNames, forced);
        if (extra == null || extra.isEmpty()) return base;
        Set<String> have = new HashSet<>(allNames);
        Set<String> chosen = new HashSet<>(base);
        for (String n : extra) if (have.contains(n)) chosen.add(n);
        List<String> out = new ArrayList<>();
        for (String n : allNames) if (chosen.contains(n)) out.add(n);
        return out;
    }

    /** 걸린 그룹 이름들(시험·진단용). */
    public static List<String> groupsHit(String question) {
        List<String> out = new ArrayList<>();
        String q = question == null ? "" : question;
        for (int i = 0; i < GROUPS.length; i++) if (COMPILED.get(i).matcher(q).find()) out.add(GROUPS[i][0]);
        return out;
    }
}
