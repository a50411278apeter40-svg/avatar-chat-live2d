package com.live2d.demo.chat;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** 외부 라이브러리 없이 쓰는 최소 WebSocket 클라이언트(RFC 6455, wss 전용). 텍스트/바이너리 프레임 수신, 텍스트 전송. */
public class MiniWebSocket implements AutoCloseable {
    public static class Message {
        public final boolean text;
        public final byte[] data;
        Message(boolean text, byte[] data) { this.text = text; this.data = data; }
        public String asString() { return new String(data, StandardCharsets.UTF_8); }
    }

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private final SecureRandom rnd = new SecureRandom();
    private boolean closed;

    public static MiniWebSocket connect(String host, int port, String pathAndQuery, Map<String, String> headers, int timeoutMs) throws IOException {
        MiniWebSocket ws = new MiniWebSocket();
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), timeoutMs);
        raw.setSoTimeout(timeoutMs);
        SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, port, true);
        ssl.startHandshake();
        ws.socket = ssl; ws.in = ssl.getInputStream(); ws.out = ssl.getOutputStream();

        byte[] k = new byte[16]; ws.rnd.nextBytes(k);
        String key = java.util.Base64.getEncoder().encodeToString(k);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append("\r\n");
        req.append("Upgrade: websocket\r\nConnection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        for (Map.Entry<String, String> h : headers.entrySet()) req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        req.append("\r\n");
        ws.out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
        ws.out.flush();

        // 응답 헤더 읽기
        String statusLine = ws.readLine();
        if (statusLine == null || !statusLine.contains(" 101")) {
            StringBuilder body = new StringBuilder(statusLine == null ? "" : statusLine);
            String ln; int n = 0;
            try { while ((ln = ws.readLine()) != null && n++ < 30) { if (ln.isEmpty()) break; body.append(" | ").append(ln); } } catch (IOException ignore) { }
            ws.close();
            throw new IOException("WebSocket 연결 거절: " + body);
        }
        String ln;
        while ((ln = ws.readLine()) != null && !ln.isEmpty()) { /* 나머지 헤더는 무시 */ }
        return ws;
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    public synchronized void sendText(String s) throws IOException {
        byte[] payload = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x81);                                        // FIN + text
        int len = payload.length;
        if (len < 126) f.write(0x80 | len);
        else if (len < 65536) { f.write(0x80 | 126); f.write(len >>> 8); f.write(len & 0xFF); }
        else { f.write(0x80 | 127); for (int i = 7; i >= 0; i--) f.write((int) (((long) len >>> (8 * i)) & 0xFF)); }
        byte[] mask = new byte[4]; rnd.nextBytes(mask); f.write(mask);
        for (int i = 0; i < len; i++) f.write(payload[i] ^ mask[i & 3]);
        out.write(f.toByteArray());
        out.flush();
    }

    private void readFully(byte[] b, int len) throws IOException {
        int off = 0;
        while (off < len) { int n = in.read(b, off, len - off); if (n < 0) throw new EOFException("연결이 끊겼어요"); off += n; }
    }

    /** 다음 메시지(조각은 합쳐서)를 돌려준다. 닫힘 프레임이면 null. ping 에는 자동으로 pong 응답. */
    public Message receive() throws IOException {
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        boolean text = false;
        while (true) {
            int b0 = in.read(); if (b0 < 0) throw new EOFException("연결이 끊겼어요");
            int b1 = in.read(); if (b1 < 0) throw new EOFException("연결이 끊겼어요");
            boolean fin = (b0 & 0x80) != 0; int op = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0; long len = b1 & 0x7F;
            if (len == 126) { byte[] e = new byte[2]; readFully(e, 2); len = ((e[0] & 0xFF) << 8) | (e[1] & 0xFF); }
            else if (len == 127) { byte[] e = new byte[8]; readFully(e, 8); len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | (e[i] & 0xFF); }
            byte[] mask = null; if (masked) { mask = new byte[4]; readFully(mask, 4); }
            if (len > 32L * 1024 * 1024) throw new IOException("프레임이 너무 커요");
            byte[] data = new byte[(int) len]; readFully(data, (int) len);
            if (mask != null) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
            if (op == 0x8) return null;                       // close
            if (op == 0x9) { sendControl(0xA, data); continue; }   // ping -> pong
            if (op == 0xA) continue;                          // pong
            if (op == 0x1) text = true; else if (op == 0x2) text = false;
            acc.write(data);
            if (fin) return new Message(text, acc.toByteArray());
        }
    }

    private synchronized void sendControl(int opcode, byte[] data) throws IOException {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode); f.write(0x80 | Math.min(data.length, 125));
        byte[] mask = new byte[4]; rnd.nextBytes(mask); f.write(mask);
        for (int i = 0; i < Math.min(data.length, 125); i++) f.write(data[i] ^ mask[i & 3]);
        out.write(f.toByteArray()); out.flush();
    }

    @Override public void close() {
        if (closed) return; closed = true;
        try { if (socket != null) socket.close(); } catch (IOException ignore) { }
    }
}
