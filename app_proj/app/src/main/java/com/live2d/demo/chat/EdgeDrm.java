package com.live2d.demo.chat;

import java.nio.charset.StandardCharsets;

/**
 * Microsoft Edge 읽어주기 서비스의 Sec-MS-GEC 토큰. 파이썬 edge-tts 7.3.1 drm.py 를 그대로 옮겼다.
 * 모든 연산은 32비트 부호 없는 정수 산술이므로 자바 int 의 오버플로(mod 2^32)로 정확히 같다.
 * 오른쪽 이동은 반드시 >>> (부호 없는 이동)을 써야 한다. 파이썬은 큰 정수라 64비트 곱셈(0x100000001)을 쓰는 부분은 long 으로 처리한다.
 */
public final class EdgeDrm {
    private EdgeDrm() { }

    public static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    static final long WIN_EPOCH = 11644473600L;

    private static final int[] SHA_INITIAL = {0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A, 0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19};
    private static final int[] SHA_STATE = {0xFD9FBEA2, 0x91243CE7, 0xBE499094, 0xCD2E1E0A, 0x6C006F49, 0x04BD35AB, 0xFEB0A7E4, 0x03EFFBD2};
    private static final int[] SHA_SCHEDULE = {0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA, 0xA622EE8C, 0xD1DD9491, 0xC0DD25A0, 0xF9E70AB6,
            0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33, 0xD258B060, 0x72766564};
    private static final int[] K = {
            0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5, 0x3956C25B, 0x59F111F1, 0x923F82A4, 0xAB1C5ED5,
            0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE, 0x9BDC06A7, 0xC19BF174,
            0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
            0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7, 0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967,
            0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85,
            0xA2BFE8A1, 0xA81A664B, 0xC24B8B70, 0xC76C51A3, 0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070,
            0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
            0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208, 0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7, 0xC67178F2};
    private static final int SHA_ADJUSTMENT = 0xC9DC06A7;
    private static final int SIGMA0_ADJ = 0x059C0B80;
    private static final int SIGMA1_ADJ = 0x000B92C0;

    private static final int[][] CS_COEF = {
            {0xE82E91B1, 0xB32700D0}, {0x44DE24C6, 0x88DFF51D}, {0x3BEB65BC, 0x29514038}, {0xC89C5933, 0xB328CBDF},
            {0x8D1EC211, 0xD405B4D5}, {0x314EF5D5, 0x26E55F3C}, {0xE92491B1, 0x607801C6}, {0xF0A5B9D5, 0x82B2C1FB},
            {0x06064CF3, 0xFA51A3DA}, {0xDA79FA60, 0x207CC464}, {0xBED20560, 0x3C3C74F3}, {0x89F9C9F8, 0xD2D14B61},
            {0x35FA38C6, 0xBB04A2C1}, {0xCB49E3C6, 0xC5626167}};
    private static final int CS_FACTOR = 0x82893933;
    private static final int CS_ADJ0 = 0xF2F90B1A;
    private static final int CS_ADJ1 = 0x0B1A0000;

    private static int rol16(int v) { return (v << 16) | (v >>> 16); }

    private static int sigma0(int v) { return (v >>> 7) ^ (v << 25) ^ (v >>> 18) ^ (v << 14) ^ (v >>> 3); }
    private static int sigma1(int v) { return (v >>> 17) ^ (v << 15) ^ (v >>> 19) ^ (v << 13) ^ (v >>> 10); }

    /** 파이썬의 (x * 0x100000001) >> n 의 하위 32비트 = x 를 n 만큼 오른쪽 회전한 값. */
    private static int rotr(int x, int n) { return (x >>> n) | (x << (32 - n)); }

