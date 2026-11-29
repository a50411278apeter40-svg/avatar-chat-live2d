package com.live2d.demo.chat.tools;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.live2d.demo.chat.Tool;

/** 도구 정의를 짧게 쓰기 위한 도우미. */
public abstract class Schema implements Tool {
    private final String name, desc;
    private final JSONObject params;

    protected Schema(String name, String desc, String... paramSpec) {
        this.name = name; this.desc = desc;
        JSONObject props = new JSONObject(); JSONArray req = new JSONArray();
        try {
            // 형식: "이름:타입:설명" 또는 "이름:타입:설명:required"
            for (String s : paramSpec) {
                String[] p = s.split(":", 4);
                props.put(p[0], new JSONObject().put("type", p[1]).put("description", p.length > 2 ? p[2] : ""));
                if (p.length > 3 && p[3].equals("required")) req.put(p[0]);
            }
        } catch (JSONException e) { throw new RuntimeException(e); }
        JSONObject o = new JSONObject();
        try { o.put("type", "object").put("properties", props); if (req.length() > 0) o.put("required", req); } catch (JSONException e) { throw new RuntimeException(e); }
        this.params = o;
    }

    @Override public String name() { return name; }
    @Override public String description() { return desc; }
    @Override public JSONObject parameters() { return params; }

    public static String str(JSONObject a, String k, String def) { String v = a.optString(k, def); return v == null ? def : v; }
}
