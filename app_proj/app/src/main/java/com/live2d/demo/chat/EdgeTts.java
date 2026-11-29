package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Microsoft Edge 읽어주기(edge-tts 와 같은 서비스, API 키 불필요) 클라이언트. 파이썬 edge-tts 7.3.1 프로토콜을 그대로 따른다. */
public class EdgeTts {
    public static class Word {
        public final String text; public final double start, dur;
        Word(String t, double s, double d) { text = t; start = s; dur = d; }
    }

    public static class Clip {
        public final byte[] mp3;
        public final List<Word> words;
        public final String voice;
        Clip(byte[] mp3, List<Word> words, String voice) { this.mp3 = mp3; this.words = words; this.voice = voice; }
    }

    /** 테스트와 외부에서 단어 경계를 만들 때 쓴다. */
    public static Word makeWord(String t, double s, double d) { return new Word(t, s, d); }

    static final String HOST = "speech.platform.bing.com";
    static final String PATH = "/consumer/speech/synthesize/readaloud/edge/v1";
    static final String CHROMIUM_FULL = "143.0.3650.75";
    static final String CHROMIUM_MAJOR = "143";
    static final String[] KO_VOICES = {"ko-KR-SunHiNeural", "ko-KR-InJoonNeural", "ko-KR-HyunsuMultilingualNeural"};
    static final String[] EN_VOICES = {"en-US-JennyNeural", "en-US-AriaNeural", "en-US-GuyNeural"};

    /** 서버 시각과의 차이(초). 폰 시계가 틀려도 토큰이 맞도록 403 응답의 Date 로 보정한다. */
    private static volatile double clockSkew = 0.0;

    private final String preferredVoice;
    private final String rate;       // 예: "+0%"
    private final String pitch;      // 예: "+0Hz"
    public String lastError = "";

    public EdgeTts(String preferredVoice, String rate, String pitch) {
        this.preferredVoice = preferredVoice == null ? KO_VOICES[0] : preferredVoice;
        this.rate = rate == null ? "+0%" : rate;
        this.pitch = pitch == null ? "+0Hz" : pitch;
    }

