package com.live2d.demo.chat;
import java.util.*;
public class PlainStream { public static void main(String[] a) throws Exception {
    GeminiClient.baseUrl = "http://127.0.0.1:8765/v1";
    List<GeminiClient.Message> h = new ArrayList<>(); h.add(new GeminiClient.Message("user", "안녕"));
    StringBuilder tok = new StringBuilder();
    String full = new GeminiClient("m").stream("시스템", h, new GeminiClient.Listener() {
        public void onToken(String t) { tok.append(t); } public void onTurnStart() { } public boolean onTurnEnd(boolean c) { return false; } });
    System.out.println("도구없는 스트림: 조각합=" + tok.length() + "자, 반환=" + full.length() + "자, 일치=" + tok.toString().equals(full));
    try { new GeminiClient("m").stream("시스템", new ArrayList<>(List.of(new GeminiClient.Message("user", "ERR_MODE 오류"))), null); System.out.println("오류가 안 남(문제)"); }
    catch (java.io.IOException e) { System.out.println("서버 오류 한국어: " + e.getMessage()); }
    GeminiClient.baseUrl = "http://127.0.0.1:1/v1";
    try { new GeminiClient("m").stream("시스템", h, null); System.out.println("연결 오류가 안 남(문제)"); }
    catch (java.io.IOException e) { System.out.println("연결 실패 한국어: " + e.getMessage()); }
} }
