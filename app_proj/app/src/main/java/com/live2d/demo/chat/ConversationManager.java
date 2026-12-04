package com.live2d.demo.chat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * ChatGPT 처럼 여러 개의 대화를 나눠 저장·전환·삭제한다 (exe 의 conversations.py 와 같은 구조).
 *
 *   history/index.json          : 대화 목록과 현재 대화 id
 *   history/c_&lt;id&gt;/        : 대화 하나 = ChatStore 폴더 (log.jsonl, state.json)
 *   history/c_&lt;id&gt;/files/  : 이 대화에 올린 파일 원본
 *   history/c_&lt;id&gt;/meta.json
 *
 * 예전 단일 대화(history/log.jsonl, state.json)는 처음 실행할 때 '이전 대화' 로 옮긴다(원본은 지우지 않는다).
 */
public class ConversationManager {
    public static class Item {
        public final String id;
        public String title;
        public String created;
        public String updated;
        public int count;
        public long order;
        Item(String id, String title, String created, String updated, int count, long order) {
            this.id = id; this.title = title; this.created = created; this.updated = updated; this.count = count; this.order = order;
        }
    }

    private final File root;
    private final List<Item> items = new ArrayList<>();
    private String currentId = "";

    public ConversationManager(File root) {
        this.root = root;
        root.mkdirs();
        loadIndex();
        migrateLegacy();
        if (items.isEmpty()) newConversation("새 대화");
        if (get(currentId) == null) currentId = sorted().get(0).id;
        saveIndex();
    }