    // ---------------------------------------------------------------- 언어별 음성 후보 (데스크톱 tts.py 와 같은 규칙)
    static List<String> pickVoices(String text, String preferred) {
        int ko = 0, en = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\uAC00' && c <= '\uD7A3') ko++;
            else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) en++;
        }
        List<String> out = new ArrayList<>();
        if (en > 0 && ko == 0) { for (String v : EN_VOICES) out.add(v); out.add(preferred); }
        else out.add(preferred);
        for (String v : KO_VOICES) if (!out.contains(v)) out.add(v);
        return out;
    }

    static String escapeXml(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '\'': sb.append("&apos;"); break;
                case '"': sb.append("&quot;"); break;
                default:
                    if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') sb.append(' ');   // XML 에서 허용되지 않는 제어문자
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    static String mkSsml(String voice, String pitch, String rate, String volume, String escaped) {
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
                + "<voice name='" + voice + "'>"
                + "<prosody pitch='" + pitch + "' rate='" + rate + "' volume='" + volume + "'>"
                + escaped
                + "</prosody></voice></speak>";
    }

    static String dateToString() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US);
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date()) + " GMT+0000 (Coordinated Universal Time)";
    }

    static String commandMessage(boolean wordBoundary) {
        String wd = wordBoundary ? "true" : "false";
        String sq = wordBoundary ? "false" : "true";
        return "X-Timestamp:" + dateToString() + "\r\n"
                + "Content-Type:application/json; charset=utf-8\r\n"
                + "Path:speech.config\r\n\r\n"
                + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
                + "\"sentenceBoundaryEnabled\":\"" + sq + "\",\"wordBoundaryEnabled\":\"" + wd + "\"},"
                + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n";
    }

    static String ssmlMessage(String requestId, String ssml) {
        return "X-RequestId:" + requestId + "\r\n"
                + "Content-Type:application/ssml+xml\r\n"
                + "X-Timestamp:" + dateToString() + "Z\r\n"       // Edge 의 오타를 그대로 따라야 한다
                + "Path:ssml\r\n\r\n" + ssml;
    }

    static String uuidHex() { return UUID.randomUUID().toString().replace("-", ""); }

    /** 연결 주소(경로+쿼리). */
    static String connectPath(double nowUnix) {
        return PATH + "?TrustedClientToken=" + EdgeDrm.TRUSTED_CLIENT_TOKEN
                + "&ConnectionId=" + uuidHex()
                + "&Sec-MS-GEC=" + EdgeDrm.secMsGec(nowUnix + clockSkew)
                + "&Sec-MS-GEC-Version=2-" + CHROMIUM_FULL;
    }

    static Map<String, String> wsHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Pragma", "no-cache");
        h.put("Cache-Control", "no-cache");
        h.put("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold");
        h.put("Sec-WebSocket-Version", "13");
        h.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + CHROMIUM_MAJOR
                + ".0.0.0 Safari/537.36 Edg/" + CHROMIUM_MAJOR + ".0.0.0");
        h.put("Accept-Encoding", "gzip, deflate, br, zstd");
        h.put("Accept-Language", "en-US,en;q=0.9");
        h.put("Cookie", "muid=" + uuidHex().toUpperCase(Locale.US) + ";");
        return h;
    }

    /** 헤더 블록("Key:Value\r\n...")과 본문을 분리. 반환: [헤더맵, 본문]. */
    static Map<String, String> parseHeaders(String block) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String ln : block.split("\r\n")) { int i = ln.indexOf(':'); if (i > 0) m.put(ln.substring(0, i), ln.substring(i + 1)); }
        return m;
    }

    static void parseMetadata(String json, List<Word> out) throws JSONException {
        JSONObject o = new JSONObject(json);
        JSONArray arr = o.optJSONArray("Metadata");
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.getJSONObject(i);
            if (!"WordBoundary".equals(m.optString("Type"))) continue;
            JSONObject d = m.getJSONObject("Data");
            out.add(new Word(d.getJSONObject("text").optString("Text"), d.optLong("Offset") / 1e7, d.optLong("Duration") / 1e7));
        }
    }

    /** 한 번 합성: mp3 바이트와 단어 경계. 실패하면 IOException. */
    Clip fetch(String text, String voice, boolean wordBoundary, int timeoutMs) throws IOException {
        MiniWebSocket ws = null;
        try {
            ws = MiniWebSocket.connect(HOST, 443, connectPath(System.currentTimeMillis() / 1000.0), wsHeaders(), timeoutMs);
            ws.sendText(commandMessage(wordBoundary));
            ws.sendText(ssmlMessage(uuidHex(), mkSsml(voice, pitch, rate, "+0%", escapeXml(text))));
            ByteArrayOutputStream mp3 = new ByteArrayOutputStream();
            List<Word> words = new ArrayList<>();
            boolean gotAudio = false, ended = false;
            while (!ended) {
                MiniWebSocket.Message msg = ws.receive();
                if (msg == null) break;
                if (msg.text) {
                    String s = msg.asString();
                    int sep = s.indexOf("\r\n\r\n");
                    if (sep < 0) continue;
                    Map<String, String> h = parseHeaders(s.substring(0, sep));
                    String path = h.get("Path");
                    if ("audio.metadata".equals(path)) { try { parseMetadata(s.substring(sep + 4), words); } catch (JSONException ignore) { } }
                    else if ("turn.end".equals(path)) ended = true;
                } else {
                    byte[] d = msg.data;
                    if (d.length < 2) throw new IOException("잘못된 오디오 프레임");
                    int hl = ((d[0] & 0xFF) << 8) | (d[1] & 0xFF);
                    if (hl + 2 > d.length) throw new IOException("잘못된 오디오 프레임 길이");
                    String header = new String(d, 2, hl, StandardCharsets.UTF_8);
                    if (header.contains("Path:audio") && d.length > hl + 2) { mp3.write(d, 2 + hl, d.length - 2 - hl); gotAudio = true; }
                }
            }
            if (!gotAudio) throw new IOException("음성 데이터를 받지 못했어요(NoAudioReceived)");
            return new Clip(mp3.toByteArray(), words, voice);
        } finally {
            if (ws != null) ws.close();
        }
    }

    /** 데스크톱과 같은 폴백: 음성 후보 x (WordBoundary -> SentenceBoundary). 모두 실패하면 null. */
    public Clip synth(String text) {
        text = text == null ? "" : text.trim();
        if (text.isEmpty()) return null;
        lastError = "";
        List<String> voices = pickVoices(text, preferredVoice);
        for (int vi = 0; vi < voices.size() && vi < 4; vi++) {
            String v = voices.get(vi);
            for (int bi = 0; bi < 2; bi++) {
                boolean wb = bi == 0;
                try {
                    return fetch(text, v, wb, 12000);
                } catch (IOException e) {
                    lastError = v + (wb ? "/Word" : "/Sentence") + ": " + e.getMessage();
                    if (e.getMessage() != null && e.getMessage().contains("403")) { /* 시각 오차 가능: 호출부가 재시도 */ }
                }
            }
        }
        return null;
    }
}
