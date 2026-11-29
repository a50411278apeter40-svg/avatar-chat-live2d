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

    /** root 밖으로 벗어나는 경로(.. 이나 심볼릭 링크)를 막는다. */
    static File resolve(File root, String rel) throws IOException {
        if (rel == null) rel = "";
        File f = rel.startsWith("/") ? new File(rel) : new File(root, rel);
        String rootPath = root.getCanonicalPath();
        String p = f.getCanonicalPath();
        if (!p.equals(rootPath) && !p.startsWith(rootPath + File.separator))
            throw new IOException("작업 폴더 밖은 접근할 수 없어요: " + rel);
        return f;
    }

    public static List<Tool> build(final File root) {
        root.mkdirs();
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("read_file", "작업 폴더의 텍스트 파일을 읽는다.", "file_path:string:읽을 파일 경로:required") {
            public String run(JSONObject a) throws Exception {
                File f = resolve(root, str(a, "file_path", ""));
                if (!f.isFile()) return "오류: 파일이 없어요: " + f.getName();
                if (f.length() > 2_000_000) return "오류: 파일이 너무 커요(" + f.length() + "바이트)";
                return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            }
        });
        t.add(new Schema("write_file", "작업 폴더에 텍스트 파일을 쓴다(없으면 만든다). append=true 면 뒤에 덧붙인다.",
                "file_path:string:쓸 파일 경로:required", "text:string:파일에 쓸 내용:required", "append:boolean:true 면 이어 붙임") {
            public String run(JSONObject a) throws Exception {
                File f = resolve(root, str(a, "file_path", ""));
                File parent = f.getParentFile(); if (parent != null) parent.mkdirs();
                try (FileOutputStream o = new FileOutputStream(f, a.optBoolean("append", false))) { o.write(str(a, "text", "").getBytes(StandardCharsets.UTF_8)); }
                return "파일에 썼어요: " + f.getName() + " (" + f.length() + "바이트)";
            }
        });
        t.add(new Schema("list_directory", "작업 폴더 안 폴더의 파일·폴더 목록을 보여 준다. 비우면 작업 폴더 전체.", "dir_path:string:폴더 경로(비우면 작업 폴더)") {
            public String run(JSONObject a) throws Exception {
                File d = resolve(root, str(a, "dir_path", "."));
                if (!d.isDirectory()) return "오류: 폴더가 없어요: " + str(a, "dir_path", ".");
                File[] fs = d.listFiles(); if (fs == null || fs.length == 0) return "(비어 있음)";
                Arrays.sort(fs);
                StringBuilder sb = new StringBuilder();
                for (File f : fs) sb.append(f.isDirectory() ? "[폴더] " : "").append(f.getName()).append(f.isFile() ? " (" + f.length() + "B)" : "").append("\n");
                return sb.toString().trim();
            }
        });
        t.add(new Schema("file_search", "폴더 안에서 파일 이름 패턴(*, ? 사용 가능)으로 찾는다.", "dir_path:string:찾을 폴더", "pattern:string:파일명 패턴 예: *.txt:required") {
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
        t.add(new Schema("copy_file", "파일을 복사한다.", "source_path:string:원본:required", "destination_path:string:복사본 경로:required") {
            public String run(JSONObject a) throws Exception {
                File s = resolve(root, str(a, "source_path", "")), d = resolve(root, str(a, "destination_path", ""));
                if (!s.isFile()) return "오류: 원본 파일이 없어요.";
                if (d.getParentFile() != null) d.getParentFile().mkdirs();
                Files.copy(s.toPath(), d.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return "복사했어요: " + s.getName() + " -> " + d.getName();
            }
        });
        t.add(new Schema("move_file", "파일을 옮기거나 이름을 바꾼다.", "source_path:string:원본:required", "destination_path:string:새 경로:required") {
            public String run(JSONObject a) throws Exception {
                File s = resolve(root, str(a, "source_path", "")), d = resolve(root, str(a, "destination_path", ""));
                if (!s.exists()) return "오류: 원본이 없어요.";
                if (d.getParentFile() != null) d.getParentFile().mkdirs();
                Files.move(s.toPath(), d.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return "옮겼어요: " + s.getName() + " -> " + d.getName();
            }
        });
        t.add(new Schema("file_delete", "파일을 지운다(폴더는 지우지 않는다).", "file_path:string:지울 파일:required") {
            public String run(JSONObject a) throws Exception {
                File f = resolve(root, str(a, "file_path", ""));
                if (f.isDirectory()) return "오류: 폴더는 지우지 않아요.";
                if (!f.exists()) return "오류: 파일이 없어요.";
                return f.delete() ? "지웠어요: " + f.getName() : "오류: 지우지 못했어요.";
            }
        });
        return t;
    }

    private static void walk(File d, File root, String rx, List<String> out) throws IOException {
        File[] fs = d.listFiles(); if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (out.size() >= 500) return;
            if (f.isDirectory()) walk(f, root, rx, out);
            else if (f.getName().matches(rx)) out.add(root.toURI().relativize(f.toURI()).getPath());
        }
    }
}
