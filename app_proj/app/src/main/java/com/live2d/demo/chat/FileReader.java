package com.live2d.demo.chat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * AI 가 쓰는 '파일 리더': 올린 파일의 내용을 글자로 바꿔 돌려준다 (exe 의 file_reader.py 와 같은 역할).
 * JVM 표준 라이브러리만 쓴다(안드로이드·시험 환경 모두 동작). 이미지·오디오·영상은 멀티모달로 따로 보내고,
 * PDF 는 앱 쪽에서 페이지 이미지로 바꿔 보낸다(여기서는 안내 문구만).
 */
public final class FileReader {
    private FileReader() { }

    public static final int MAX_CHARS = 12000;

    private static final Set<String> IMAGE = set("png jpg jpeg gif webp bmp heic heif tif tiff avif");
    private static final Set<String> VIDEO = set("mp4 mov mkv avi webm m4v 3gp wmv flv mpeg mpg");
    private static final Set<String> AUDIO = set("mp3 wav m4a aac ogg oga opus flac wma amr aiff");

    private static Set<String> set(String s) { return new HashSet<>(Arrays.asList(s.split(" "))); }

    public static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    /** image | video | audio | file */
    public static String kindOf(String name) {
        String e = ext(name);
        if (IMAGE.contains(e)) return "image";
        if (VIDEO.contains(e)) return "video";
        if (AUDIO.contains(e)) return "audio";
        return "file";
    }

    public static String humanSize(long n) {
        double v = n;
        String[] u = {"B", "KB", "MB", "GB"};
        int i = 0;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return i == 0 ? (long) v + "B" : String.format(Locale.US, "%.1f%s", v, u[i]);
    }

    public static String mimeOf(String name) {
        switch (ext(name)) {
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "bmp": return "image/bmp";
            case "heic": return "image/heic";
            case "heif": return "image/heif";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "m4a": return "audio/mp4";
            case "aac": return "audio/aac";
            case "ogg": case "oga": case "opus": return "audio/ogg";
            case "flac": return "audio/flac";
            case "mp4": case "m4v": return "video/mp4";
            case "mov": return "video/quicktime";
            case "webm": return "video/webm";
            case "3gp": return "video/3gpp";
            case "pdf": return "application/pdf";
            default: return "application/octet-stream";
        }
    }

