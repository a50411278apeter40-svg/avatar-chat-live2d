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
        int bubbleBottom = (bubble != null && bubble.getVisibility() == View.VISIBLE && bubble.getHeight() > 0) ? bubble.getBottom() : dp(48);
        int sideMargin = dp(8);
        int maxW = sw - sideMargin * 2;
        thoughtView.setTailDown(true, cx - sideMargin);
        // 최대 높이를 먼저 계산해 뷰에 알린 뒤(넘치는 오래된 줄이 빠진다) 실제 크기를 잰다
        int tailH = dp(22);                                                                  // ThoughtCloudView 의 tailH 와 같아야 한다(다르면 꼬리가 얼굴을 덮거나 풍선이 어긋난다)
        com.live2d.demo.chat.HeadLayout.Phone probe = com.live2d.demo.chat.HeadLayout.phone(topY, eyeY, modelH, bubbleBottom, dp(8), tailH, dp(400));
        thoughtView.setMaxBodyHeight(probe.maxBodyH);
        thoughtView.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED);
        int bodyH = Math.max(thoughtView.bodyHeightPx(), 1);
        com.live2d.demo.chat.HeadLayout.Phone p = com.live2d.demo.chat.HeadLayout.phone(topY, eyeY, modelH, bubbleBottom, dp(8), tailH, bodyH);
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
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL); bar.setPadding(dp(10), dp(8), dp(10), dp(10));
        bottom.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        Button attachBtn = new Button(this); attachBtn.setText("📎"); attachBtn.setAllCaps(false);
        bar.addView(attachBtn, new LinearLayout.LayoutParams(dp(48), -2));
        input = new EditText(this);
        input.setHint("말을 걸어 보세요"); input.setHintTextColor(0xFF999999); input.setTextColor(0xFFFFFFFF);
        input.setSingleLine(true); input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        GradientDrawable ib = new GradientDrawable(); ib.setColor(0x33FFFFFF); ib.setCornerRadius(dp(20));
        input.setBackground(ib); input.setPadding(dp(16), dp(8), dp(16), dp(8));
        bar.addView(input, new LinearLayout.LayoutParams(0, -2, 1f));
        micBtn = new Button(this); micBtn.setText("🎤"); micBtn.setAllCaps(false);
        bar.addView(micBtn, new LinearLayout.LayoutParams(dp(52), -2));
        sendBtn = new Button(this); sendBtn.setText("보내기"); sendBtn.setAllCaps(false);
        bar.addView(sendBtn, new LinearLayout.LayoutParams(-2, -2));
        Button chatsBtn = new Button(this); chatsBtn.setText("💬"); chatsBtn.setAllCaps(false);
        bar.addView(chatsBtn, new LinearLayout.LayoutParams(dp(48), -2));
        Button menu = new Button(this); menu.setText("⋮"); menu.setAllCaps(false);
        bar.addView(menu, new LinearLayout.LayoutParams(dp(44), -2));
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(bottom, barLp);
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

    private void submit() {
        if (chat == null) return;
        String t = input.getText().toString().trim();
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
    private void setupVoice() {
        voice = new VoiceInput(this, new VoiceInput.Callback() {
            public void onPartial(String text) { input.setText(text); input.setSelection(text.length()); }
            public void onResult(String text) { input.setText(""); if (chat != null) { clearThoughts(); showBubbleText(text, true); chat.ask(text); } }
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
            public void showBrowser(boolean visible) { if (browserPanel != null) browserPanel.setVisibility(visible ? View.VISIBLE : View.GONE); else if (visible) { ensureBrowser(); browserPanel.setVisibility(View.VISIBLE); } }
        };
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
        close.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { browserPanel.setVisibility(View.GONE); } });
        browserPanel.addView(close, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, (int) (getResources().getDisplayMetrics().heightPixels * 0.62), Gravity.TOP);
        lp.bottomMargin = dp(60);
        rootLayout.addView(browserPanel, lp);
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