    private static String now() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(new Date()); }

    // ---------------------------------------------------------------- 색인
    private void loadIndex() {
        items.clear();
        File f = new File(root, "index.json");
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            currentId = o.optString("current", "");
            JSONArray a = o.optJSONArray("items");
            if (a != null) for (int i = 0; i < a.length(); i++) {
                JSONObject x = a.getJSONObject(i);
                String id = x.getString("id");
                if (new File(root, "c_" + id).isDirectory())
                    items.add(new Item(id, x.optString("title", "대화"), x.optString("created", now()), x.optString("updated", now()),
                            x.optInt("count", 0), x.optLong("order", 0)));
            }
        } catch (Exception e) {
            items.clear(); currentId = "";
            rebuildFromFolders();
        }
    }

    private void rebuildFromFolders() {
        File[] ds = root.listFiles();
        if (ds == null) return;
        for (File d : ds) {
            if (!d.isDirectory() || !d.getName().startsWith("c_")) continue;
            String id = d.getName().substring(2), title = "이전 대화", created = now();
            try {
                JSONObject m = new JSONObject(new String(Files.readAllBytes(new File(d, "meta.json").toPath()), StandardCharsets.UTF_8));
                title = m.optString("title", title); created = m.optString("created", created);
            } catch (Exception ignore) { }
            items.add(new Item(id, title, created, created, 0, 0));
        }
    }

    private synchronized void saveIndex() {
        try {
            JSONArray a = new JSONArray();
            for (Item x : items) a.put(new JSONObject().put("id", x.id).put("title", x.title).put("created", x.created)
                    .put("updated", x.updated).put("count", x.count).put("order", x.order));
            File tmp = new File(root, "index.json.tmp");
            Files.write(tmp.toPath(), new JSONObject().put("current", currentId).put("items", a).toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), new File(root, "index.json").toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignore) { }
    }

    private void writeMeta(String id, String title) {
        try {
            Files.write(new File(folder(id), "meta.json").toPath(),
                    new JSONObject().put("title", title).put("created", now()).toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignore) { }
    }

    /** 예전 단일 대화를 '이전 대화' 하나로 옮긴다. 이미 옮겼으면(또는 예전 기록이 없으면) 아무것도 하지 않는다. */
    private void migrateLegacy() {
        File oldLog = new File(root, "log.jsonl"), oldState = new File(root, "state.json");
        File mark = new File(root, ".migrated");
        if (mark.exists() || (!oldLog.exists() && !oldState.exists())) return;     // 한 번만 옮긴다(지운 대화가 되살아나지 않게)
        for (Item x : items) if ("legacy".equals(x.id)) { try { mark.createNewFile(); } catch (Exception ignore) { } return; }
        File dir = folder("legacy");
        dir.mkdirs();
        int count = 0;
        try {
            if (oldLog.exists()) {
                Files.copy(oldLog.toPath(), new File(dir, "log.jsonl").toPath(), StandardCopyOption.REPLACE_EXISTING);
                count = Files.readAllLines(oldLog.toPath(), StandardCharsets.UTF_8).size();
            }
            if (oldState.exists()) Files.copy(oldState.toPath(), new File(dir, "state.json").toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignore) { }
        writeMeta("legacy", "이전 대화");
        String t = now();
        items.add(new Item("legacy", "이전 대화", t, t, count, 1));
        currentId = "legacy";         // 사용자가 이어서 쓰던 대화를 그대로 보여 준다
        try { mark.createNewFile(); } catch (Exception ignore) { }
    }

    // ---------------------------------------------------------------- 조회
    public synchronized File folder(String id) { return new File(root, "c_" + (id == null || id.isEmpty() ? currentId : id)); }
    public synchronized File filesDir(String id) { File d = new File(folder(id), "files"); d.mkdirs(); return d; }
    public synchronized String currentId() { return currentId; }

    public synchronized Item get(String id) {
        for (Item x : items) if (x.id.equals(id)) return x;
        return null;
    }

    private List<Item> sorted() {
        List<Item> l = new ArrayList<>(items);
        Collections.sort(l, new Comparator<Item>() {
            @Override public int compare(Item a, Item b) {
                int c = Long.compare(b.order, a.order);
                return c != 0 ? c : b.updated.compareTo(a.updated);
            }
        });
        return l;
    }

    /** 최근 수정 순(ChatGPT 처럼 가장 최근 대화가 위). */
    public synchronized List<Item> listing() { return sorted(); }

    /** 제목과 본문(log.jsonl)에서 검색. */
    public synchronized List<Item> search(String q) {
        q = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return listing();
        List<Item> out = new ArrayList<>();
        for (Item x : sorted()) {
            if (x.title.toLowerCase(Locale.ROOT).contains(q)) { out.add(x); continue; }
            try {
                for (String ln : Files.readAllLines(new File(folder(x.id), "log.jsonl").toPath(), StandardCharsets.UTF_8))
                    if (ln.toLowerCase(Locale.ROOT).contains(q)) { out.add(x); break; }
            } catch (Exception ignore) { }
        }
        return out;
    }

    // ---------------------------------------------------------------- 변경
    public synchronized String newConversation(String title) {
        // 비어 있는 새 대화가 이미 있으면 또 만들지 않고 그걸 쓴다(빈 대화가 쌓이는 것 방지)
        for (Item x : items) if (x.count == 0 && "새 대화".equals(x.title)) { currentId = x.id; bump(x); saveIndex(); return x.id; }
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        folder(id).mkdirs();
        writeMeta(id, title);
        String t = now();
        Item it = new Item(id, title, t, t, 0, System.currentTimeMillis());
        items.add(it);
        currentId = id;
        saveIndex();
        return id;
    }

    private void bump(Item x) { x.order = System.currentTimeMillis(); x.updated = now(); }

    public synchronized boolean switchTo(String id) {
        Item x = get(id);
        if (x == null) return false;
        currentId = id;
        saveIndex();
        return true;
    }

    public synchronized void rename(String id, String title) {
        Item x = get(id);
        if (x == null || title == null || title.trim().isEmpty()) return;
        x.title = title.trim().length() > 60 ? title.trim().substring(0, 60) : title.trim();
        writeMeta(id, x.title);
        saveIndex();
    }

    /** 메시지가 오갈 때마다 호출: 개수·최근 수정 갱신, 첫 사용자 발화로 제목을 자동으로 정한다. */
    public synchronized void touch(String id, int count, String firstUserText) {
        Item x = get(id);
        if (x == null) return;
        x.count = count;
        bump(x);
        if (("새 대화".equals(x.title)) && firstUserText != null && !firstUserText.trim().isEmpty()) {
            x.title = autoTitle(firstUserText);
            writeMeta(id, x.title);
        }
        saveIndex();
    }

    /** 대화를 지운다(기록+올린 파일 폴더 전체). 마지막 하나를 지우면 새 빈 대화를 만든다. */
    public synchronized boolean delete(String id) {
        Item x = get(id);
        if (x == null) return false;
        deleteRecursive(folder(id));
        items.remove(x);
        if (items.isEmpty()) newConversation("새 대화");
        else if (currentId.equals(id)) currentId = sorted().get(0).id;
        saveIndex();
        return true;
    }

    private static void deleteRecursive(File f) {
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteRecursive(x);
        f.delete();
    }

    public static String autoTitle(String text) {
        String t = text == null ? "" : text.replaceAll("\\[[^\\]]*\\]", " ").replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return "새 대화";
        return t.length() > 24 ? t.substring(0, 24) + "…" : t;
    }
}
