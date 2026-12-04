package com.live2d.demo.chat.tools;

import com.live2d.demo.chat.Tool;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 파일 관리 도구 7개(데스크톱 LangChain FileManagementToolkit 과 같은 이름·인자). 작업 폴더 밖으로는 나갈 수 없다. */
public final class FileTools {
    private FileTools() { }

    /**
     * 경로를 해석한다. 상대 경로는 작업 폴더(root) 기준, 절대 경로(/storage/emulated/0/Download/a.txt 등)는 그대로 쓴다.
     * 사용자 요청에 따라 폰의 모든 파일에 접근할 수 있다(앱 설정에서 '모든 파일 액세스'를 허용해야 앱 밖 파일이 보인다).
     * 쓰기·삭제는 OS 핵심 영역(/system, /proc, /dev, /sys, /vendor, /apex, /data 중 다른 앱 폴더)을 막는다. 읽기는 막지 않는다.
     */
    static File resolve(File root, String rel) throws IOException {
        if (rel == null || rel.trim().isEmpty()) rel = ".";
        rel = rel.trim();
        if (rel.equals("~") || rel.startsWith("~/")) rel = "/storage/emulated/0" + rel.substring(1);       // ~ = 내 저장공간
        File f = rel.startsWith("/") ? new File(rel) : new File(root, rel);
        return f.getCanonicalFile();
    }

    private static final String[] PROTECTED = {"/system", "/proc", "/dev", "/sys", "/vendor", "/apex", "/product", "/odm", "/boot", "/etc"};

    /** 쓰기·삭제·이동 대상이 안전한지: OS 핵심 영역이거나, 다른 앱의 /data 폴더(접근도 안 되지만)면 막는다. */
    static void checkWritable(File root, File f) throws IOException {
        String p = f.getCanonicalPath();
        for (String bad : PROTECTED) if (p.equals(bad) || p.startsWith(bad + "/")) throw new IOException("시스템 영역은 바꿀 수 없어요: " + p);
        if ((p.startsWith("/data/") || p.equals("/data")) && !p.startsWith(root.getCanonicalPath())
                && !p.startsWith("/data/data/" + System.getProperty("user.name", "")))
            if (!p.startsWith(root.getParentFile().getCanonicalPath())) throw new IOException("다른 앱의 데이터 영역은 바꿀 수 없어요: " + p);
        String rootPath = root.getCanonicalPath();
        if (p.equals("/") || p.equals("/storage") || p.equals("/storage/emulated") || p.equals("/storage/emulated/0") || p.equals(rootPath))
            throw new IOException("가장 바깥 폴더는 바꿀 수 없어요: " + p);
    }

    /** 사람에게 보여 줄 짧은 경로(작업 폴더 안이면 상대 경로, 아니면 전체 경로). */
    static String shown(File root, File f) {
        try {
            String rp = root.getCanonicalPath() + File.separator, p = f.getCanonicalPath();
            return p.startsWith(rp) ? p.substring(rp.length()) : p;
        } catch (IOException e) { return f.getPath(); }
    }

