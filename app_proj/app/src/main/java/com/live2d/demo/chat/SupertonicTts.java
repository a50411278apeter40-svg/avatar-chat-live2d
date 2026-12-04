package com.live2d.demo.chat;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.text.Normalizer;
import java.util.Random;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * 수퍼톤 Supertonic 3 를 안드로이드에서 직접 돌리는 TTS (exe 와 같은 모델·같은 목소리).
 *
 * <p>구성: duration_predictor -> text_encoder -> vector_estimator(5단계) -> vocoder (모두 ONNX, CPU).
 * 모델은 첫 사용 때 Hugging Face 에서 내려받아 앱 전용 폴더에 캐시한다(키 불필요).
 * exe 판과 동일하게 44.1kHz 파형을 돌려주고, 재생·립싱크는 호출 측이 처리한다.
 */
public class SupertonicTts {

    private static final String BASE = "https://huggingface.co/Supertone/supertonic-3/resolve/main/";
    private static final String[] FILES = {
            "onnx/duration_predictor.onnx", "onnx/text_encoder.onnx",
            "onnx/vector_estimator.onnx", "onnx/vocoder.onnx",
            "onnx/unicode_indexer.json", "voice_styles/F1.json",
    };
    private static final int SAMPLE_RATE = 44100;
    private static final int LATENT_DIM = 24;
    private static final int CHUNK_COMPRESS = 6;
    private static final int BASE_CHUNK = 512;
    private static final int TOTAL_STEP = 5;

    private final Context ctx;
    private final String voiceName;
    private OrtEnvironment env;
    private OrtSession dp, textEnc, vecEst, vocoder;
    private int[] indexer;                 // 문자코드(0..65535) -> 토큰 번호
    private float[] styleTtl, styleDp;     // [1,50,256], [1,8,16] 평탄화
    private boolean ready = false;
    private String lastError;
    private final Random rnd = new Random(1234);

    public SupertonicTts(Context ctx, String voiceName) {
        this.ctx = ctx.getApplicationContext();
        this.voiceName = voiceName == null || voiceName.isEmpty() ? "F1" : voiceName;
    }

    public boolean isReady() { return ready; }
    public String lastError() { return lastError; }

