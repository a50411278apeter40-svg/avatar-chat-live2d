import com.live2d.demo.chat.SplitLayout;
public class SplitTest { public static void main(String[] a) {
    int bad = 0, n = 0;
    for (int h = 0; h <= 4000; h++) {
        SplitLayout o = SplitLayout.of(h, true), c = SplitLayout.of(h, false); n++;
        if (h > 0 && o.browserH + o.aiHeight(h) != h) { bad++; System.out.println("합이 전체와 다름 h=" + h); }          // 틈·겹침 없음
        if (h > 0 && o.aiTop != o.browserH) { bad++; System.out.println("브라우저 끝과 AI 시작이 다름 h=" + h); }
        if (h > 1 && (o.aiHeight(h) - o.browserH < 0 || o.aiHeight(h) - o.browserH > 1)) { bad++; System.out.println("절반이 아님 h=" + h); }
        if (c.browserH != 0 || c.aiTop != 0 || c.aiHeight(h) != Math.max(0, h)) { bad++; System.out.println("닫힘인데 AI 가 전체가 아님 h=" + h); }
    }
    System.out.println("높이 0~4000 시험 " + n + "건, 문제 " + bad);
    SplitLayout x = SplitLayout.of(2401, true); System.out.println("2401px: 브라우저 " + x.browserH + " / AI " + x.aiHeight(2401) + " / AI 시작 " + x.aiTop);
    x = SplitLayout.of(2400, true); System.out.println("2400px: 브라우저 " + x.browserH + " / AI " + x.aiHeight(2400));
} }
