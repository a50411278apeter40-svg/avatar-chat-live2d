package com.live2d.demo.chat.tools;

import com.live2d.demo.chat.Tool;

import org.json.JSONObject;

/**
 * Python_REPL 도구(데스크톱 exe 의 LangChain Python_REPL 과 같은 이름·같은 인자 query).
 * 순수 JVM 코드라 샌드박스에서 시험할 수 있다. 실제 파이썬 실행은 {@link PyEngine} 구현이 맡는다
 * (안드로이드: Chaquopy 의 CPython, 시험: 진짜 python3).
 */
public final class PythonTool implements Tool {
    /** 파이썬 코드를 실행하는 엔진. run 은 예외를 던지지 않고 결과 글을 돌려준다(오류도 글). */
    public interface PyEngine {
        String run(String code, double timeoutSeconds, boolean reset);
        String info();
    }

    public static final double DEFAULT_TIMEOUT = 20.0, MAX_TIMEOUT = 120.0;
    /** 엔진이 제한 시간에 더해 이만큼(초) 더 기다려도 안 돌아오면 파이썬이 멈춘 것으로 본다(C 함수 안에서 GIL 을 쥔 긴 계산 등). */
    public static final double GRACE = 6.0;
    private final PyEngine engine;
    private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
        @Override public Thread newThread(Runnable r) { Thread t = new Thread(r, "python-tool"); t.setDaemon(true); return t; }
    });
    private volatile boolean hung = false;           // 한 번 멈춘 뒤에는 이 앱 실행 중에는 파이썬 도구를 쓰지 않는다(대화 전체가 멈추는 걸 막는다)

    public PythonTool(PyEngine engine) { this.engine = engine; }

    public boolean isHung() { return hung; }

    @Override public String name() { return "Python_REPL"; }

    @Override public String description() {
        return "폰 안에서 파이썬 코드를 실행합니다(계산·데이터 처리·문자열/날짜 처리). 결과는 반드시 print() 로 출력하세요. "
                + "마지막 줄이 식이면 그 값도 보여 줍니다. 변수는 다음 실행에도 남습니다(reset=true 면 새로 시작). "
                + "표준 라이브러리만 쓸 수 있고(math, statistics, json, re, datetime, random, collections, itertools, fractions, decimal, sqlite3, csv, hashlib, urllib), "
                + "input() 은 쓸 수 없습니다. 오래 걸리는 코드는 timeout_seconds 초(기본 20, 최대 120)에서 멈춥니다. "
                + "단, sum(range(10**12)) 처럼 파이썬 내부 함수 하나가 오래 도는 계산은 멈추지 못하고 앱 실행 중 파이썬 도구가 꺼질 수 있으니 아주 큰 계산은 피하세요.";
    }

    @Override public JSONObject parameters() {
        try {
            return new JSONObject()
                    .put("type", "object")
                    .put("properties", new JSONObject()
                            .put("query", new JSONObject().put("type", "string").put("description", "실행할 파이썬 코드"))
                            .put("timeout_seconds", new JSONObject().put("type", "number").put("description", "시간 제한(초). 기본 20, 최대 120"))
                            .put("reset", new JSONObject().put("type", "boolean").put("description", "true 면 지난 변수를 모두 지우고 새로 시작")))
                    .put("required", new org.json.JSONArray().put("query"));
        } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }

    @Override public String run(JSONObject args) {
        String code = args.optString("query", args.optString("code", ""));
        if (code.trim().isEmpty()) return "오류: 실행할 파이썬 코드(query)를 알려 주세요.";
        double timeout = args.optDouble("timeout_seconds", DEFAULT_TIMEOUT);
        if (Double.isNaN(timeout) || timeout <= 0) timeout = DEFAULT_TIMEOUT;
        timeout = Math.min(timeout, MAX_TIMEOUT);
        boolean reset = args.optBoolean("reset", false);
        if (hung) return "오류: 파이썬이 이전 실행에서 멈춘 채 응답하지 않아 이번 앱 실행 중에는 파이썬 도구를 쓸 수 없어요. 앱을 다시 시작하면 돼요. (파이썬 없이 계산은 calculator 도구를 쓰세요)";
        final String fcode = code; final double ft = timeout; final boolean fr = reset;
        java.util.concurrent.Future<String> f = pool.submit(new java.util.concurrent.Callable<String>() {
            @Override public String call() { return engine.run(fcode, ft, fr); }
        });
        try {
            // 엔진의 시간 제한(timeout)이 정상 동작하면 그 직후 돌아온다. 그래도 안 돌아오면 파이썬이 통째로 멈춘 것이다.
            String out = f.get((long) ((timeout + GRACE) * 1000), java.util.concurrent.TimeUnit.MILLISECONDS);
            return out == null ? "(결과 없음)" : out;
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            hung = true;
            return "오류: 파이썬이 " + (long) (timeout + GRACE) + "초가 지나도 응답하지 않아요. 긴 계산이 파이썬 안에서 멈춘 것 같아요. "
                    + "이번 앱 실행 중에는 파이썬 도구를 더 쓰지 않을게요. 계산은 calculator 도구로, 앱을 다시 시작하면 파이썬을 다시 쓸 수 있어요.";
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause() == null ? e : e.getCause();
            return "오류: 파이썬을 실행하지 못했어요(" + c.getClass().getSimpleName() + ": " + (c.getMessage() == null ? "" : c.getMessage()) + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "오류: 파이썬 실행이 중단됐어요.";
        }
    }

    public String info() { return engine.info(); }
}