    /** 모델 파일을 준비하고 세션을 연다(무거우므로 백그라운드 스레드에서 호출). */
    public synchronized boolean prepare() {
        if (ready) return true;
        try {
            File root = new File(ctx.getFilesDir(), "supertonic3");
            for (String rel : FILES) {
                File f = new File(root, rel);
                if (!f.exists() || f.length() == 0) download(BASE + rel + "?download=true", f);
            }
            env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions so = new OrtSession.SessionOptions();
            so.setIntraOpNumThreads(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
            File o = new File(root, "onnx");
            dp = env.createSession(new File(o, "duration_predictor.onnx").getAbsolutePath(), so);
            textEnc = env.createSession(new File(o, "text_encoder.onnx").getAbsolutePath(), so);
            vecEst = env.createSession(new File(o, "vector_estimator.onnx").getAbsolutePath(), so);
            vocoder = env.createSession(new File(o, "vocoder.onnx").getAbsolutePath(), so);
            indexer = loadIndexer(new File(o, "unicode_indexer.json"));
            JSONObject st = new JSONObject(readText(new File(root, "voice_styles/" + voiceName + ".json")));
            styleTtl = flatten(st.getJSONObject("style_ttl").getJSONArray("data"));
            styleDp = flatten(st.getJSONObject("style_dp").getJSONArray("data"));
            ready = true;
            lastError = null;
            return true;
        } catch (Throwable e) {
            lastError = "supertonic 준비 실패: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            return false;
        }
    }

    /** 한 문장을 합성해 44.1kHz 모노 파형(float, -1~1)을 돌려준다. 실패하면 null. */
    public synchronized float[] synth(String text) {
        if (!ready && !prepare()) return null;
        try {
            String clean = preprocess(text, "ko");
            if (clean.isEmpty()) return null;
            int[] ids = tokenize(clean);
            if (ids.length == 0) return null;
            long[][] textIds = {toLong(ids)};
            float[][][] textMask = {new float[][]{ones(ids.length)}};

            OnnxTensor tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(textIds[0]), new long[]{1, ids.length});
            OnnxTensor tMask = OnnxTensor.createTensor(env, FloatBuffer.wrap(textMask[0][0]), new long[]{1, 1, ids.length});
            OnnxTensor sTtl = OnnxTensor.createTensor(env, FloatBuffer.wrap(styleTtl), new long[]{1, 50, 256});
            OnnxTensor sDp = OnnxTensor.createTensor(env, FloatBuffer.wrap(styleDp), new long[]{1, 8, 16});

            // 1) 길이 예측
            float[] durArr;
            try (OrtSession.Result r = dp.run(map("text_ids", tIds, "style_dp", sDp, "text_mask", tMask))) {
                durArr = ((float[][]) r.get(0).getValue())[0];
            }
            // 2) 텍스트 임베딩
            float[][] textEmb;
            try (OrtSession.Result r = textEnc.run(map("text_ids", tIds, "style_ttl", sTtl, "text_mask", tMask))) {
                textEmb = (float[][]) ((float[][][]) r.get(0).getValue())[0];
            }
            // 3) 노이즈 잠재 생성
            int chunk = BASE_CHUNK * CHUNK_COMPRESS;
            int wavLen = Math.round(durArr[0] * SAMPLE_RATE);
            int latentLen = (wavLen + chunk - 1) / chunk;
            int latentDim = LATENT_DIM * CHUNK_COMPRESS;
            float[][] latent = new float[latentDim][latentLen];
            for (int d = 0; d < latentDim; d++)
                for (int t = 0; t < latentLen; t++) latent[d][t] = (float) rnd.nextGaussian();
            float[] latentMask = ones(latentLen);

            // 4) 확산 5단계
            float[] cur = new float[latentDim * latentLen];
            for (int step = 0; step < TOTAL_STEP; step++) {
                OnnxTensor nLat = OnnxTensor.createTensor(env, FloatBuffer.wrap(cur), new long[]{1, latentDim, latentLen});
                OnnxTensor tEmb = OnnxTensor.createTensor(env, FloatBuffer.wrap(flatten2(textEmb)), new long[]{1, 256, textEmb[0].length});
                OnnxTensor lMask = OnnxTensor.createTensor(env, FloatBuffer.wrap(latentMask), new long[]{1, 1, latentLen});
                OnnxTensor cStep = OnnxTensor.createTensor(env, FloatBuffer.wrap(new float[]{step}), new long[]{1});
                OnnxTensor tStep = OnnxTensor.createTensor(env, FloatBuffer.wrap(new float[]{TOTAL_STEP}), new long[]{1});
                try (OrtSession.Result r = vecEst.run(map(
                        "noisy_latent", nLat, "text_emb", tEmb, "style_ttl", sTtl,
                        "latent_mask", lMask, "text_mask", tMask,
                        "current_step", cStep, "total_step", tStep))) {
                    float[][][] out = (float[][][]) r.get(0).getValue();
                    for (int d = 0; d < latentDim; d++) System.arraycopy(out[0][d], 0, cur, d * latentLen, latentLen);
                } finally {
                    nLat.close(); tEmb.close(); lMask.close(); cStep.close(); tStep.close();
                }
            }
            // 5) 보코더
            float[] wav;
            OnnxTensor lat = OnnxTensor.createTensor(env, FloatBuffer.wrap(cur), new long[]{1, latentDim, latentLen});
            try (OrtSession.Result r = vocoder.run(map("latent", lat))) {
                wav = ((float[][]) r.get(0).getValue())[0];
            } finally {
                lat.close(); tIds.close(); tMask.close(); sTtl.close(); sDp.close();
            }
            return wav;
        } catch (Throwable e) {
            lastError = "합성 실패: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            return null;
        }
    }

