package com.live2d.demo.chat;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 단어 경계(edge-tts WordBoundary)만으로 만드는 음절 리듬 립싱크. 데스크톱 lipsync.refine_with_words 와 같은 모양(음절별 열림-닫힘)을 쓰되,
 * 폰에서는 오디오 음량 분석 없이 진폭을 고정값(AMP)으로 둔다. at(t) 는 재생 위치(초)에서의 입 벌림(0~1).
 */
public class WordLip {
    private static final Pattern VOWEL_RUN = Pattern.compile("[aeiouyAEIOUY]+");
    public static final double AMP = 0.50;

    public static int countSyllables(String word) {
        int hangul = 0;
        StringBuilder rest = new StringBuilder();
        for (int i = 0; i < word.length(); i++) { char c = word.charAt(i); if (c >= '\uAC00' && c <= '\uD7A3') hangul++; else rest.append(c); }
        if (hangul > 0) return hangul + runs(rest.toString());
        int latin = runs(word);
        if (latin > 0) {
            String lw = word.toLowerCase();
            if (lw.endsWith("e") && latin > 1 && !lw.endsWith("le") && !lw.endsWith("ee")) latin--;
            return Math.max(1, latin);
        }
        int digits = 0;
        for (int i = 0; i < word.length(); i++) if (Character.isDigit(word.charAt(i))) digits++;
        if (digits > 0) return Math.max(1, digits);
        return word.replaceAll("[ .,!?…~\\-]", "").isEmpty() ? 0 : 1;
    }

    private static int runs(String s) { Matcher m = VOWEL_RUN.matcher(s); int n = 0; while (m.find()) n++; return n; }

    private final List<EdgeTts.Word> words;
    private final double total;

    public WordLip(List<EdgeTts.Word> words, double totalSeconds) { this.words = words; this.total = totalSeconds; }

    /** 음절 한 칸 안에서의 모양: 앞 22% 에서 열고, 65%까지 유지, 뒤 35% 에서 닫는다. */
    static double shape(double u) {
        if (u < 0) return 0;
        if (u < 0.22) return Math.sin(Math.min(1, u / 0.22) * Math.PI / 2);
        if (u < 0.65) return 1.0;
        double v = Math.min(1, (u - 0.65) / 0.35);
        return Math.pow(Math.cos(v * Math.PI / 2), 1.5);
    }

    public float at(double t) {
        if (words == null || words.isEmpty()) return 0f;
        double best = 0;
        for (EdgeTts.Word w : words) {
            if (t < w.start - 0.02 || t > w.start + w.dur + 0.02) continue;
            int syl = countSyllables(w.text);
            if (syl <= 0 || w.dur <= 0) continue;
            double seg = w.dur / syl;
            int k = (int) Math.floor((t - w.start) / seg);
            if (k < 0) k = 0; if (k >= syl) k = syl - 1;
            double u = (t - (w.start + k * seg)) / seg;
            double amp = AMP * (k == 0 ? 1.12 : 1.0);
            best = Math.max(best, amp * shape(u));
        }
        return (float) Math.min(0.92, best);
    }

    public double duration() { return total; }
}
