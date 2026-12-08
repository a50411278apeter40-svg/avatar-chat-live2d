/**
 * Copyright(c) Live2D Inc. All rights reserved.
 * <p>
 * Use of this source code is governed by the Live2D Open Software license
 * that can be found at https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html.
 */

package com.live2d.demo;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.os.Handler;
import android.widget.TextView;
import android.widget.FrameLayout;
import android.graphics.Color;
import android.view.Gravity;
import android.util.Log;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.graphics.drawable.GradientDrawable;
import com.live2d.demo.chat.Avatar;
import com.live2d.demo.chat.ChatController;
import com.live2d.demo.chat.StorageAccess;
import com.live2d.demo.chat.VoiceInput;
import com.live2d.demo.chat.tools.BrowserTools;
import com.live2d.demo.chat.tools.SystemTools;
import android.Manifest;
import android.content.pm.PackageManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebSettings;
import android.os.Looper;

public class MainActivity extends Activity {
    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 크래시 원인 기록: 미처리 예외를 파일에 저장하고 다음 실행 때 화면에 띄운다
        final java.io.File crashFile = new java.io.File(getFilesDir(), "last_crash.txt");
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    StringBuilder sb = new StringBuilder("스레드: " + t.getName() + "\n" + sw + "\n진단:\n");
                    for (String d : JniBridgeJava.DIAG) sb.append(d).append("\n");
                    java.io.FileWriter fw = new java.io.FileWriter(crashFile); fw.write(sb.toString()); fw.close();
                } catch (Throwable ignore) {}
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
        final java.io.File traceFile = new java.io.File(getFilesDir(), "native_trace.txt");
        final java.io.File prevTrace = new java.io.File(getFilesDir(), "native_trace_prev.txt");
        // 이전 실행의 추적 기록을 보관 (이번 실행이 덮어쓰기 전에)
        if (traceFile.exists()) { traceFile.renameTo(prevTrace); }
        JniBridgeJava.nativeSetTracePath(traceFile.getAbsolutePath());
        JniBridgeJava.SetActivityInstance(this);
        JniBridgeJava.SetContext(this);
        glSurfaceView = new GLSurfaceView(this);
        glSurfaceView.setEGLContextClientVersion(2);
        glRenderer = new GLRenderer();
        glSurfaceView.setRenderer(glRenderer);
        glSurfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);
        setContentView(glSurfaceView);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        buildChatUi();
        showDiag(crashFile);
        // 모델 로드가 끝나기 전에는 파라미터를 건드리지 않는다 (3초 뒤 아바타 동작 시작)
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { startAvatarLoop(); }
        }, 3000);

        // GLSurfaceViewでタッチイベントを処理する
        glSurfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, final MotionEvent event) {
                final float pointX = event.getX();
                final float pointY = event.getY();

                // GLSurfaceViewのイベント処理キューにタッチイベントを追加する。
                glSurfaceView.queueEvent(
                    new Runnable() {
                        @Override
                        public void run() {
                            switch (event.getAction()) {
                                case MotionEvent.ACTION_DOWN:
                                    JniBridgeJava.nativeOnTouchesBegan(pointX, pointY);
                                    break;
                                case MotionEvent.ACTION_UP:
                                    JniBridgeJava.nativeOnTouchesEnded(pointX, pointY);
                                    break;
                                case MotionEvent.ACTION_MOVE:
                                    JniBridgeJava.nativeOnTouchesMoved(pointX, pointY);
                                    break;
                            }
                        }
                    }
                );
                return true;
            }
        });


        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            );
        }
        else {
            getWindow().getInsetsController().hide(WindowInsets.Type.navigationBars()
                | WindowInsets.Type.statusBars());

            getWindow().getInsetsController().setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    // ====================================================================== 채팅 UI
    private ChatController chat;
    private Avatar avatar;
    private TextView bubble;
    private EditText input;
    private Button sendBtn;
    private SharedPreferences prefs;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private Runnable hideBubbleTask;
    private boolean avatarLoopOn = false;
    private VoiceInput voice;
    private Button micBtn;
    private WebView browser;
    private FrameLayout browserPanel;
    private FrameLayout rootLayout;
    private boolean splitOn = false;                       // 브라우저가 열려 화면이 위·아래로 나뉘어 있는가
    /** 말풍선 위쪽 여백. 전체 화면은 상태바·노치를 피하려 48dp, 분할 시 AI 영역은 브라우저 바로 아래라 상태바가 없어 8dp(좁은 영역에서 생각 풍선 공간을 확보). */
    private int bubbleTopMargin() { return dp(splitOn ? 8 : 48); }

    /**
     * 말풍선 위치. 전체 화면: 아바타 머리 위(맨 위). 분할(아래 절반): 머리 위 공간이 절반으로 줄어 말풍선이 2줄만 돼도 생각 풍선이 들어갈 곳이 없어지므로
     * (계산: 360x800dp 에서 말풍선 2줄이면 생각 풍선 최대 높이 36dp < 56dp), 말풍선을 아바타 아래·입력창 바로 위로 옮겨 머리 위 공간을 생각 풍선이 독점하게 한다.
     * 이 앱의 아바타는 가슴 위만 보이고 그 아래는 비어 있어 말풍선이 얼굴을 가리지 않는다.
     */
    private void layoutBubble() {
        if (bubble == null || !(bubble.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams bpl = (FrameLayout.LayoutParams) bubble.getLayoutParams();
        int gravity = splitOn ? (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL) : (Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        int top = splitOn ? 0 : dp(48);
        int bottom = splitOn ? dp(8) + (bottomBar == null ? dp(100) : Math.max(bottomBar.getHeight(), dp(60))) : 0;   // 입력창(칩·입력줄·버튼줄) 바로 위
        if (bpl.gravity != gravity || bpl.topMargin != top || bpl.bottomMargin != bottom) {
            bpl.gravity = gravity; bpl.topMargin = top; bpl.bottomMargin = bottom;
            bubble.setLayoutParams(bpl);
        }
        bubble.setTranslationY(splitOn ? -imeHeight : 0);    // 키보드가 올라오면 입력창과 함께 올라간다
        // 분할 중에는 말풍선이 위로 자라 얼굴을 가릴 수 있으니 영역에 맞춰 줄 수를 제한하고 넘치는 글은 …로 줄인다(전체 글은 음성·대화 기록으로 확인). 전체 화면은 예전 9줄.
        int lines = 9;
        if (splitOn && rootLayout != null && rootLayout.getHeight() > 0) {
            lines = com.live2d.demo.chat.SplitLayout.maxBubbleLines(rootLayout.getHeight(), bottomBar == null || bottomBar.getHeight() <= 0 ? dp(110) : bottomBar.getHeight(),
                    Math.max(1, Math.round(bubble.getTextSize() * 1.25f)), bubble.getPaddingTop() + bubble.getPaddingBottom(), dp(8));
        }
        bubble.setMaxLines(lines);
        bubble.setEllipsize(android.text.TextUtils.TruncateAt.END);
    }
    private static final int REQ_MIC = 71;
    private static final int REQ_PICK = 73;
    private final java.util.List<org.json.JSONObject> pending = new java.util.ArrayList<>();   // 보낼 첨부 파일(아직 안 보냄)
    private com.live2d.demo.chat.ThoughtCloudView thoughtView;   // ReAct 추론·도구 사용을 보여 주는 구름 모양 생각 풍선(말풍선과 별개)
    private Runnable hideThoughtTask;
    private LinearLayout chipRow;
    private android.widget.HorizontalScrollView chipScroll;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private com.live2d.demo.chat.HeadLayout.Head lastHead;           // C++ 렌더러가 화면에서 직접 잰 머리 위치
    private int headDiagSeen = 0;                                    // DIAG 에서 이미 읽은 줄 수

    /**
     * 렌더러가 보낸 HEADPOS 를 읽어 두고 생각 풍선을 아바타 머리에 맞춘다.
     * 폰은 폭이 좁고 아바타가 화면 폭 거의 전체를 차지해 '옆'에 놓을 공간이 없으니(눈 높이에 두면 얼굴을 덮는다),
     * 말풍선 아래~머리끝 위의 빈 공간에 놓고 꼬리 동그라미가 아래로 내려와 머리를 향하게 한다.
     */
    private void placeThoughtAtHead() {
        if (thoughtView == null || rootLayout == null) return;
        int sh = rootLayout.getHeight(), sw = rootLayout.getWidth();
        java.util.List<String> diag = JniBridgeJava.DIAG;
        if (diag.size() > headDiagSeen) {
            com.live2d.demo.chat.HeadLayout.Head h = com.live2d.demo.chat.HeadLayout.latest(new java.util.ArrayList<>(diag.subList(headDiagSeen, diag.size())));
            headDiagSeen = diag.size();
            if (h != null) { lastHead = h; android.util.Log.i("AvatarDIAG", "HEADPOS 수신 top=" + h.top + " bottom=" + h.bottom + " cx=" + h.cx + " 화면=" + sw + "x" + sh); }
        }
        if (sh <= 0 || sw <= 0) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) thoughtView.getLayoutParams();
        // 측정 전에도 쓸 수 있는 기본값: 이 모델이 폰에서 그려지는 위치(실측: 화면 높이의 30.2%~71.1%, 가로 중심 53%)
        float topY, botY, cx;
        if (lastHead != null) { topY = lastHead.topY(sh); botY = lastHead.bottom * sh; cx = lastHead.cxX(sw); }
        else { topY = 0.302f * sh; botY = 0.711f * sh; cx = 0.531f * sw; }
        float modelH = botY - topY;
        float eyeY = topY + modelH * com.live2d.demo.chat.HeadLayout.HEAD_CENTER_K;
        // 분할 중에는 말풍선이 아바타 아래에 있어 머리 위 공간을 쓰지 않는다 → 맨 위 여백만 뺀다
        int bubbleBottom = (!splitOn && bubble != null && bubble.getVisibility() == View.VISIBLE && bubble.getHeight() > 0) ? bubble.getBottom() : bubbleTopMargin();
        int sideMargin = dp(8);
        int maxW = sw - sideMargin * 2;
        thoughtView.setTailDown(true, cx - sideMargin);
        // 최대 높이를 먼저 계산해 뷰에 알린 뒤(넘치는 오래된 줄이 빠진다) 실제 크기를 잰다
        int tailH = dp(22);                                                                  // ThoughtCloudView 의 tailH 와 같아야 한다(다르면 꼬리가 얼굴을 덮거나 풍선이 어긋난다)
        com.live2d.demo.chat.HeadLayout.Phone probe = com.live2d.demo.chat.HeadLayout.phone(topY, eyeY, modelH, bubbleBottom, dp(8), tailH, dp(400));
        // 머리 위 공간이 거의 없으면(작은 창·가로 모드) maxBodyH 가 0 이하가 되는데, 0 은 '제한 없음' 이라 공간이 가장 좁을 때 제한이 풀려 풍선이 얼굴을 덮었다.
        // 그래서 최소 한 줄(약 56dp)은 남기고 제한은 항상 유지한다. 오래된 줄부터 빠지고 가장 최근 줄만 보인다.
        thoughtView.setMaxBodyHeight(Math.max(probe.maxBodyH, dp(56)));
        thoughtView.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED);
        int bodyH = Math.max(thoughtView.bodyHeightPx(), 1);
        com.live2d.demo.chat.HeadLayout.Phone p = com.live2d.demo.chat.HeadLayout.phone(topY, eyeY, modelH, bubbleBottom, dp(8), tailH, bodyH);
        if (probe.maxBodyH < dp(56)) {                                                                      // 공간이 모자라면 풍선을 화면 위쪽(말풍선 아래)에 붙이고 머리 위로 내려오지 않게 한다
            p = new com.live2d.demo.chat.HeadLayout.Phone(Math.max(bubbleBottom + dp(8), dp(8)), dp(56), Math.round(eyeY));
        }
        int w = thoughtView.getMeasuredWidth();
        int left = Math.round(Math.min(Math.max(sideMargin, cx - w / 2f), sw - sideMargin - w));          // 풍선 가운데가 머리 가운데 위에 오게
        thoughtView.setTailDown(true, cx - left);                                                          // 꼬리는 머리 바로 위
        lp.gravity = Gravity.TOP | Gravity.START;
        if (lp.topMargin != p.top || lp.leftMargin != left || lp.rightMargin != 0) {
            lp.topMargin = p.top; lp.leftMargin = left; lp.rightMargin = 0;
            thoughtView.setLayoutParams(lp);                                                              // 바꾼 뒤 레이아웃을 다시 요청해 확실히 반영한다
        }
    }

    private void buildChatUi() {
        prefs = getSharedPreferences("avatar", MODE_PRIVATE);
        final FrameLayout root = new FrameLayout(this);
        rootLayout = root;
        addContentView(root, new FrameLayout.LayoutParams(-1, -1));

        // 말풍선 (아바타 머리 위쪽)
        bubble = new TextView(this);
        bubble.setTextColor(0xFF222222); bubble.setTextSize(15f);
        bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xF2FFFFFF); bg.setCornerRadius(dp(16));
        bubble.setBackground(bg); bubble.setVisibility(View.GONE); bubble.setMaxLines(9);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        bp.topMargin = dp(48); bp.leftMargin = dp(20); bp.rightMargin = dp(20);
        root.addView(bubble, bp);

        // 생각 풍선(구름): 말풍선은 머리 위 가운데, 생각 풍선은 그 아래 왼쪽에 놓아 서로 겹치지 않게 한다. 꼬리는 아바타(오른쪽)를 가리킨다.
        thoughtView = new com.live2d.demo.chat.ThoughtCloudView(this);
        thoughtView.setTailRight(true);
        thoughtView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or2, int ob) {
                if (r - l != or2 - ol || b - t != ob - ot) uiHandler.post(new Runnable() { public void run() { placeThoughtAtHead(); } });      // 줄이 늘어 풍선 크기가 바뀌면 다시 맞춘다
            }
        });
        uiHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (thoughtView != null && thoughtView.getVisibility() == View.VISIBLE) placeThoughtAtHead();
                uiHandler.postDelayed(this, 500);                    // 풍선이 떠 있는 동안 아바타 머리 위치가 바뀌었는지 0.5초마다 확인
            }
        }, 1000);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        tp.topMargin = dp(150); tp.leftMargin = dp(8); tp.rightMargin = dp(90);
        root.addView(thoughtView, tp);

        // 하단: 첨부 칩 줄(비어 있으면 숨김) + 입력줄
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xB0000000);
        chipScroll = new android.widget.HorizontalScrollView(this);
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setPadding(dp(10), dp(8), dp(10), 0);
        chipScroll.addView(chipRow);
        chipScroll.setVisibility(View.GONE);
        bottom.addView(chipScroll, new LinearLayout.LayoutParams(-1, -2));
        // 입력줄은 두 단: 위=입력창(넓게, 여러 줄), 아래=버튼들. 한 줄에 버튼 6개를 몰아 넣으면 입력창이 100px 남짓으로 쪼그라든다.
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setPadding(dp(10), dp(8), dp(10), dp(2));
        bottom.addView(inputRow, new LinearLayout.LayoutParams(-1, -2));
        input = new EditText(this);
        input.setHint("말을 걸어 보세요"); input.setHintTextColor(0xFF999999); input.setTextColor(0xFFFFFFFF);
        input.setTextSize(16f);
        input.setMinHeight(dp(48)); input.setMaxLines(4); input.setHorizontallyScrolling(false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);          // 가로 모드에서 키보드가 화면 전체를 덮는 추출 화면을 막는다
        GradientDrawable ib = new GradientDrawable(); ib.setColor(0x44FFFFFF); ib.setCornerRadius(dp(22));
        input.setBackground(ib); input.setPadding(dp(18), dp(10), dp(18), dp(10));
        inputRow.addView(input, new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL); bar.setPadding(dp(10), dp(2), dp(10), dp(10));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bottom.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        Button attachBtn = barButton("📎", 1f);
        bar.addView(attachBtn, barLp(0, 1f));
        micBtn = barButton("🎤", 1f);
        bar.addView(micBtn, barLp(0, 1f));
        Button chatsBtn = barButton("💬", 1f);
        bar.addView(chatsBtn, barLp(0, 1f));
        Button menu = barButton("⋮", 1f);
        bar.addView(menu, barLp(0, 1f));
        sendBtn = barButton("보내기", 1.6f);
        bar.addView(sendBtn, barLp(0, 1.6f));
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(bottom, barLp);
        bottomBar = bottom;
        // 입력창 높이가 변하면(칩 줄이 나타나거나 입력이 여러 줄이 되면) 분할 중에는 그 위에 붙은 말풍선 위치·줄 수 제한도 다시 맞춘다
        bottom.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or2, int ob) {
                if (splitOn && (b - t) != (ob - ot)) layoutBubble();
            }
        });
        installKeyboardInsets(root, bottom);
        attachBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pickFiles(); } });
        chatsBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { openConversations(); } });

        sendBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { submit(); } });
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int id, android.view.KeyEvent e) {
                if (id == EditorInfo.IME_ACTION_SEND || id == EditorInfo.IME_NULL) { submit(); return true; }
                return false;
            }
        });
        menu.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showMenu(); } });

        // 아바타 + 컨트롤러
        try {
            avatar = Avatar.forDevice(readAsset("motion_data.json"));
            chat = new ChatController(this, new ChatController.Ui() {
                public void showBubble(String t, boolean user) { showBubbleText(t, user); }
                public void hideBubble(long ms) { scheduleHideBubble(ms); }
                public void setBusy(boolean b) { sendBtn.setEnabled(!b); sendBtn.setText(b ? "…" : "보내기"); }
                public void notice(String m) { Toast.makeText(MainActivity.this, m, Toast.LENGTH_LONG).show(); }
                public void showThought(String kind, String text) {
                    if (hideThoughtTask != null) uiHandler.removeCallbacks(hideThoughtTask);
                    if (kind.equals("wait_start")) thoughtView.waitStart();            // 서버 응답을 기다리는 동안 '생각중...'
                    else if (kind.equals("wait_end")) thoughtView.waitEnd();
                    else thoughtView.add(kind, text);
                    placeThoughtAtHead();
                }
                public void endThoughts(long afterMs) { scheduleHideThought(afterMs); }
            }, avatar, com.live2d.demo.chat.GeminiClient.DEFAULT_MODEL, browserHost(), systemInfo());
        } catch (Throwable e) {
            Toast.makeText(this, "채팅을 시작하지 못했어요: " + e.getMessage(), Toast.LENGTH_LONG).show();
            JniBridgeJava.DIAG.add("채팅 초기화 실패: " + e);
            return;
        }
        setupVoice();
        micBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { toggleMic(); } });
        micBtn.setOnLongClickListener(new View.OnLongClickListener() { public boolean onLongClick(View v) { switchVoiceLang(); return true; } });
        if (chat.restoredCount() > 0 || chat.hasSummary()) showBubbleText("다시 만나서 반가워요! 지난 대화를 기억하고 있어요.", false);
        else showBubbleText("안녕하세요! 말을 걸어 주세요.", false);
        scheduleHideBubble(4000);
        // 폰의 모든 파일 접근: 처음 한 번만 안내(메뉴에서 언제든 다시 열 수 있다)
        uiHandler.postDelayed(new Runnable() { public void run() { StorageAccess.askOnce(MainActivity.this, prefs); } }, 1800);
    }

    private String readAsset(String name) throws java.io.IOException {
        try (java.io.InputStream is = getAssets().open(name)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096]; int n; while ((n = is.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        }
    }

    // ---------------------------------------------------------------- 반응형 입력줄·키보드
    private LinearLayout bottomBar;
    private int imeHeight = 0;

    /** 입력줄 버튼: 최소 48dp 높이(터치 영역), 글자가 길어도 줄바꿈 없이 한 줄. weight 로 화면 폭에 맞춰 늘어난다. */
    private Button barButton(String label, float weight) {
        Button b = new Button(this);
        b.setText(label); b.setAllCaps(false); b.setSingleLine(true);
        b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48)); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(4), 0, dp(4), 0); b.setTextSize(15f);
        return b;
    }
    private LinearLayout.LayoutParams barLp(int w, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, dp(48), weight);
        lp.leftMargin = dp(3); lp.rightMargin = dp(3);
        return lp;
    }

    /**
     * 키보드가 올라오면 입력줄을 그 높이만큼 올린다. 이 앱은 시스템바를 숨기는 전체화면이라 adjustResize 만으로는 입력줄이 키보드에 가려진다.
     * API 30+ 는 WindowInsets 의 ime 높이를, 그 아래 버전은 화면에 보이는 영역(getWindowVisibleDisplayFrame)이 줄어든 만큼을 쓴다.
     */
    private void installKeyboardInsets(final FrameLayout root, final View bottom) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                    int nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                    applyKeyboardHeight(bottom, Math.min(Math.max(0, ime - nav), (int) (v.getHeight() * 0.7f)));
                    return insets;
                }
            });
            root.requestApplyInsets();
        }
        // 모든 버전에서 보조로 쓴다(일부 기기는 전체화면에서 ime 인셋을 0 으로 준다)
        root.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                // 이 앱은 작은 창(팝업·분할 화면)으로도 뜬다. 창이 화면의 일부면 '창 아래~화면 아래' 간격을 키보드로 오인하지 않도록,
                // 보이는 영역(getWindowVisibleDisplayFrame)이 내 창의 아래 끝을 얼마나 침범하는지만 본다.
                android.graphics.Rect vis = new android.graphics.Rect();
                root.getWindowVisibleDisplayFrame(vis);
                int[] loc = new int[2];
                root.getLocationOnScreen(loc);
                int windowBottom = loc[1] + root.getHeight();                 // 내 창의 아래 끝(화면 좌표)
                int overlap = windowBottom - vis.bottom;                       // 키보드·시스템 UI 가 내 창 아래쪽을 덮은 높이
                int h = overlap > root.getHeight() * 0.12f ? Math.min(overlap, (int) (root.getHeight() * 0.7f)) : 0;
                applyKeyboardHeight(bottom, h);
            }
        });
    }

    private void applyKeyboardHeight(View bottom, int h) {
        if (h == imeHeight) return;
        imeHeight = h;
        bottom.setTranslationY(-h);                           // 입력줄을 키보드 위로 올린다(레이아웃을 다시 짜지 않아 깜빡임이 없다)
        if (splitOn && bubble != null) bubble.setTranslationY(-h);   // 분할 중 말풍선은 입력창 위에 붙어 있으니 같이 올라간다
        placeThoughtAtHead();                                 // 풍선 위치도 다시 맞춘다
    }

    /** 입력줄이 차지하는 높이(첨부 칩 줄 포함): 아바타·풍선이 이 아래로 가려지지 않게 배치할 때 쓴다. */
    private int bottomBarHeight() { return bottomBar == null ? 0 : bottomBar.getHeight(); }

    private void submit() {
        if (chat == null) return;
        sendNow(input.getText().toString().trim(), true);
    }

    /**
     * 글·음성 어느 쪽이든 같은 경로로 보낸다: 보낼 첨부(pending)를 함께 보내고 비운다.
     * (이전에는 음성 결과만 chat.ask(text) 로 첨부 없이 보내, 사진을 올려 두고 말로 물으면 사진이 안 갔다.)
     */
    private void sendNow(String t, boolean fromText) {
        if (chat == null) return;
        if (t == null) t = "";
        t = t.trim();
        if (t.isEmpty() && pending.isEmpty()) return;
        if (t.equals("/새대화") || t.equals("/new")) { input.setText(""); if (chat.newConversation()) afterConversationChanged(); return; }
        if (t.equals("/대화") || t.equals("/chats")) { input.setText(""); openConversations(); return; }
        input.setText("");
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        java.util.List<org.json.JSONObject> atts = new java.util.ArrayList<>(pending);
        pending.clear();
        renderChips();
        clearThoughts();                                   // 새 질문: 지난 생각은 지우고 새로 시작
        if (!fromText) showBubbleText(t.isEmpty() ? "(첨부만 보냈어요)" : t, true);
        chat.ask(t, atts);
    }

    private void showBubbleText(String text, boolean user) {
        if (hideBubbleTask != null) uiHandler.removeCallbacks(hideBubbleTask);
        bubble.setText(text);
        bubble.setTextColor(user ? 0xFF1A4D8F : 0xFF222222);
        bubble.setVisibility(View.VISIBLE);
    }

    private void clearThoughts() {
        if (hideThoughtTask != null) uiHandler.removeCallbacks(hideThoughtTask);
        if (thoughtView != null) thoughtView.clear();
    }

    private void scheduleHideThought(long ms) {
        if (hideThoughtTask != null) uiHandler.removeCallbacks(hideThoughtTask);
        hideThoughtTask = new Runnable() { public void run() { if (thoughtView != null) thoughtView.clear(); } };
        uiHandler.postDelayed(hideThoughtTask, ms);
    }

    private void scheduleHideBubble(long ms) {
        if (hideBubbleTask != null) uiHandler.removeCallbacks(hideBubbleTask);
        hideBubbleTask = new Runnable() { public void run() { bubble.setVisibility(View.GONE); } };
        uiHandler.postDelayed(hideBubbleTask, ms);
    }

    // ---------------------------------------------------------------- 파일 첨부 / 대화 목록
    private void pickFiles() {
        if (chat == null) return;
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true);
        try { startActivityForResult(i, REQ_PICK); }
        catch (Exception e) { Toast.makeText(this, "파일 선택기를 열 수 없어요.", Toast.LENGTH_SHORT).show(); }
    }

    @Override protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == StorageAccess.REQ_STORAGE) {
            Toast.makeText(this, StorageAccess.hasAllFiles(this) ? "폰의 모든 파일에 접근할 수 있어요." : "허용하지 않았어요. 메뉴에서 언제든 다시 설정할 수 있어요.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null || chat == null) return;
        final java.util.List<android.net.Uri> uris = new java.util.ArrayList<>();
        if (data.getClipData() != null) for (int k = 0; k < data.getClipData().getItemCount(); k++) uris.add(data.getClipData().getItemAt(k).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (uris.isEmpty()) return;
        Toast.makeText(this, "파일을 담는 중… (" + uris.size() + "개)", Toast.LENGTH_SHORT).show();
        // 큰 영상은 복사에 시간이 걸리므로 화면을 막지 않게 백그라운드에서
        new Thread(new Runnable() { public void run() {
            for (final android.net.Uri u : uris) {
                try (java.io.InputStream in = getContentResolver().openInputStream(u)) {
                    final org.json.JSONObject att = chat.addUpload(in, displayName(u));
                    uiHandler.post(new Runnable() { public void run() { pending.add(att); renderChips(); } });
                } catch (final Exception e) {
                    uiHandler.post(new Runnable() { public void run() { Toast.makeText(MainActivity.this, "담지 못했어요: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), Toast.LENGTH_LONG).show(); } });
                }
            }
        } }, "upload-copy").start();
    }

    private String displayName(android.net.Uri u) {
        try (android.database.Cursor c = getContentResolver().query(u, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) { String n = c.getString(0); if (n != null && !n.isEmpty()) return n; }
        } catch (Exception ignore) { }
        String p = u.getLastPathSegment();
        return p == null ? "file" : p.substring(p.lastIndexOf('/') + 1);
    }

    /** 보낼 첨부를 입력줄 위에 작은 카드(썸네일+이름+✕)로 보여 준다. 카드를 누르면 미리보기. */
    private void renderChips() {
        chipRow.removeAllViews();
        if (pending.isEmpty()) { chipScroll.setVisibility(View.GONE); return; }
        chipScroll.setVisibility(View.VISIBLE);
        for (final org.json.JSONObject att : pending) {
            LinearLayout c = new LinearLayout(this);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setGravity(Gravity.CENTER_HORIZONTAL);
            c.setPadding(dp(4), dp(4), dp(4), dp(4));
            GradientDrawable g = new GradientDrawable(); g.setColor(0x33FFFFFF); g.setCornerRadius(dp(8)); c.setBackground(g);
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            java.io.File t = chat.thumbnail(att);
            android.graphics.Bitmap bm = t == null ? null : android.graphics.BitmapFactory.decodeFile(t.getAbsolutePath());
            if (bm != null) iv.setImageBitmap(bm); else iv.setBackgroundColor(0xFF4A6FA5);
            c.addView(iv, new LinearLayout.LayoutParams(dp(56), dp(56)));
            TextView n = new TextView(this);
            String nm = att.optString("name");
            n.setText(nm.length() > 10 ? nm.substring(0, 9) + "…" : nm); n.setTextColor(0xFFDDE1F0); n.setTextSize(10f); n.setMaxLines(1);
            c.addView(n);
            TextView x = new TextView(this);
            x.setText("✕ 빼기"); x.setTextColor(0xFFFF8A8A); x.setTextSize(10f);
            c.addView(x);
            c.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { com.live2d.demo.chat.ConversationsDialog.preview(MainActivity.this, att); } });
            x.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pending.remove(att); renderChips(); } });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(6);
            chipRow.addView(c, lp);
        }
    }

    private void openConversations() {
        if (chat == null) return;
        new com.live2d.demo.chat.ConversationsDialog(this, chat, new com.live2d.demo.chat.ConversationsDialog.OnChanged() {
            public void run() { afterConversationChanged(); }
        }).show();
    }

    /** 대화를 바꾸거나 새로 만든 뒤: 보낼 첨부를 비우고 알려 준다. */
    private void afterConversationChanged() {
        pending.clear();
        renderChips();
        showBubbleText("'" + chat.currentTitle() + "' 대화로 이동했어요.", false);
        scheduleHideBubble(2500);
    }

    private void showMenu() {
        final String[] items = {"대화 기억 초기화", "말 멈추기", "폰의 모든 파일 접근 " + (StorageAccess.hasAllFiles(this) ? "(허용됨)" : "(허용 필요)")};
        new android.app.AlertDialog.Builder(this).setItems(items, new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int which) {
                if (which == 0 && chat != null) { chat.resetMemory(); Toast.makeText(MainActivity.this, "대화 기억을 초기화했어요.", Toast.LENGTH_SHORT).show(); }
                else if (which == 1 && chat != null) chat.stopSpeaking();
                else if (which == 2) StorageAccess.explainAndOpen(MainActivity.this);
            }
        }).show();
    }

    // ---------------------------------------------------------------- 음성인식 버튼
    private String voicePrefix = "";                     // 음성 인식을 시작할 때 입력창에 이미 있던 글

    private void setupVoice() {
        voice = new VoiceInput(this, new VoiceInput.Callback() {
            public void onPartial(String text) { String all = voicePrefix + text; input.setText(all); input.setSelection(all.length()); }
            public void onResult(String text) { String all = (voicePrefix + (text == null ? "" : text)).trim(); voicePrefix = ""; input.setText(""); sendNow(all, false); }    // 입력창에 쓰던 글도 함께, 첨부가 있으면 그것도 함께 보낸다
            public void onError(String msg) { Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show(); }
            public void onStateChanged(boolean listening) { micBtn.setText(listening ? "⏺" : "🎤"); }
        });
    }

    private void toggleMic() {
        if (voice == null) return;
        if (voice.isListening()) { voice.stop(); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (chat != null) chat.stopSpeaking();           // AI 말소리가 마이크로 들어가지 않게 먼저 멈춘다
        String typed = input.getText().toString().trim();
        voicePrefix = typed.isEmpty() ? "" : typed + " ";                 // 입력창에 쓰던 글은 지우지 않고 음성 글 앞에 붙인다
        voice.start();
    }

    private void switchVoiceLang() {
        if (voice == null) return;
        boolean ko = voice.language().startsWith("ko");
        voice.setLanguage(ko ? "en-US" : "ko-KR");
        Toast.makeText(this, ko ? "음성인식: English" : "음성인식: 한국어", Toast.LENGTH_SHORT).show();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_MIC) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) toggleMic();
            else Toast.makeText(this, "마이크 권한이 없으면 음성으로 말할 수 없어요.", Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- 브라우저(WebView) 도구용
    private BrowserTools.Host browserHost() {
        return new BrowserTools.Host() {
            public WebView webView() { return ensureBrowser(); }
            public void showBrowser(boolean visible) { setBrowserVisible(visible); }
        };
    }

    /**
     * 브라우저를 보이거나 숨긴다. 보이면 화면을 위·아래 반반으로 나눈다:
     * 위 절반 = 브라우저, 아래 절반 = AI(아바타 + 말풍선·생각 풍선 + 입력창 전체, 가려지거나 잘리지 않고 절반 크기로 줄어든다).
     * 아바타 GLSurfaceView 와 채팅 UI(root)를 같은 아래 절반 영역에 맞추면 말풍선·생각 풍선·머리 위치·키보드 계산이 모두 그 영역 안에서 그대로 맞는다
     * (네이티브는 surface 크기가 바뀌면 OnSurfaceChanged 로 투영을 다시 잡아 모델 전체가 항상 보이게 그린다).
     */
    private void setBrowserVisible(boolean visible) {
        if (visible) ensureBrowser();
        if (browserPanel == null) return;
        browserPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
        applySplit(visible);
    }

    /** 위 절반을 브라우저에 내주고 AI 영역을 아래 절반으로 줄이거나(on) 원래대로 되돌린다(off). 고정 픽셀이 아니라 부모 높이 기준이라 분할 화면·가로 모드에서도 맞는다. */
    private void applySplit(boolean on) {
        if (rootLayout == null || !(rootLayout.getParent() instanceof FrameLayout)) return;
        final FrameLayout content = (FrameLayout) rootLayout.getParent();
        final int h = content.getHeight() > 0 ? content.getHeight() : getResources().getDisplayMetrics().heightPixels;
        final com.live2d.demo.chat.SplitLayout sl = com.live2d.demo.chat.SplitLayout.of(h, on);
        splitOn = on;
        layoutBubble();                                                                                // 말풍선을 분할 상태에 맞는 자리로
        if (browserPanel != null && browserPanel.getLayoutParams() != null) {
            FrameLayout.LayoutParams bl = (FrameLayout.LayoutParams) browserPanel.getLayoutParams();
            int bh = on ? sl.browserH : com.live2d.demo.chat.SplitLayout.of(h, true).browserH;     // 닫혀 있어도 다음에 열 때 맞는 높이를 미리 둔다
            if (bl.height != bh) { bl.height = bh; browserPanel.setLayoutParams(bl); }
        }
        for (View v : new View[]{glSurfaceView, rootLayout}) {
            if (v == null || !(v.getLayoutParams() instanceof FrameLayout.LayoutParams)) continue;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
            if (lp.topMargin != sl.aiTop) { lp.topMargin = sl.aiTop; v.setLayoutParams(lp); }
        }
        // 영역이 바뀌었으니 생각 풍선 위치를 새 크기 기준으로 다시 잡는다(레이아웃이 끝난 뒤)
        rootLayout.post(new Runnable() { @Override public void run() { placeThoughtAtHead(); } });
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView ensureBrowser() {
        if (browser != null) return browser;
        browserPanel = new FrameLayout(this);
        browserPanel.setBackgroundColor(0xFFFFFFFF);
        browser = new WebView(this);
        WebSettings st = browser.getSettings();
        st.setJavaScriptEnabled(true); st.setDomStorageEnabled(true); st.setLoadWithOverviewMode(true);
        browser.setWebViewClient(new WebViewClient());
        browserPanel.addView(browser, new FrameLayout.LayoutParams(-1, -1));
        Button close = new Button(this); close.setText("닫기"); close.setAllCaps(false);
        close.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { setBrowserVisible(false); } });
        browserPanel.addView(close, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        // root 안이 아니라 root 의 부모(Activity 콘텐츠)에 붙인다: root 는 아래 절반으로 옮겨지므로 그 안에 있으면 같이 내려가 버린다.
        // GL·root 보다 나중에 붙여 같은 위쪽 영역에서 가장 위에 오게 하되, 두 뷰는 아래 절반으로 물러나 있어 겹치지 않는다.
        int h;
        if (rootLayout.getParent() instanceof FrameLayout) {
            FrameLayout content = (FrameLayout) rootLayout.getParent();
            h = content.getHeight() > 0 ? content.getHeight() : getResources().getDisplayMetrics().heightPixels;
            content.addView(browserPanel, new FrameLayout.LayoutParams(-1, com.live2d.demo.chat.SplitLayout.of(h, true).browserH, Gravity.TOP));
        } else {                                     // 예상 밖 구조: 분할은 못 하지만 브라우저는 예전처럼 root 위에 띄워 기능은 잃지 않는다
            h = getResources().getDisplayMetrics().heightPixels;
            rootLayout.addView(browserPanel, new FrameLayout.LayoutParams(-1, (int) (h * 0.62), Gravity.TOP));
        }
        browserPanel.setVisibility(View.GONE);
        return browser;
    }

    // ---------------------------------------------------------------- 기기 정보(system_status 도구)
    private SystemTools.Info systemInfo() {
        return new SystemTools.Info() {
            public String battery() {
                android.content.Intent i = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                if (i == null) return "알 수 없음";
                int lv = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), sc = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                int st = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                boolean ch = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
                return (lv * 100 / Math.max(1, sc)) + "%" + (ch ? " (충전 중)" : "");
            }
            public String memory() {
                android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi);
                return String.format(java.util.Locale.US, "사용 %.1fGB / 전체 %.1fGB", (mi.totalMem - mi.availMem) / 1e9, mi.totalMem / 1e9);
            }
            public String storage() {
                android.os.StatFs sf = new android.os.StatFs(getFilesDir().getAbsolutePath());
                return String.format(java.util.Locale.US, "여유 %.1fGB / 전체 %.1fGB", sf.getAvailableBytes() / 1e9, sf.getTotalBytes() / 1e9);
            }
            public String network() {
                try {
                    android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                    android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
                    if (nc == null) return "연결 없음";
                    if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return "Wi-Fi";
                    if (nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) return "모바일 데이터";
                    return "연결됨";
                } catch (Throwable e) { return "알 수 없음"; }
            }
            public String device() { return Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE; }
        };
    }

    /** 16ms 마다 아바타 파라미터를 GL 스레드로 보낸다. */
    private void startAvatarLoop() {
        if (avatar == null || avatarLoopOn) return;
        avatarLoopOn = true;
        // 화면 주사율에 맞춰 호출되는 Choreographer 로 구동한다. postDelayed(16) 은 주기가 '16ms + 작업시간 + 지연'으로 밀려
        // 화면 갱신과 어긋나고 프레임이 건너뛰는 것처럼 보인다.
        final long[] last = { 0 };
        android.view.Choreographer.getInstance().postFrameCallback(new android.view.Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNanos) {
                if (last[0] != 0) {
                    double dt = Math.min(0.05, (frameTimeNanos - last[0]) / 1e9);
                    avatar.tick(dt);
                }
                last[0] = frameTimeNanos;
                android.view.Choreographer.getInstance().postFrameCallback(this);
            }
        });
    }

    /** 폰에서 파라미터 제어가 되는지 확인하는 데모: 입을 말하듯 벌리고 고개를 살짝 흔든다. */
    private void startDemo() {
        final Handler h = new Handler(Looper.getMainLooper());
        final long t0 = System.nanoTime();
        h.post(new Runnable() {
            @Override
            public void run() {
                final double t = (System.nanoTime() - t0) / 1e9;
                // 약 4음절/초 정도로 열렸다 닫히는 입 (말하는 듯한 리듬)
                final float mouth = (float) Math.max(0.0, Math.sin(t * 7.0) * 0.5 + 0.35 * Math.sin(t * 2.3) + 0.15);
                final float angle = (float) (Math.sin(t * 0.9) * 8.0);
                glSurfaceView.queueEvent(new Runnable() {
                    @Override
                    public void run() {
                        JniBridgeJava.nativeSetParam("ParamMouthOpenY", Math.min(1f, mouth));
                        JniBridgeJava.nativeSetParam("ParamAngleX", angle);
                    }
                });
                h.postDelayed(this, 16);
            }
        });
    }

    /** 직전 크래시 기록과 네이티브 진단 메시지를 화면 위에 표시한다. 터치하면 닫힌다. */
    private void showDiag(final java.io.File crashFile) {
        final TextView tv = new TextView(this);
        tv.setTextColor(Color.WHITE); tv.setBackgroundColor(0xCC000000); tv.setTextSize(11f);
        tv.setPadding(16, 48, 16, 16); tv.setVisibility(View.GONE);
        addContentView(tv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        tv.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { v.setVisibility(View.GONE); } });
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() { @Override public void run() {
            StringBuilder sb = new StringBuilder();
            try {
                java.io.File pt = new java.io.File(getFilesDir(), "native_trace_prev.txt");
                if (pt.exists() && pt.length() > 0) {
                    java.io.BufferedReader tr = new java.io.BufferedReader(new java.io.FileReader(pt));
                    String last = null, ln; while ((ln = tr.readLine()) != null) last = ln; tr.close();
                    sb.append("[이전 실행 마지막 단계] ").append(last).append("\n");
                }
            } catch (Throwable ignore) {}
            try {
                if (crashFile.exists()) {
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(crashFile));
                    String line; sb.append("[직전 크래시]\n");
                    while ((line = br.readLine()) != null) sb.append(line).append("\n");
                    br.close(); crashFile.delete();
                }
            } catch (Throwable ignore) {}
            if (!JniBridgeJava.DIAG.isEmpty()) {
                sb.append("[진단]\n"); for (String d : JniBridgeJava.DIAG) sb.append(d).append("\n");
            }
            if (sb.length() > 0) { tv.setText(sb.toString() + "\n(터치하면 닫힘)"); tv.setVisibility(View.VISIBLE); }
        } }, 2500);
    }

    @Override
    protected void onStart() {
        super.onStart();
        JniBridgeJava.nativeOnStart();
    }

    @Override
    protected void onResume() {
        super.onResume();
        glSurfaceView.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        glSurfaceView.onPause();
        JniBridgeJava.nativeOnPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        JniBridgeJava.nativeOnStop();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        JniBridgeJava.nativeOnDestroy();
    }

    private GLSurfaceView glSurfaceView;
    private GLRenderer glRenderer;
}
