package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 대화에 올린 파일 (exe 의 attachments.py 와 같은 규칙).
 *  - 파일은 대화 폴더의 files/ 로 복사해 보관한다(원본이 지워져도 기록·미리보기가 유지된다).
 *  - 이미지/영상/오디오는 멀티모달(inlineData)로 사용자 메시지에 직접 넣는다.
 *  - 그 밖의 파일(PDF 제외)은 경로만 안내하고, AI 가 read_uploaded_file 도구(FileReader)로 읽는다.
 *  - PDF 는 페이지를 이미지로 바꿔 멀티모달로 넣는다(안드로이드 PdfRenderer, MediaDecoder 가 담당).
 * 로그에는 base64 를 넣지 않고 메타(이름·종류·크기)만 저장한다. 모델에 보낼 때 파일을 읽어 블록을 만든다.
 */
public final class Attachments {
    private Attachments() { }

    public static final long MAX_UPLOAD_BYTES = 200L * 1024 * 1024;     // 파일 하나 최대 200MB
    public static final long MAX_INLINE_BYTES = 18L * 1024 * 1024;      // 한 요청에 직접 실어 보낼 수 있는 크기(Gemini 20MB 제한 여유)

    /** 안드로이드 전용 변환(영상 프레임·PDF 페이지). 시험 환경에서는 null 이어도 된다. */
    public interface MediaDecoder {
        /** 영상에서 균등 간격으로 JPEG 프레임을 최대 max 장 뽑는다. */
        List<byte[]> videoFrames(File video, int max) throws Exception;
        /** 영상의 소리를 뽑는다(재인코딩 없이 m4a 로 다시 담는다). 소리가 없으면 null. 형식은 {@link #videoAudioMime()} */
        byte[] videoAudio(File video) throws Exception;
        /** videoAudio 가 돌려주는 데이터의 MIME (안드로이드: audio/mp4, 시험용: audio/wav). */
        String videoAudioMime();
        /** PDF 앞쪽 페이지를 JPEG 로 그린다. */
        List<byte[]> pdfPages(File pdf, int max) throws Exception;
        /** 미리보기용 썸네일(JPEG, 긴 변 size). 만들 수 없으면 null. */
        byte[] thumbnail(File f, String kind, int size) throws Exception;
    }