    // ---------------------------------------------------------------- 글자 판별
    static String decode(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xff) == 0xEF && (b[1] & 0xff) == 0xBB && (b[2] & 0xff) == 0xBF)
            return new String(b, 3, b.length - 3, StandardCharsets.UTF_8);
        if (b.length >= 2 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xFE) return new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE);
        if (b.length >= 2 && (b[0] & 0xff) == 0xFE && (b[1] & 0xff) == 0xFF) return new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE);
        String u = new String(b, StandardCharsets.UTF_8);
        if (u.indexOf('\uFFFD') < 0) return u;
        try { return new String(b, Charset.forName("EUC-KR")); } catch (Exception e) { return u; }   // 한국어 옛 문서
    }

    static boolean looksBinary(byte[] b) {
        int n = Math.min(b.length, 4096), bad = 0;
        if (n == 0) return false;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xff;
            if (c == 0) return true;
            if (c < 9 || (c > 13 && c < 32)) bad++;
        }
        return bad * 20 > n;      // 제어문자가 5% 넘으면 바이너리
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    // ---------------------------------------------------------------- XML/HTML 에서 글자 뽑기
    static String stripTags(String s) {
        s = s.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?i)</(p|div|br|tr|li|h[1-6]|text:p|w:p|a:p)\\s*>", "\n").replaceAll("(?i)<br\\s*/?>", "\n");
        s = s.replaceAll("<[^>]+>", " ");
        s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\n\\s*\\n+", "\n\n");
        return s.trim();
    }

    // ---------------------------------------------------------------- ZIP 계열 (docx xlsx pptx odt ods odp epub hwpx zip)
    static String readZipText(File f, String kind) throws Exception {
        try (ZipFile z = new ZipFile(f)) {
            StringBuilder sb = new StringBuilder();
            List<String> names = new ArrayList<>();
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) names.add(en.nextElement().getName());
            switch (kind) {
                case "docx": return stripTags(entry(z, "word/document.xml"));
                case "odt": case "ods": case "odp": return stripTags(entry(z, "content.xml"));
                case "hwpx": {
                    StringBuilder h = new StringBuilder();
                    java.util.Collections.sort(names);
                    for (String n : names) if (n.startsWith("Contents/section") && n.endsWith(".xml")) h.append(stripTags(entry(z, n))).append("\n");
                    return h.toString().trim();
                }
                case "xlsx": return readXlsx(z, names);
                case "pptx": {
                    java.util.Collections.sort(names, numericAware());
                    for (String n : names) if (n.matches("ppt/slides/slide\\d+\\.xml")) {
                        String num = n.replaceAll("\\D+", "");          // 파일 이름의 번호가 곧 슬라이드 번호
                        sb.append("--- 슬라이드 ").append(num).append(" ---\n").append(stripTags(entry(z, n))).append("\n");
                    }
                    return sb.toString().trim();
                }
                case "epub": {
                    for (String n : names) if (n.matches("(?i).*\\.(x?html?)$")) sb.append(stripTags(entry(z, n))).append("\n\n");
                    return sb.toString().trim();
                }
                default: { // 일반 zip: 목록
                    sb.append("[압축 파일: 항목 ").append(names.size()).append("개]\n");
                    int shown = 0;
                    for (String n : names) {
                        ZipEntry e = z.getEntry(n);
                        sb.append("- ").append(e.isDirectory() ? (n.endsWith("/") ? n.substring(0, n.length() - 1) : n) + "/" : n + " (" + humanSize(e.getSize()) + ")").append("\n");   // zip 의 폴더 항목 이름은 이미 / 로 끝난다
                        if (++shown >= 300) { sb.append("… 이하 생략\n"); break; }
                    }
                    sb.append("안의 파일 하나를 읽으려면 read_uploaded_zip_member(name, member) 를 쓰세요.");
                    return sb.toString();
                }
            }
        }
    }

    private static java.util.Comparator<String> numericAware() {
        return new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                Matcher x = Pattern.compile("\\d+").matcher(a), y = Pattern.compile("\\d+").matcher(b);
                if (x.find() && y.find()) return Integer.compare(Integer.parseInt(x.group()), Integer.parseInt(y.group()));
                return a.compareTo(b);
            }
        };
    }

    private static String entry(ZipFile z, String name) throws Exception {
        ZipEntry e = z.getEntry(name);
        if (e == null) return "";
        try (InputStream in = z.getInputStream(e)) { return new String(readAll(in), StandardCharsets.UTF_8); }
    }

    private static String readXlsx(ZipFile z, List<String> names) throws Exception {
        List<String> shared = new ArrayList<>();
        String ss = entry(z, "xl/sharedStrings.xml");
        Matcher si = Pattern.compile("(?is)<si>(.*?)</si>").matcher(ss);
        while (si.find()) shared.add(stripTags(si.group(1)).replace("\n", " "));
        StringBuilder sb = new StringBuilder();
        java.util.Collections.sort(names, numericAware());
        int sheet = 0;
        for (String n : names) {
            if (!n.matches("xl/worksheets/sheet\\d+\\.xml")) continue;
            sb.append("--- 시트 ").append(++sheet).append(" ---\n");
            String xml = entry(z, n);
            Matcher row = Pattern.compile("(?is)<row[^>]*>(.*?)</row>").matcher(xml);
            int rows = 0;
            while (row.find() && rows++ < 500) {
                Matcher c = Pattern.compile("(?is)<c([^>]*?)(?:/>|>(.*?)</c>)").matcher(row.group(1));
                List<String> cells = new ArrayList<>();
                while (c.find()) {
                    String attrs = c.group(1), inner = c.group(2) == null ? "" : c.group(2);
                    Matcher v = Pattern.compile("(?is)<v>(.*?)</v>").matcher(inner);
                    String val = v.find() ? v.group(1) : "";
                    if (attrs.contains("t=\"s\"") && !val.isEmpty()) {
                        try { val = shared.get(Integer.parseInt(val.trim())); } catch (Exception ignore) { }
                    } else if (attrs.contains("t=\"inlineStr\"")) val = stripTags(inner);
                    cells.add(val);
                }
                sb.append(String.join("\t", cells)).append("\n");
            }
        }
        return sb.toString().trim();
    }

    /** zip 안의 항목 하나 읽기 (글자로 읽히는 것만). */
    public static String readZipMember(File f, String member, int length) {
        try (ZipFile z = new ZipFile(f)) {
            ZipEntry e = z.getEntry(member);
            if (e == null) {                     // 이름 일부로도 찾는다
                for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                    ZipEntry x = en.nextElement();
                    if (x.getName().endsWith(member)) { e = x; break; }
                }
            }
            if (e == null) return "압축 파일 안에 '" + member + "' 이(가) 없어요.";
            if (e.getSize() > 30L * 1024 * 1024) return "항목이 너무 커요(" + humanSize(e.getSize()) + ").";
            try (InputStream in = z.getInputStream(e)) {
                byte[] b = readAll(in);
                if (looksBinary(b)) return "[" + member + "] 은(는) 글자 파일이 아니에요(" + humanSize(b.length) + ", " + kindOf(member) + ").";
                String t = decode(b);
                return t.length() > length ? t.substring(0, length) + "\n… (" + t.length() + "자 중 앞부분)" : t;
            }
        } catch (Exception ex) {
            return "압축 항목을 읽지 못했어요: " + ex.getClass().getSimpleName();
        }
    }

    // ---------------------------------------------------------------- CSV
    static String readCsv(String text, char delim) {
        StringBuilder sb = new StringBuilder();
        String[] lines = text.split("\\r?\\n");
        int shown = Math.min(lines.length, 200);
        for (int i = 0; i < shown; i++) sb.append(lines[i].replace(delim, '\t')).append("\n");
        if (lines.length > shown) sb.append("… 전체 ").append(lines.length).append("줄 중 앞 ").append(shown).append("줄");
        return sb.toString().trim();
    }

    // ---------------------------------------------------------------- 진입점
    /** 파일을 글자로 읽는다. start/length 로 이어 읽을 수 있다. 읽을 수 없는 형식이면 이유를 돌려준다. */
    public static String read(File f, int start, int length) {
        if (length <= 0) length = MAX_CHARS;
        if (start < 0) start = 0;
        String name = f.getName(), e = ext(name);
        String kind = kindOf(name);
        try {
            if (kind.equals("image")) return "[이미지 파일 " + name + "] 이미지는 대화에 첨부하면 AI 가 직접 봅니다. (글자 읽기 대상이 아니에요)";
            if (kind.equals("audio")) return "[오디오 파일 " + name + "] 오디오는 대화에 첨부하면 AI 가 직접 듣습니다.";
            if (kind.equals("video")) return "[영상 파일 " + name + "] 영상은 대화에 첨부하면 AI 가 프레임과 소리로 이해합니다.";
            if (e.equals("pdf")) return "[PDF " + name + "] PDF 는 대화에 첨부하면 페이지 이미지로 바꿔 AI 가 직접 봅니다.";
            String body;
            switch (e) {
                case "docx": case "xlsx": case "pptx": case "odt": case "ods": case "odp": case "epub": case "hwpx":
                    body = readZipText(f, e); break;
                case "zip": case "jar": case "apk":
                    body = readZipText(f, "zip"); break;
                case "csv": body = readCsv(decode(Files.readAllBytes(f.toPath())), ','); break;
                case "tsv": body = readCsv(decode(Files.readAllBytes(f.toPath())), '\t'); break;
                case "html": case "htm": case "xml": case "svg": case "rtf":
                    body = stripTags(decode(Files.readAllBytes(f.toPath()))); break;
                default: {
                    byte[] b = Files.readAllBytes(f.toPath());
                    if (looksBinary(b)) return "[" + name + "] 글자로 읽을 수 없는 바이너리 파일이에요(" + humanSize(b.length) + "). 형식: ."
                            + (e.isEmpty() ? "(없음)" : e);
                    body = decode(b);
                }
            }
            if (body.isEmpty()) return "[" + name + "] 읽을 수 있는 글자가 없어요.";
            int total = body.length();
            if (start >= total) return "[" + name + "] 시작 위치(" + start + ")가 전체 길이(" + total + "자)를 넘었어요.";
            int end = Math.min(total, start + length);
            String out = body.substring(start, end);
            if (end < total) out += "\n… (전체 " + total + "자 중 " + start + "~" + end + ". 이어서 읽으려면 start=" + end + " 로 다시 부르세요)";
            return out;
        } catch (Exception ex) {
            return "[" + name + "] 읽지 못했어요: " + ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : " " + ex.getMessage());
        }
    }
}
