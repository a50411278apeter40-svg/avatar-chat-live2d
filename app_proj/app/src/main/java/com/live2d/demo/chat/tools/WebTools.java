package com.live2d.demo.chat.tools;

import com.live2d.demo.chat.Tool;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** wikipedia / duckduckgo_search / google_search / arxiv. 데스크톱과 같은 이름·인자. */
public final class WebTools {
    private WebTools() { }

    static class Hit { String title, url, snippet; Hit(String t, String u, String s) { title = t; url = u; snippet = s; } }

    static String fmt(String engine, String q, List<Hit> hits) {
        StringBuilder sb = new StringBuilder("[검색엔진: " + engine + "] '" + q + "' 결과 " + hits.size() + "건");
        int i = 1;
        for (Hit h : hits) { sb.append("\n").append(i++).append(". ").append(h.title).append("\n   ").append(h.url).append("\n   ").append(h.snippet); }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 위키백과
    static String wikipedia(String query, String lang) throws Exception {
        String base = "https://" + lang + ".wikipedia.org";
        Http.Resp s = Http.get(base + "/w/api.php?action=query&list=search&srsearch=" + Http.enc(query) + "&format=json&srlimit=3&utf8=1", Http.UA_DESKTOP, null, 12000);
        if (s.code != 200) return "오류: 위키백과 응답 " + s.code;
        JSONArray arr = new JSONObject(s.body).getJSONObject("query").getJSONArray("search");
        if (arr.length() == 0) return lang.equals("ko") ? wikipedia(query, "en") : "위키백과에서 '" + query + "'을(를) 찾지 못했어요.";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(2, arr.length()); i++) {
            String title = arr.getJSONObject(i).getString("title");
            Http.Resp r = Http.get(base + "/w/api.php?action=query&prop=extracts&exintro=1&explaintext=1&redirects=1&titles=" + Http.enc(title) + "&format=json&utf8=1", Http.UA_DESKTOP, null, 12000);
            JSONObject pages = new JSONObject(r.body).getJSONObject("query").getJSONObject("pages");
            String key = pages.keys().next();
            String ext = pages.getJSONObject(key).optString("extract", "");
            if (ext.length() > 1800) ext = ext.substring(0, 1800) + "…";
            out.append("제목: ").append(title).append("\n").append(ext).append("\n\n");
        }
        return out.toString().trim();
    }

    // ------------------------------------------------------------------ DuckDuckGo (HTML 버전)
    static List<Hit> ddg(String q, int max) throws Exception {
        Http.Resp r = Http.get("https://html.duckduckgo.com/html/?q=" + Http.enc(q) + "&kl=kr-kr", Http.UA_DESKTOP, null, 12000);
        List<Hit> out = new ArrayList<>();
        if (r.code != 200) return out;
        Matcher m = Pattern.compile("(?s)<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?(?:<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>)?", Pattern.DOTALL).matcher(r.body);
        while (m.find() && out.size() < max) {
            String url = m.group(1);
            Matcher u = Pattern.compile("uddg=([^&]+)").matcher(url);
            if (u.find()) url = java.net.URLDecoder.decode(u.group(1), "UTF-8");
            if (url.startsWith("//")) url = "https:" + url;
            out.add(new Hit(Http.stripTags(m.group(2)), url, m.group(3) == null ? "" : Http.stripTags(m.group(3))));
        }
        return out;
    }

    // ------------------------------------------------------------------ Bing
    /** Bing 의 /ck/a?...&u=a1<base64url> 리디렉트를 실제 주소로 푼다(데스크톱 _unbing 과 같음). */
    static String unBing(String href) {
        String h = href.replace("&amp;", "&");
        Matcher b = Pattern.compile("[?&]u=a1([A-Za-z0-9_\\-]+)").matcher(h);
        if (b.find()) {
            try {
                String x = b.group(1); while (x.length() % 4 != 0) x += "=";
                return new String(java.util.Base64.getUrlDecoder().decode(x), "UTF-8");
            } catch (Exception ignore) { }
        }
        return h;
    }

    static List<Hit> bing(String q, int max, String lang) throws Exception {
        Http.Resp r = Http.get("https://www.bing.com/search?q=" + Http.enc(q) + "&setlang=" + lang + "&cc=" + (lang.equals("ko") ? "KR" : "US"), Http.UA_DESKTOP, null, 12000);
        List<Hit> out = new ArrayList<>();
        if (r.code != 200) return out;
        // 각 결과 블록(<li class="b_algo" ...> ~ </li>) 안에서 h2 의 링크와 설명 문단을 찾는다(속성·중간 요소에 관대하게)
        Matcher blk = Pattern.compile("(?s)<li class=\"b_algo\"[^>]*>(.*?)</li>").matcher(r.body);
        while (blk.find() && out.size() < max) {
            String x = blk.group(1);
            Matcher h2 = Pattern.compile("(?s)<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>").matcher(x);
            if (!h2.find()) continue;
            Matcher p = Pattern.compile("(?s)<p[^>]*>(.*?)</p>").matcher(x);
            String snip = p.find() ? Http.stripTags(p.group(1)) : "";
            if (snip.length() > 300) snip = snip.substring(0, 300);
            out.add(new Hit(Http.stripTags(h2.group(2)), unBing(h2.group(1)), snip));
        }
        return out;
    }