    // ---------------------------------------------------------------- 내부 도우미
    private static java.util.Map<String, OnnxTensor> map(Object... kv) {
        java.util.Map<String, OnnxTensor> m = new java.util.HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (OnnxTensor) kv[i + 1]);
        return m;
    }

    private static float[] ones(int n) {
        float[] a = new float[n];
        java.util.Arrays.fill(a, 1f);
        return a;
    }

    private static long[] toLong(int[] a) {
        long[] r = new long[a.length];
        for (int i = 0; i < a.length; i++) r[i] = a[i];
        return r;
    }

    private static float[] flatten2(float[][] a) {
        int n = 0;
        for (float[] row : a) n += row.length;
        float[] r = new float[n];
        int p = 0;
        for (float[] row : a) { System.arraycopy(row, 0, r, p, row.length); p += row.length; }
        return r;
    }

    private static float[] flatten(JSONArray data) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        flattenInto(data, buf);
        byte[] b = buf.toByteArray();
        float[] r = new float[b.length / 4];
        for (int i = 0; i < r.length; i++)
            r[i] = Float.intBitsToFloat((b[i * 4] & 0xFF) | ((b[i * 4 + 1] & 0xFF) << 8)
                    | ((b[i * 4 + 2] & 0xFF) << 16) | ((b[i * 4 + 3] & 0xFF) << 24));
        return r;
    }

    private static void flattenInto(JSONArray a, ByteArrayOutputStream out) throws Exception {
        for (int i = 0; i < a.length(); i++) {
            Object v = a.get(i);
            if (v instanceof JSONArray) flattenInto((JSONArray) v, out);
            else {
                int bits = Float.floatToIntBits((float) ((Number) v).doubleValue());
                out.write(bits & 0xFF); out.write((bits >> 8) & 0xFF);
                out.write((bits >> 16) & 0xFF); out.write((bits >> 24) & 0xFF);
            }
        }
    }

    private static int[] loadIndexer(File f) throws Exception {
        JSONArray a = new JSONArray(readText(f));
        int[] r = new int[a.length()];
        for (int i = 0; i < r.length; i++) r[i] = a.getInt(i);
        return r;
    }


    // ---------------------------------------------------------------- 사람 같은 말투: 소리 전용 글 변환 (exe 의 tts.voice_text 와 같은 규칙)
    private static final java.util.regex.Pattern VOICE_TAG = java.util.regex.Pattern.compile("<\\s*(/?)\\s*([A-Za-z]+)\\s*/?>");
    private static final java.util.regex.Pattern LAUGH = java.util.regex.Pattern.compile(
            "(?<![가-힣A-Za-z])(?:[ㅋㅎ]{2,}|(?:하){2,}|(?:호){2,}|(?:헤){2,}|(?:히){2,}|(?:크){2,}|(?:큭){1,})(?![가-힣A-Za-z])");
    private static final java.util.regex.Pattern SIGH = java.util.regex.Pattern.compile("(?<![가-힣])(?:후|휴|하)(?:\\.{2,}|…)");
    private static final java.util.regex.Pattern HESITATE = java.util.regex.Pattern.compile("(?<![가-힣])(음|으음|흠|글쎄|그게|저기|어)(?:\\.{2,}|…)\\s*");
    private static final java.util.regex.Pattern EMOJI = java.util.regex.Pattern.compile("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{FE0F}\\x{200D}]");

    /** 합성기로 보낼 글만 사람답게 다듬는다(말풍선 글은 바꾸지 않는다). 웃음·한숨·망설임은 &lt;laugh&gt;&lt;sigh&gt;&lt;breath&gt; 로, 이모지·마크다운·모르는 태그는 지운다. 태그는 한 문장에 1개만. */
    static String voiceText(String text) {
        String t = text == null ? "" : text;
        java.util.regex.Matcher m = VOICE_TAG.matcher(t);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String name = m.group(2).toLowerCase(java.util.Locale.ROOT);
            boolean ok = m.group(1).isEmpty() && (name.equals("laugh") || name.equals("breath") || name.equals("sigh"));
            m.appendReplacement(sb, ok ? java.util.regex.Matcher.quoteReplacement("<" + name + ">") : "");
        }
        m.appendTail(sb);
        t = sb.toString();
        t = EMOJI.matcher(t).replaceAll("");
        t = t.replaceAll("[*`#_~]+", "");
        t = t.replaceAll("\\[[^\\]]*\\]", "");
        if (!(t.contains("<laugh>") || t.contains("<breath>") || t.contains("<sigh>"))) {
            java.util.regex.Matcher lm = LAUGH.matcher(t);
            if (lm.find()) {
                t = lm.replaceFirst(" <laugh> ");
                t = LAUGH.matcher(t).replaceAll(" ");             // 남은 웃음 글자(ㅋㅋㅋ 등)는 "크크크"로 읽히니 지운다
            } else {
                java.util.regex.Matcher sm = SIGH.matcher(t);
                if (sm.find()) t = sm.replaceFirst("<sigh> ");
                else {
                    java.util.regex.Matcher hm = HESITATE.matcher(t);
                    if (hm.find()) t = hm.replaceFirst(java.util.regex.Matcher.quoteReplacement("<breath> " + hm.group(1) + ", "));
                }
            }
        }
        // 같은 태그가 여러 번이면 첫 번째만
        java.util.regex.Matcher om = java.util.regex.Pattern.compile("<(?:laugh|breath|sigh)>").matcher(t);
        StringBuffer ob = new StringBuffer(); java.util.HashSet<String> seen = new java.util.HashSet<>();
        while (om.find()) om.appendReplacement(ob, seen.add(om.group()) ? java.util.regex.Matcher.quoteReplacement(om.group()) : "");
        om.appendTail(ob);
        return ob.toString().replaceAll("\\s+", " ").trim();
    }

    /** exe 판과 같은 전처리(간략): NFKD 정규화, 지원하지 않는 문자 제거, 언어 토큰 부착. */
    private String preprocess(String text, String lang) {
        // 허용 표현 태그(<laugh>·<breath>·<sigh>)는 NFKD 와 문자 필터를 거치지 않게 자리표시자로 빼 두었다가 되돌린다(모델이 태그를 소리로 낸다).
        String vt = voiceText(text);
        java.util.ArrayList<String> tags = new java.util.ArrayList<>();
        java.util.regex.Matcher tm = java.util.regex.Pattern.compile("<(?:laugh|breath|sigh)>").matcher(vt);
        StringBuffer hold = new StringBuffer();
        while (tm.find()) { tags.add(tm.group()); tm.appendReplacement(hold, "\u0001" + (tags.size() - 1) + "\u0002"); }
        tm.appendTail(hold);
        String t = Normalizer.normalize(hold.toString(), Normalizer.Form.NFKD);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\u0001' || c == '\u0002' || (c >= '0' && c <= '9' && sb.length() > 0 && sb.charAt(sb.length() - 1) == '\u0001')) { sb.append(c); continue; }
            if (c == '<' || c == '>') continue;
            if (c < 0x10000 && indexer != null && indexer[c] >= 0) sb.append(c);
            else if (Character.isWhitespace(c)) sb.append(' ');
        }
        String s = sb.toString();
        for (int i = 0; i < tags.size(); i++) s = s.replace("\u0001" + i + "\u0002", tags.get(i));
        s = s.replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) return "";
        if (!s.matches(".*[.!?。？！]$")) s = s + ".";
        return "<" + lang + ">" + s + "</" + lang + ">";
    }

    private int[] tokenize(String s) {
        java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int idx = c < indexer.length ? indexer[c] : -1;
            if (idx >= 0) out.add(idx);
        }
        int[] r = new int[out.size()];
        for (int i = 0; i < r.length; i++) r[i] = out.get(i);
        return r;
    }

    private static String readText(File f) throws Exception {
        try (InputStream in = new java.io.FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    private static void download(String url, File dest) throws Exception {
        File tmp = new File(dest.getPath() + ".part");
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code != 200) throw new java.io.IOException("다운로드 실패 " + code + " " + url);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        if (!tmp.renameTo(dest)) throw new java.io.IOException("파일 저장 실패 " + dest);
    }
}