    public static List<Tool> build(final File root) {
        root.mkdirs();
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("read_file", "폰 안의 텍스트 파일을 읽는다. 경로는 작업 폴더 기준 상대 경로이거나 /storage/emulated/0/Download/a.txt 같은 전체 경로.", "file_path:string:읽을 파일 경로:required") {
            public String run(JSONObject a) throws Exception {
                File f = resolve(root, str(a, "file_path", ""));
                if (!f.isFile()) return "오류: 파일이 없어요: " + f.getName();
                if (f.length() > 2_000_000) return "오류: 파일이 너무 커요(" + f.length() + "바이트). 올린 파일이면 read_uploaded_file 로 나눠 읽을 수 있어요.";
                return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            }
        });
        t.add(new Schema("write_file", "폰 안에 텍스트 파일을 쓴다(없으면 만든다). append=true 면 뒤에 덧붙인다. 전체 경로 가능.",
                "file_path:string:쓸 파일 경로:required", "text:string:파일에 쓸 내용:required", "append:boolean:true 면 이어 붙임") {
            public String run(JSONObject a) throws Exception {
                File f = resolve(root, str(a, "file_path", ""));
                checkWritable(root, f);
                File parent = f.getParentFile(); if (parent != null) parent.mkdirs();
                try (FileOutputStream o = new FileOutputStream(f, a.optBoolean("append", false))) { o.write(str(a, "text", "").getBytes(StandardCharsets.UTF_8)); }
                return "파일에 썼어요: " + shown(root, f) + " (" + f.length() + "바이트)";
            }
        });
        t.add(new Schema("list_directory", "폴더의 파일·폴더 목록을 보여 준다. 비우면 작업 폴더. /storage/emulated/0 이 내 저장공간(다운로드·사진·문서 등).", "dir_path:string:폴더 경로(비우면 작업 폴더)") {
            public String run(JSONObject a) throws Exception {
                File d = resolve(root, str(a, "dir_path", "."));
                if (!d.isDirectory()) return "오류: 폴더가 없어요: " + str(a, "dir_path", ".");
                File[] fs = d.listFiles();
                if (fs == null) return "오류: 이 폴더를 읽을 수 없어요. 앱 설정에서 '모든 파일 액세스'를 허용했는지 확인해 주세요: " + d.getPath();
                if (fs.length == 0) return "(비어 있음)";
                Arrays.sort(fs);
                StringBuilder sb = new StringBuilder();
                for (File f : fs) sb.append(f.isDirectory() ? "[폴더] " : "").append(f.getName()).append(f.isFile() ? " (" + f.length() + "B)" : "").append("\n");
                return sb.toString().trim();
            }
        });
        t.add(new Schema("file_search", "폴더 안(하위 폴더 포함)에서 파일 이름 패턴(*, ? 사용 가능)으로 찾는다. 폰 전체 가능.", "dir_path:string:찾을 폴더", "pattern:string:파일명 패턴 예: *.txt:required") {
            public String run(JSONObject a) throws Exception {
                File d = resolve(root, str(a, "dir_path", "."));
                String glob = str(a, "pattern", "*");
                String rx = glob.replace(".", "\\.").replace("*", ".*").replace("?", ".");
                List<String> found = new ArrayList<>();
                walk(d, root, rx, found);
                if (found.isEmpty()) return "찾은 파일이 없어요.";
                return String.join("\n", found.subList(0, Math.min(found.size(), 200)));
            }
        });
        t.add(new Schema("copy_file", "파일을 복사한다. 폰 어디든 가능.", "source_path:string:원본:required", "destination_path:string:복사본 경로:required") {
            public String run(JSONObject a) throws Exception {
                File s = resolve(root, str(a, "source_path", "")), d = resolve(root, str(a, "destination_path", ""));
                if (!s.isFile()) return "오류: 원본 파일이 없어요.";
                checkWritable(root, d);
                if (d.getParentFile() != null) d.getParentFile().mkdirs();
                Files.copy(s.toPath(), d.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return "복사했어요: " + shown(root, s) + " -> " + shown(root, d);
            }
        });
        t.add(new Schema("move_file", "파일을 옮기거나 이름을 바꾼다. 폰 어디든 가능.", "source_path:string:원본:required", "destination_path:string:새 경로:required") {
            public String run(JSONObject a) throws Exception {
                File s = resolve(root, str(a, "source_path", "")), d = resolve(root, str(a, "destination_path", ""));
                if (!s.exists()) return "오류: 원본이 없어요.";
                checkWritable(root, s); checkWritable(root, d);
                if (d.getParentFile() != null) d.getParentFile().mkdirs();
                Files.move(s.toPath(), d.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return "옮겼어요: " + shown(root, s) + " -> " + shown(root, d);
            }
        });
        t.add(new Schema("file_delete", "파일을 지운다(폴더는 지우지 않는다). 되돌릴 수 없으니 사용자가 요청했을 때만.", "file_path:string:지울 파일:required") {
            public String run(JSONObject a) throws Exception {
                File f = resolve(root, str(a, "file_path", ""));
                if (f.isDirectory()) return "오류: 폴더는 지우지 않아요.";
                if (!f.exists()) return "오류: 파일이 없어요.";
                checkWritable(root, f);
                return f.delete() ? "지웠어요: " + f.getName() : "오류: 지우지 못했어요.";
            }
        });
        return t;
    }

    private static void walk(File d, File root, String rx, List<String> out) throws IOException {
        walk(d, root, rx, out, 0);
    }

    private static void walk(File d, File root, String rx, List<String> out, int depth) throws IOException {
        if (depth > 12) return;                                   // 너무 깊은 폴더·순환 링크 방지
        File[] fs = d.listFiles(); if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (out.size() >= 500) return;
            if (f.isDirectory() && !java.nio.file.Files.isSymbolicLink(f.toPath())) walk(f, root, rx, out, depth + 1);
            else if (f.getName().matches(rx)) out.add(shown(root, f));
        }
    }
}
