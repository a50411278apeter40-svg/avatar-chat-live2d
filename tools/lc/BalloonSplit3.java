import com.live2d.demo.chat.HeadLayout;
public class BalloonSplit3 { public static void main(String[] a) {
    float tops = 0.302f, bots = 0.711f; int tailH = 22, minTop = 8;
    int[][] phones = {{360,800},{412,915}};
    System.out.println("분할 후, 말풍선 줄 수(15sp≈20dp/줄 + 패딩20dp, 위 여백 8dp)에 따른 생각 풍선 최대 높이(56 미만=폴백)");
    for (int[] p : phones) {
        int Hs = p[1] / 2; float topS = tops * Hs, botS = bots * Hs, modelS = botS - topS, eyeS = topS + modelS * HeadLayout.HEAD_CENTER_K;
        StringBuilder sb = new StringBuilder(String.format("%dx%d 영역 %ddp: ", p[0], p[1], Hs));
        for (int lines : new int[]{0, 1, 2, 3, 5, 9}) {
            int bottom = lines == 0 ? 8 : 8 + 20 + lines * 20;
            HeadLayout.Phone ph = HeadLayout.phone(topS, eyeS, modelS, bottom, minTop, tailH, 400);
            sb.append(String.format("%d줄=%d%s  ", lines, ph.maxBodyH, ph.maxBodyH < 56 ? "⚠" : ""));
        }
        System.out.println(sb);
    }
} }
