package com.live2d.demo.chat.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** 도구들이 쓰는 간단한 HTTP GET. */
final class Http {
    private Http() { }
    static final String UA_MOBILE = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    /**
     * 앱 이름을 밝힌 User-Agent. OSM Nominatim 은 Chrome 을 사칭하면서 HTTP/1.1 로 오는 요청을 가짜 브라우저로 보고 629 오류로 거부한다(진짜 Chrome 은 HTTP/2 를 쓴다).
     * HttpURLConnection 은 HTTP/1.1 뿐이라 UA_DESKTOP 으로 보내면 '서울 날씨' 같은 한글 지명 검색이 안드로이드에서만 실패했다(curl --http1.1 로 재현, 앱 이름을 밝히면 200).
     * OSM 이용 정책도 식별 가능한 UA 를 요구한다.
     */
    static final String UA_APP = "Mozilla/5.0 (Linux; Android 14) AvatarChat/1.0";
    static final String UA_DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    static String enc(String s) { try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; } }

    static class Resp { int code; String body; String finalUrl; }

    static Resp get(String url, String ua, Map<String, String> headers, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs); c.setReadTimeout(timeoutMs);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", ua);
        c.setRequestProperty("Accept", "text/html,application/json,application/xml;q=0.9,*/*;q=0.8");
        c.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7");
        c.setRequestProperty("Accept-Encoding", "gzip");
        if (headers != null) for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
        Resp r = new Resp();
        r.code = c.getResponseCode();
        r.finalUrl = c.getURL().toString();
        InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (is == null) { r.body = ""; return r; }
        if ("gzip".equalsIgnoreCase(c.getContentEncoding())) is = new GZIPInputStream(is);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192]; int n, total = 0;
        while ((n = is.read(b)) > 0 && total < 3_000_000) { bo.write(b, 0, n); total += n; }
        r.body = new String(bo.toByteArray(), StandardCharsets.UTF_8);
        c.disconnect();
        return r;
    }

    static String stripTags(String html) {
        String s = html.replaceAll("(?is)<script.*?</script>", " ").replaceAll("(?is)<style.*?</style>", " ")
                .replaceAll("(?s)<[^>]+>", " ");
        s = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
                .replace("&#x27;", "'").replace("&middot;", "·");
        return s.replaceAll("\\s+", " ").trim();
    }
}
