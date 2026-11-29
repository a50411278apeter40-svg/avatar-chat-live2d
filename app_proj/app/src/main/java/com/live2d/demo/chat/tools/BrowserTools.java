package com.live2d.demo.chat.tools;

import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import com.live2d.demo.chat.Tool;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 브라우저 도구(데스크톱 Playwright 도구와 같은 이름·인자): navigate_browser, previous_webpage, current_webpage,
 * extract_text, extract_hyperlinks, get_elements, click_element. WebView 를 UI 스레드에서 구동하고 결과를 기다린다.
 * WebView 는 화면에 보이도록 앱이 붙여 주는 뷰(공급자)를 사용한다.
 */
public final class BrowserTools {
    private BrowserTools() { }

    /** 앱이 WebView 를 만들어 화면에 보여 주는 책임을 진다(UI 스레드에서만 호출됨). */
    public interface Host {
        WebView webView();           // 필요하면 만들어서 화면에 붙인 WebView
        void showBrowser(boolean visible);
    }

    private static Handler mainHandler;
    /** 메인 스레드 핸들러는 처음 쓸 때 만든다(클래스 로드만으로 안드로이드 API 를 건드리지 않기 위해). */
    private static synchronized Handler MAIN() { if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper()); return mainHandler; }

    interface UiTask<T> { T run(WebView w) throws Exception; }

    static <T> T onUi(final Host host, final UiTask<T> task, long timeoutMs) throws Exception {
        final AtomicReference<T> res = new AtomicReference<>();
        final AtomicReference<Throwable> err = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN().post(new Runnable() { public void run() {
            try { res.set(task.run(host.webView())); } catch (Throwable e) { err.set(e); } finally { latch.countDown(); }
        } });
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) throw new Exception("브라우저가 응답하지 않아요(시간 초과)");
        if (err.get() != null) throw new Exception(String.valueOf(err.get().getMessage()));
        return res.get();
    }

    /** 자바스크립트를 실행하고 JSON 문자열 결과를 받는다. */
    static String eval(final Host host, final String js, long timeoutMs) throws Exception {
        final AtomicReference<String> out = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN().post(new Runnable() { public void run() {
            host.webView().evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String v) { out.set(v); latch.countDown(); }
            });
        } });
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) throw new Exception("페이지 스크립트가 응답하지 않아요");
        return out.get();
    }

    /** evaluateJavascript 는 결과를 JSON 문자열 리터럴로 돌려준다("..." 형태). 이를 일반 문자열로 푼다. */
    static String unquote(String v) {
        if (v == null || v.equals("null")) return "";
        try { return new JSONArray("[" + v + "]").getString(0); } catch (Exception e) { return v; }
    }

    static boolean waitLoaded(final Host host, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        // 로딩 시작 직후에는 progress 가 이전 값일 수 있어 잠시 기다렸다가 확인한다
        Thread.sleep(400);
        while (System.currentTimeMillis() < end) {
            final int p = onUi(host, new UiTask<Integer>() { public Integer run(WebView w) { return w.getProgress(); } }, 3000);
            if (p >= 100) { Thread.sleep(300); return true; }
            Thread.sleep(250);
        }
        return false;
    }

    public static List<Tool> build(final Host host) {
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("navigate_browser", "브라우저(보이는 창)에서 주소를 연다. http/https 주소만 가능.", "url:string:열 주소:required") {
            public String run(JSONObject a) throws Exception {
                String url = str(a, "url", "").trim();
                if (!url.matches("(?i)^https?://.+")) return "오류: http:// 또는 https:// 로 시작하는 주소만 열 수 있어요.";
                final String u = url;
                onUi(host, new UiTask<Void>() { public Void run(WebView w) { host.showBrowser(true); w.loadUrl(u); return null; } }, 5000);
                boolean ok = waitLoaded(host, 20000);
                String title = unquote(eval(host, "document.title", 4000));
                return (ok ? "열었어요: " : "아직 불러오는 중이에요: ") + title + " (" + url + ")";
            }
        });
        t.add(new Schema("current_webpage", "지금 열려 있는 페이지의 주소와 제목을 알려 준다.") {
            public String run(JSONObject a) throws Exception {
                String u = onUi(host, new UiTask<String>() { public String run(WebView w) { return w.getUrl(); } }, 4000);
                if (u == null) return "열려 있는 페이지가 없어요.";
                return u + " | " + unquote(eval(host, "document.title", 4000));
            }
        });
        t.add(new Schema("previous_webpage", "브라우저에서 이전 페이지로 돌아간다.") {
            public String run(JSONObject a) throws Exception {
                boolean can = onUi(host, new UiTask<Boolean>() { public Boolean run(WebView w) { if (w.canGoBack()) { w.goBack(); return true; } return false; } }, 4000);
                if (!can) return "돌아갈 이전 페이지가 없어요.";
                waitLoaded(host, 15000);
                return "이전 페이지로 돌아갔어요: " + onUi(host, new UiTask<String>() { public String run(WebView w) { return w.getUrl(); } }, 4000);
            }
        });
        t.add(new Schema("extract_text", "현재 페이지에서 보이는 글을 읽어 온다(최대 약 8000자).") {
            public String run(JSONObject a) throws Exception {
                String s = unquote(eval(host, "(document.body ? document.body.innerText : '')", 8000)).replaceAll("\\n{3,}", "\n\n").trim();
                if (s.isEmpty()) return "페이지에서 읽을 글이 없어요. navigate_browser 로 먼저 열어 주세요.";
                return s.length() > 8000 ? s.substring(0, 8000) + "\n…(이하 생략)" : s;
            }
        });
        t.add(new Schema("extract_hyperlinks", "현재 페이지의 링크 목록(글자와 주소)을 가져온다. absolute_urls=true 면 전체 주소로.", "absolute_urls:boolean:true 면 절대 주소") {
            public String run(JSONObject a) throws Exception {
                boolean abs = a.optBoolean("absolute_urls", true);
                String js = "(function(){var r=[],s={};document.querySelectorAll('a[href]').forEach(function(x){var h=" + (abs ? "x.href" : "x.getAttribute('href')")
                        + ";var t=(x.innerText||'').trim().replace(/\\s+/g,' ').slice(0,60);if(h&&!s[h]){s[h]=1;r.push(t+' -> '+h);}});return r.slice(0,80).join('\\n');})()";
                String s = unquote(eval(host, js, 8000));
                return s.isEmpty() ? "링크를 찾지 못했어요." : s;
            }
        });
        t.add(new Schema("get_elements", "CSS 선택자로 요소를 찾아 글(text)과 지정한 속성을 돌려준다.", "selector:string:CSS 선택자:required", "attributes:array:함께 가져올 속성 이름들") {
            public String run(JSONObject a) throws Exception {
                String sel = str(a, "selector", "");
                if (sel.isEmpty()) return "오류: selector 가 필요해요.";
                JSONArray attrs = a.optJSONArray("attributes"); if (attrs == null) attrs = new JSONArray();
                String js = "(function(){var out=[];document.querySelectorAll(" + JSONObject.quote(sel) + ").forEach(function(e,i){if(i>=40)return;var o={text:(e.innerText||'').trim().slice(0,200)};"
                        + "(" + attrs + ").forEach(function(k){o[k]=e.getAttribute(k);});out.push(o);});return JSON.stringify(out);})()";
                String s = unquote(eval(host, js, 8000));
                return s.isEmpty() || s.equals("[]") ? "일치하는 요소가 없어요: " + sel : s;
            }
        });
        t.add(new Schema("click_element", "CSS 선택자로 요소를 찾아 누른다.", "selector:string:CSS 선택자:required") {
            public String run(JSONObject a) throws Exception {
                String sel = str(a, "selector", "");
                String js = "(function(){var e=document.querySelector(" + JSONObject.quote(sel) + ");if(!e)return 'none';e.scrollIntoView({block:'center'});e.click();return 'ok';})()";
                String r = unquote(eval(host, js, 6000));
                if (r.equals("none")) return "오류: 해당 요소를 찾지 못했어요: " + sel;
                waitLoaded(host, 8000);
                return "눌렀어요: " + sel;
            }
        });
        return t;
    }
}