    public static String now() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(new Date()); }

    static String safeName(String name) {
        String n = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim().replaceAll("^[ .]+|[ .]+$", "");
        if (n.isEmpty()) n = "file";
        return n.length() > 120 ? n.substring(0, 120) : n;
    }

    /** in 을 filesDir 로 복사하고 메타를 돌려준다. 같은 이름이면 번호를 붙인다. */
    public static JSONObject save(InputStream in, String displayName, File filesDir) throws Exception {
        filesDir.mkdirs();
        String name = safeName(displayName);
        File dst = new File(filesDir, name);
        int n = 1;
        String stem = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { stem = name.substring(0, dot); ext = name.substring(dot); }
        while (dst.exists()) dst = new File(filesDir, stem + "_" + (n++) + ext);
        long size = 0;
        try (FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) {
                size += r;
                if (size > MAX_UPLOAD_BYTES) { out.close(); dst.delete(); throw new IllegalArgumentException("파일이 너무 커요. 200MB 이하만 올릴 수 있어요."); }
                out.write(buf, 0, r);
            }
        } catch (Exception e) { dst.delete(); throw e; }
        return meta(dst, size);
    }

    public static JSONObject save(File src, File filesDir) throws Exception {
        if (!src.isFile()) throw new java.io.FileNotFoundException("파일이 없어요: " + src.getName());
        try (InputStream in = Files.newInputStream(src.toPath())) { return save(in, src.getName(), filesDir); }
    }

    static JSONObject meta(File f, long size) throws Exception {
        return new JSONObject().put("name", f.getName()).put("path", f.getAbsolutePath()).put("size", size)
                .put("kind", FileReader.kindOf(f.getName())).put("t", now());
    }

    // ---------------------------------------------------------------- 모델 입력 블록
    private static JSONObject text(String s) throws Exception { return new JSONObject().put("text", s); }

    private static JSONObject inline(String mime, byte[] data) throws Exception {
        return new JSONObject().put("inlineData", new JSONObject().put("mimeType", mime)
                .put("data", java.util.Base64.getEncoder().encodeToString(data)));
    }

    /** 첨부 하나를 Gemini 파트 배열로. 실패하면 사유를 글자 파트로 돌려준다(AI 가 알아서 안내할 수 있게). */
    public static List<JSONObject> parts(JSONObject att, MediaDecoder dec) {
        List<JSONObject> out = new ArrayList<>();
        File f = new File(att.optString("path"));
        String name = att.optString("name", f.getName());
        String kind = att.optString("kind", FileReader.kindOf(name));
        long size = att.optLong("size", f.length());
        String head = "[업로드한 파일: " + name + " (" + FileReader.humanSize(size) + ", " + kind + ")]";
        try {
            if (!f.isFile()) { out.add(text(head + " (파일이 지워져서 볼 수 없어요)")); return out; }
            boolean pdf = FileReader.ext(name).equals("pdf");
            if (kind.equals("image")) {
                if (f.length() > MAX_INLINE_BYTES) { out.add(text(head + " (이미지가 너무 커서 보내지 못했어요)")); return out; }
                out.add(text(head));
                out.add(inline(FileReader.mimeOf(name), Files.readAllBytes(f.toPath())));
            } else if (kind.equals("audio")) {
                if (f.length() > MAX_INLINE_BYTES) { out.add(text(head + " (오디오가 너무 길어서 보내지 못했어요. 18MB 이하만 가능해요)")); return out; }
                out.add(text(head));
                out.add(inline(FileReader.mimeOf(name), Files.readAllBytes(f.toPath())));
            } else if (kind.equals("video")) {
                if (dec == null) { out.add(text(head + " (이 환경에서는 영상을 풀 수 없어요)")); return out; }
                List<byte[]> frames = dec.videoFrames(f, 8);
                out.add(text(head + " 영상에서 균등 간격으로 뽑은 프레임 " + frames.size() + "장" + (frames.isEmpty() ? "" : "과 소리") + "예요."));
                for (int i = 0; i < frames.size(); i++) {
                    out.add(text("프레임 " + (i + 1) + "/" + frames.size()));
                    out.add(inline("image/jpeg", frames.get(i)));
                }
                byte[] snd = dec.videoAudio(f);
                if (snd != null && snd.length > 0 && snd.length <= MAX_INLINE_BYTES) out.add(inline(dec.videoAudioMime(), snd));
            } else if (pdf) {
                if (dec == null) { out.add(text(head + " (이 환경에서는 PDF 를 그릴 수 없어요)")); return out; }
                List<byte[]> pages = dec.pdfPages(f, 6);
                out.add(text(head + " PDF 앞쪽 " + pages.size() + "쪽을 이미지로 바꿨어요. 더 많은 쪽이 필요하면 사용자에게 말해 달라고 하세요."));
                for (int i = 0; i < pages.size(); i++) { out.add(text("PDF " + (i + 1) + "쪽")); out.add(inline("image/jpeg", pages.get(i))); }
            } else {
                out.add(text(head + " 이 파일은 read_uploaded_file(name='" + name + "') 도구로 읽을 수 있어요."));
            }
        } catch (Exception e) {
            out.clear();
            try {
                out.add(text(head + " (멀티모달 변환 실패: " + e.getClass().getSimpleName() + ". read_uploaded_file 도구로 정보를 확인하세요.)"));
            } catch (Exception ignore) { }
        }
        return out;
    }

    /** 사용자 메시지의 Gemini 파트 배열: [글자, 첨부 블록...]. */
    public static JSONArray messageParts(String userText, List<JSONObject> atts, MediaDecoder dec) {
        JSONArray a = new JSONArray();
        try {
            a.put(text(userText == null || userText.trim().isEmpty() ? "(첨부 파일을 확인해 주세요)" : userText));
            for (JSONObject att : atts) for (JSONObject p : parts(att, dec)) a.put(p);
        } catch (Exception ignore) { }
        return a;
    }

    public static String describe(JSONObject att) {
        return att.optString("name") + " (" + FileReader.humanSize(att.optLong("size")) + ")";
    }
}
