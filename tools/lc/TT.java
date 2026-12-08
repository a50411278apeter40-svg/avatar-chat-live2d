package com.live2d.demo.chat;
import org.json.*; import java.util.*; import java.nio.file.*;
public class TT {
    static List<Tool> defs() {
        List<Tool> l = new ArrayList<>();
        l.add(new Stub("calculator", "{\"type\":\"object\",\"properties\":{\"expression\":{\"type\":\"string\"}},\"required\":[\"expression\"]}"));
        l.add(new Stub("weather", "{\"type\":\"object\",\"properties\":{\"place\":{\"type\":\"string\"}},\"required\":[\"place\"]}"));
        l.add(new Stub("datetime_info", "{\"type\":\"object\",\"properties\":{\"action\":{\"type\":\"string\"},\"tz\":{\"type\":\"string\"}}}"));
        return l;
    }
    static class Stub implements Tool { final String n; final JSONObject p; Stub(String n, String p) { this.n = n; try { this.p = new JSONObject(p); } catch (JSONException e) { throw new RuntimeException(e); } }
        public String name() { return n; } public String description() { return ""; } public JSONObject parameters() { return p; } public String run(JSONObject a) { return ""; } }
    static String canon(JSONObject o) {
        TreeMap<String,Object> m = new TreeMap<>(); Iterator<String> it = o.keys(); while (it.hasNext()) { String k = it.next(); m.put(k, o.opt(k)); }
        StringBuilder sb = new StringBuilder("{"); boolean f = true;
        for (Map.Entry<String,Object> e : m.entrySet()) { if (!f) sb.append(", "); f = false; sb.append(q(e.getKey())).append(": ").append(val(e.getValue())); }
        return sb.append("}").toString();
    }
    static String q(String s) { return JSONObject.quote(s).replace("\\/", "/"); }
    static String val(Object v) { if (v instanceof JSONObject) return canon((JSONObject) v); if (v instanceof String) return q((String) v); if (v == JSONObject.NULL || v == null) return "null"; return String.valueOf(v); }
    public static void main(String[] a) throws Exception {
        JSONArray ref = new JSONArray(new String(Files.readAllBytes(Paths.get("py_ref.json")), "UTF-8"));
        List<Tool> tools = defs(); int bad = 0; Random rnd = new Random(5);
        for (int i = 0; i < ref.length(); i++) {
            JSONObject r = ref.getJSONObject(i); String t = r.getString("text");
            for (int v = 0; v < 6; v++) {
                ToolText.Filter f = new ToolText.Filter(); StringBuilder sp = new StringBuilder(); int p = 0;
                while (p < t.length()) { int n = v == 0 ? t.length() : (v == 1 ? 1 : 1 + rnd.nextInt(7)); n = Math.min(n, t.length() - p); sp.append(f.feed(t.substring(p, p + n))); p += n; }
                sp.append(f.flush());
                JSONArray rb = r.getJSONArray("blocks"); boolean same = sp.toString().equals(r.getString("spoken")) && f.blocks.size() == rb.length() && f.dangling.equals(r.getString("dangling"));
                for (int k = 0; same && k < rb.length(); k++) same = rb.getString(k).equals(f.blocks.get(k));
                if (!same) { bad++; if (bad < 6) System.out.println("필터 불일치 v" + v + ": " + t + "\n  py spoken=" + r.getString("spoken") + " blocks=" + r.getJSONArray("blocks") + " dang=" + r.getString("dangling") + "\n  java spoken=" + sp + " blocks=" + f.blocks + " dang=" + f.dangling); break; }
            }
            ToolText.Parsed ps = ToolText.parse(t, tools); JSONArray rc = r.getJSONArray("calls");
            boolean same = ps.broken == r.getBoolean("broken") && ps.calls.size() == rc.length();
            for (int k = 0; same && k < rc.length(); k++) same = rc.getJSONArray(k).getString(0).equals(ps.calls.get(k).name) && rc.getJSONArray(k).getString(1).equals(canon(ps.calls.get(k).args));
            if (!same) { bad++; if (bad < 8) { StringBuilder jc = new StringBuilder(); for (ToolText.Call c : ps.calls) jc.append(c.name).append(canon(c.args)).append(";"); System.out.println("파싱 불일치: " + t + "\n  py calls=" + rc + " broken=" + r.getBoolean("broken") + "\n  java calls=" + jc + " broken=" + ps.broken); } }
        }
        System.out.println("대조 " + ref.length() + "건(필터는 건당 6가지 조각 분할), 불일치 " + bad);
    }
}