    private static int[] rounds(int[] state, int[] w, int firstRound) {
        int a = state[0], b = state[1], c = state[2], d = state[3], e = state[4], f = state[5], g = state[6], h = state[7];
        int[] kk = K;
        if (firstRound == 14) { kk = K.clone(); kk[14] = SHA_ADJUSTMENT; }
        for (int i = firstRound; i < 64; i++) {
            int t1 = h + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + (g ^ (e & (f ^ g))) + kk[i] + w[i];
            int t2 = (rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) | (c & (a | b)));
            h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
        }
        return new int[]{a, b, c, d, e, f, g, h};
    }

    private static void expand(int[] w, int first) {
        for (int i = first; i < 64; i++) {
            int x = w[i - 2], y = w[i - 15];
            int s1 = (x >>> 17) ^ (x << 15) ^ (x >>> 19) ^ (x << 13) ^ (x >>> 10);
            int s0 = (y >>> 7) ^ (y << 25) ^ (y >>> 18) ^ (y << 14) ^ (y >>> 3);
            w[i] = s1 + w[i - 7] + s0 + w[i - 16];
        }
    }

    private static int be32(byte[] b, int o) { return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF); }
    private static int le32(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24); }

    private static int[] shaInit(byte[] data7) {
        int[] w = new int[64];
        // words = [0]*14 + [int.from_bytes(data[:3],'big')] + [int.from_bytes(data[3:7],'big')]
        w[14] = ((data7[0] & 0xFF) << 16) | ((data7[1] & 0xFF) << 8) | (data7[2] & 0xFF);
        w[15] = be32(data7, 3);
        for (int index = 16; index < 30; index++) {
            int value = SHA_SCHEDULE[index - 16];
            if (index - 2 >= 14) value += (index == 16) ? (sigma1(w[index - 2]) ^ SIGMA1_ADJ) : sigma1(w[index - 2]);
            if (index - 7 >= 14) value += w[index - 7];
            if (index - 15 >= 14) value += (index == 29) ? (sigma0(w[index - 15]) ^ SIGMA0_ADJ) : sigma0(w[index - 15]);
            w[index] = value;
        }
        w[30] = sigma1(w[28]) + w[23] + sigma0(w[15]) + w[14] + SHA_ADJUSTMENT - K[14];
        expand(w, 31);
        int[] working = rounds(SHA_STATE, w, 14);
        int[] out = new int[8];
        for (int i = 0; i < 8; i++) out[i] = SHA_INITIAL[i] + working[i];
        return out;
    }

    static byte[] shaDigest(byte[] data) {
        if (data.length < 7) throw new IllegalArgumentException("Token salt must contain at least seven bytes");
        int length = 57 + data.length;
        int padLen = ((55 - length) % 64 + 64) % 64;
        byte[] padded = new byte[(data.length - 7) + 1 + padLen + 8];
        System.arraycopy(data, 7, padded, 0, data.length - 7);
        padded[data.length - 7] = (byte) 0x80;
        long bits = (long) length * 8;
        for (int i = 0; i < 8; i++) padded[padded.length - 1 - i] = (byte) (bits >>> (8 * i));
        int[] state = shaInit(java.util.Arrays.copyOfRange(data, 0, 7));
        for (int off = 0; off < padded.length; off += 64) {
            int[] w = new int[64];
            for (int i = 0; i < 16; i++) w[i] = be32(padded, off + 4 * i);
            expand(w, 16);
            int[] working = rounds(state, w, 0);
            for (int i = 0; i < 8; i++) state[i] += working[i];
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) { out[4 * i] = (byte) (state[i] >>> 24); out[4 * i + 1] = (byte) (state[i] >>> 16); out[4 * i + 2] = (byte) (state[i] >>> 8); out[4 * i + 3] = (byte) state[i]; }
        return out;
    }

    private static int[] wordsLe4Even(byte[] data) {
        int n = (data.length + 3) / 4;
        if (n % 2 == 1) n++;
        if (data.length == 0) return new int[0];
        byte[] p = java.util.Arrays.copyOf(data, n * 4);
        int[] w = new int[n];
        for (int i = 0; i < n; i++) w[i] = le32(p, 4 * i);
        return w;
    }

    static int[] cs64(byte[] data, byte[] digest) {
        int keyA = le32(digest, 0) | 1, keyB = le32(digest, 4) | 1;
        int[] factors = {keyA * CS_FACTOR, keyB * CS_FACTOR};
        byte[] zdata = new byte[data.length + 1];
        System.arraycopy(data, 0, zdata, 1, data.length);
        int[] words = wordsLe4Even(zdata);
        int total = CS_COEF.length + words.length;
        int[] terms = new int[total], offsets = new int[total];
        for (int i = 0; i < CS_COEF.length; i++) { terms[i] = CS_COEF[i][0] * factors[i % 2]; offsets[i] = CS_COEF[i][1]; }
        for (int i = 0; i < words.length; i++) {
            int word = words[i];
            int term = word * ((i % 2 == 0) ? keyA : keyB);
            int offset = rol16(word) * ((i % 2 == 0) ? 0xEF0569FB : 0xC31713DB);
            if (i == 0) { term += CS_ADJ0 * factors[0]; offset += CS_ADJ1; }
            terms[CS_COEF.length + i] = term; offsets[CS_COEF.length + i] = offset;
        }
        int swapAcc = 0, swapLast = 0, state = 0, acc = 0;
        for (int i = 0; i < total; i += 2) {
            int x = terms[i], y = terms[i + 1];
            int t = rol16(offsets[i] + x);
            int q = t * 0x76F50F34;
            swapAcc += rol16(q) * 0xC3EFEA97 + q;
            t = rol16(offsets[i + 1] + y);
            q = t * 0x1881CE3C;
            swapLast = rol16(q) * 0x35BD1EC9 + q;
            swapAcc = swapAcc + swapLast;

            state = state * keyA + x;
            state = rol16(state) * 0xCF98B111;
            state = rol16(state) * 0x87085B9F;
            state = rol16(state) * 0x12CEB96D;
            state = rol16(state) * 0x257E1D83;
            acc += state;
            t = state * keyB + y;
            t = rol16(t) * 0xA27416F5;
            t = rol16(t) * 0xD38396FF;
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69;
            acc = acc + state;
        }
        return new int[]{swapLast ^ state, swapAcc ^ acc};
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) { s.append(HEX[(x >> 4) & 15]).append(HEX[x & 15]); } return s.toString(); }

    /** token = "<cs64 hex 16자>-<sha256 hex 64자>" (데이터: 5분 단위로 내린 윈도 틱 + TrustedClientToken). */
    static String tokenForData(byte[] data) {
        byte[] digest = shaDigest(data);
        int[] cs = cs64(data, digest);
        byte[] csb = new byte[8];
        for (int i = 0; i < 2; i++) { csb[4 * i] = (byte) cs[i]; csb[4 * i + 1] = (byte) (cs[i] >>> 8); csb[4 * i + 2] = (byte) (cs[i] >>> 16); csb[4 * i + 3] = (byte) (cs[i] >>> 24); }
        return hex(csb) + "-" + hex(digest);
    }

    /** unixSeconds: 서버 시각 보정을 반영한 현재 유닉스 시각(초). */
    public static String secMsGec(double unixSeconds) {
        double ticks = unixSeconds + WIN_EPOCH;
        ticks -= ticks % 300;
        ticks *= 1e9 / 100;
        String s = String.format(java.util.Locale.US, "%.0f", ticks) + TRUSTED_CLIENT_TOKEN;
        return tokenForData(s.getBytes(StandardCharsets.US_ASCII));
    }
}
