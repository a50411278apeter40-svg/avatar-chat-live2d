package com.live2d.demo.chat.tools;

import com.live2d.demo.chat.Avatar;
import com.live2d.demo.chat.Tool;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** AI 가 아바타를 직접 움직이는 도구(데스크톱 avatar_gesture / avatar_expression 과 같은 이름·인자·가능한 값). */
public final class AvatarTools {
    private AvatarTools() { }

    public static final List<String> GESTURES = Arrays.asList("nod", "shake_head", "tilt_head", "wave", "bow", "look_left", "look_right", "look_up", "look_down", "blink", "shrug", "lean_in", "wave_right", "wave_left", "wave_both", "raise_right_hand", "raise_left_hand", "raise_both_hands", "cheer", "hello_shy", "goodbye", "clap", "pointing", "hands_up_surprise", "hug_self", "nod_big", "nod_small", "nod_slow", "shake_slow", "tilt_right", "tilt_left", "curious", "sway_happy", "bounce", "dance_sway", "dance_spin_look", "look_around", "peek_left", "peek_right", "bow_deep", "thinking_hmm", "shy_hide", "laugh", "sad_droop", "angry_stomp", "sleepy_nod", "wink_tilt", "hair_flip", "flower_wiggle", "stretch", "greet_formal", "excited_jump", "no_no", "yes_hand", "whisper", "facepalm_oops");
    public static final List<String> EMOTIONS = Arrays.asList("neutral", "happy", "sad", "angry", "surprised", "shy", "thinking", "sleepy", "smug", "worried");

    /** 동작을 UI 스레드에서 실행해 주는 통로(안드로이드에서는 Handler.post). */
    public interface Dispatcher { void post(Runnable r); }

    public static List<Tool> build(final Avatar avatar, final Dispatcher ui) {
        List<Tool> t = new ArrayList<>();
        t.add(new Schema("avatar_gesture", "아바타에게 몸/머리 제스처를 시킨다. 말하는 내용과 정확히 일치하는 동작만 사용할 것. 가능한 값: " + String.join(", ", GESTURES),
                "gesture:string:실행할 제스처:required", "intensity:number:동작 크기 0~1") {
            public String run(JSONObject a) {
                final String g = str(a, "gesture", "");
                if (!GESTURES.contains(g)) return "알 수 없는 제스처: " + g + ". 가능: " + String.join(", ", GESTURES);
                final double in = Math.max(0, Math.min(1, a.optDouble("intensity", 0.6)));
                ui.post(new Runnable() { public void run() { avatar.playGesture(g, in); } });
                return "제스처 '" + g + "' 예약됨";
            }
        });
        t.add(new Schema("avatar_expression", "아바타의 표정(감정)을 바꾼다. 말하는 감정과 일치해야 한다. 가능한 값: " + String.join(", ", EMOTIONS),
                "emotion:string:표정/감정:required", "intensity:number:표정 세기 0~1") {
            public String run(JSONObject a) {
                final String e = str(a, "emotion", "");
                if (!EMOTIONS.contains(e)) return "알 수 없는 감정: " + e + ". 가능: " + String.join(", ", EMOTIONS);
                final double in = Math.max(0, Math.min(1, a.optDouble("intensity", 0.7)));
                ui.post(new Runnable() { public void run() { avatar.setExpression(e, in); } });
                return "표정 '" + e + "' 예약됨";
            }
        });
        return t;
    }
}
