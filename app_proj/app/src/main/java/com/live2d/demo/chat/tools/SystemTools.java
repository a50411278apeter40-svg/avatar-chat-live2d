package com.live2d.demo.chat.tools;

import com.live2d.demo.chat.Tool;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** wait_seconds / system_status / current_time. 기기 정보는 Info 로 받아 안드로이드 의존을 분리한다. */
public final class SystemTools {
    private SystemTools() { }

    /** 안드로이드가 채워 주는 기기 상태(테스트에서는 가짜). */
    public interface Info {
        String battery();     // 예: "87% (충전 중)"
        String memory();      // 예: "사용 2.1GB / 전체 7.5GB"
        String storage();     // 예: "여유 40GB / 전체 128GB"
        String network();     // 예: "Wi-Fi"
        String device();      // 예: "Samsung SM-S911N, Android 15"
    }

    public static List<Tool> build(final Info info) {
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("wait_seconds", "지정한 시간(초) 동안 기다린다. 최대 30초.", "seconds:number:기다릴 초:required") {
            public String run(JSONObject a) throws Exception {
                double s = Math.max(0, Math.min(30, a.optDouble("seconds", 1)));
                Thread.sleep((long) (s * 1000));
                return s + "초 기다렸어요.";
            }
        });
        t.add(new Schema("system_status", "이 폰의 상태(배터리, 메모리, 저장공간, 네트워크, 기기 정보, 현재 시각)를 알려 준다.") {
            public String run(JSONObject a) {
                SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd (E) HH:mm:ss z", Locale.KOREAN);
                f.setTimeZone(TimeZone.getDefault());
                return "시각: " + f.format(new Date()) + "\n기기: " + info.device() + "\n배터리: " + info.battery()
                        + "\n메모리: " + info.memory() + "\n저장공간: " + info.storage() + "\n네트워크: " + info.network();
            }
        });
        return t;
    }
}
