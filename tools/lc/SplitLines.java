import com.live2d.demo.chat.SplitLayout;
public class SplitLines { public static void main(String[] a) {
    int bad = 0;
    // 폰 dp 기준 계산(1dp=1 단위): 줄 20, 패딩 20, 간격 8, 입력창 110
    int[][] ph = {{360,800,2},{412,915,3},{320,640,1}};
    for (int[] p : ph) { int Hs = p[1] / 2; int n = SplitLayout.maxBubbleLines(Hs, 110, 20, 20, 8); System.out.printf("%dx%d 영역 %d: 최대 %d줄 (앞선 계산 %d줄)%n", p[0], p[1], Hs, n, p[2]); if (n != Math.max(1, p[2])) { bad++; } }
    // 성질: 영역이 커질수록 줄 수가 줄지 않는다, 항상 1~9, 입력창이 커질수록 줄 수가 늘지 않는다
    int prev = 0;
    for (int h = 100; h <= 2000; h += 10) { int n = SplitLayout.maxBubbleLines(h, 110, 20, 20, 8); if (n < 1 || n > 9) { bad++; System.out.println("범위 밖 h=" + h + " n=" + n); } if (n < prev) { bad++; System.out.println("영역이 커졌는데 줄었음 h=" + h); } prev = n; }
    for (int in = 0; in <= 600; in += 20) { int n1 = SplitLayout.maxBubbleLines(500, in, 20, 20, 8), n2 = SplitLayout.maxBubbleLines(500, in + 20, 20, 20, 8); if (n2 > n1) { bad++; System.out.println("입력창이 커졌는데 늘었음 in=" + in); } }
    // 이상한 입력에도 안전
    int[] weird = { SplitLayout.maxBubbleLines(0, 110, 20, 20, 8), SplitLayout.maxBubbleLines(-5, 110, 20, 20, 8), SplitLayout.maxBubbleLines(500, 9999, 20, 20, 8), SplitLayout.maxBubbleLines(500, 110, 0, 20, 8) };
    for (int w : weird) if (w < 1 || w > 9) { bad++; System.out.println("이상한 입력 결과 범위 밖 " + w); }
    System.out.println("문제 " + bad);
} }
