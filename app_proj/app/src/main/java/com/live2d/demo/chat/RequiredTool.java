package com.live2d.demo.chat;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 질문에 정확히 답하려면 꼭 써야 하는 도구 판정(파이썬 stream_parser.required_tool_for 와 같은 규칙, 패턴은 파이썬에서 그대로 옮겼다).
 * 시각·날짜·계산·날씨·기기 상태처럼 도구로만 정확히 알 수 있는 질문인데 모델이 도구를 안 부르고 지어내는 일을 서버의 tool_choice 로 막는다.
 * 키워드가 아주 분명한 유형만 다룬다(일반 대화는 건드리지 않는다).
 */
public final class RequiredTool {
    private RequiredTool() { }

    private static final String[][] RULES = {
        { "datetime_info", "(몇\\s*시|몇\\s*일|무슨\\s*요일|며칠|지금\\s*시간|현재\\s*시간|지금\\s*시각|현재\\s*시각|오늘\\s*(?:날짜|며칠|무슨)|what\\s*time|today'?s?\\s*date|current\\s*time)" },
        { "weather", "(날씨|기온|몇\\s*도야|비\\s*(?:와|올|오나)|눈\\s*(?:와|올|오나)|weather|temperature)" },
        { "system_status", "(배터리|메모리\\s*(?:얼마|상태|사용)|저장\\s*공간|와이파이|wifi|네트워크\\s*상태|battery)" },
    };
    private static final Pattern MATH = Pattern.compile("(\\d+\\s*[-+*/x×÷^%]\\s*\\d+|\\d+\\s*(?:더하기|빼기|곱하기|나누기|제곱)\\s*\\d+|계산해|계산\\s*해|얼마야\\??$|\\d+\\s*은\\?|\\d+\\s*는\\?|sqrt|루트)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final List<Pattern> COMPILED = new ArrayList<>();
    static { for (String[] r : RULES) COMPILED.add(Pattern.compile(r[1], Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)); }

    /** 질문에 꼭 필요한 도구 이름(toolNames 에 있는 것만). 해당 없으면 null. */
    public static String forQuestion(String question, Collection<String> toolNames) {
        if (question == null || toolNames == null) return null;
        for (int i = 0; i < RULES.length; i++)
            if (toolNames.contains(RULES[i][0]) && COMPILED.get(i).matcher(question).find()) return RULES[i][0];
        if (toolNames.contains("calculator") && MATH.matcher(question).find()) return "calculator";
        return null;
    }
}