    // ------------------------------------------------------------------ Google
    static List<Hit> google(String q, int max, String lang) throws Exception {
        Http.Resp r = Http.get("https://www.google.com/search?q=" + Http.enc(q) + "&hl=" + lang + "&gl=" + (lang.equals("ko") ? "kr" : "us") + "&num=" + max + "&pws=0",
                Http.UA_MOBILE, null, 12000);
        List<Hit> out = new ArrayList<>();
        if (r.code != 200 || r.body.contains("enablejs") || r.body.contains("unusual traffic")) return out;
        Matcher m = Pattern.compile("(?s)<a href=\"/url\\?q=([^\"&]+)[^\"]*\"[^>]*>(.*?)</a>").matcher(r.body);
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (m.find() && out.size() < max) {
            String url = java.net.URLDecoder.decode(m.group(1), "UTF-8");
            if (url.contains("google.com") || !seen.add(url)) continue;
            String title = Http.stripTags(m.group(2));
            if (title.length() < 2) continue;
            out.add(new Hit(title, url, ""));
        }
        return out;
    }

    static String webSearch(String q, int n, String lang) {
        n = Math.max(1, Math.min(n, 15));
        StringBuilder notes = new StringBuilder();
        try { List<Hit> h = google(q, n, lang); if (!h.isEmpty()) return fmt("google", q, h); notes.append("google 결과 없음/차단, "); } catch (Exception e) { notes.append("google 오류 ").append(e.getClass().getSimpleName()).append(", "); }
        try { List<Hit> h = bing(q, n, lang); if (!h.isEmpty()) return fmt("bing(구글 대체)", q, h); notes.append("bing 결과 없음, "); } catch (Exception e) { notes.append("bing 오류 ").append(e.getClass().getSimpleName()).append(", "); }
        try { List<Hit> h = ddg(q, n); if (!h.isEmpty()) return fmt("duckduckgo(구글 대체)", q, h); notes.append("duckduckgo 결과 없음"); } catch (Exception e) { notes.append("duckduckgo 오류 ").append(e.getClass().getSimpleName()); }
        return "검색 결과를 가져오지 못했어요. (" + notes + ") 잠시 후 다시 시도하세요.";
    }

    // ------------------------------------------------------------------ arXiv
    static String arxiv(String q) throws Exception {
        Http.Resp r = Http.get("https://export.arxiv.org/api/query?search_query=all:" + Http.enc(q) + "&start=0&max_results=4&sortBy=relevance", Http.UA_DESKTOP, null, 15000);
        if (r.code != 200) return "오류: arXiv 응답 " + r.code;
        Matcher e = Pattern.compile("(?s)<entry>(.*?)</entry>").matcher(r.body);
        StringBuilder sb = new StringBuilder(); int n = 0;
        while (e.find()) {
            String x = e.group(1);
            String title = tag(x, "title"), summary = tag(x, "summary"), pub = tag(x, "published"), id = tag(x, "id");
            Matcher au = Pattern.compile("(?s)<author>\\s*<name>(.*?)</name>").matcher(x);
            List<String> names = new ArrayList<>(); while (au.find() && names.size() < 4) names.add(au.group(1).trim());
            if (summary.length() > 500) summary = summary.substring(0, 500) + "…";
            sb.append("제목: ").append(title).append("\n게재: ").append(pub.length() >= 10 ? pub.substring(0, 10) : pub).append(" | 저자: ").append(String.join(", ", names))
                    .append("\n링크: ").append(id).append("\n초록: ").append(summary).append("\n\n"); n++;
        }
        return n == 0 ? "arXiv 에서 '" + q + "' 관련 논문을 찾지 못했어요." : sb.toString().trim();
    }

    private static String tag(String x, String t) {
        Matcher m = Pattern.compile("(?s)<" + t + "[^>]*>(.*?)</" + t + ">").matcher(x);
        return m.find() ? m.group(1).replaceAll("\\s+", " ").trim() : "";
    }

    public static List<Tool> build() {
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("wikipedia", "위키백과에서 개념·인물·사건 등을 찾아 요약을 돌려준다. 한국어 위키백과를 먼저 보고 없으면 영어를 본다.",
                "query:string:찾을 주제:required") {
            public String run(JSONObject a) throws Exception { return wikipedia(str(a, "query", ""), "ko"); }
        });
        t.add(new Schema("duckduckgo_search", "DuckDuckGo 웹 검색. 제목/URL/요약을 돌려준다.", "query:string:검색어:required", "max_results:integer:결과 수(1~12)") {
            public String run(JSONObject a) throws Exception {
                String q = str(a, "query", ""); int n = Math.max(1, Math.min(a.optInt("max_results", 6), 12));
                List<Hit> h = ddg(q, n);
                return h.isEmpty() ? "검색 결과가 없어요. google_search 를 써 보세요." : fmt("DuckDuckGo", q, h);
            }
        });
        t.add(new Schema("google_search", "구글 웹 검색(차단되면 Bing, DuckDuckGo 로 자동 대체). 최신 정보·뉴스·사실 확인에 쓴다.",
                "query:string:검색어:required", "num_results:integer:결과 수(1~15)", "lang:string:ko 또는 en") {
            public String run(JSONObject a) { return webSearch(str(a, "query", ""), a.optInt("num_results", 8), str(a, "lang", "ko")); }
        });
        t.add(new Schema("arxiv", "arXiv 에서 논문을 검색해 제목·저자·초록을 돌려준다.", "query:string:검색어(영어 권장):required") {
            public String run(JSONObject a) throws Exception { return arxiv(str(a, "query", "")); }
        });
        return t;
    }
}
