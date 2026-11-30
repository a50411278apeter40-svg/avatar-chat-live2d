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

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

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

        // 하단 입력줄
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL); bar.setPadding(dp(10), dp(8), dp(10), dp(10));
        bar.setBackgroundColor(0xB0000000);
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
        Button menu = new Button(this); menu.setText("⋮"); menu.setAllCaps(false);
        bar.addView(menu, new LinearLayout.LayoutParams(dp(44), -2));
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(bar, barLp);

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
            }, avatar, prefs.getString("api_key", ""), "gemma-4-26b-a4b-it", browserHost(), systemInfo());
        } catch (Throwable e) {
            Toast.makeText(this, "채팅을 시작하지 못했어요: " + e.getMessage(), Toast.LENGTH_LONG).show();
            JniBridgeJava.DIAG.add("채팅 초기화 실패: " + e);
            return;
        }
        setupVoice();
        micBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { toggleMic(); } });
        micBtn.setOnLongClickListener(new View.OnLongClickListener() { public boolean onLongClick(View v) { switchVoiceLang(); return true; } });
        if (!chat.hasKey()) uiHandler.postDelayed(new Runnable() { public void run() { askApiKey(); } }, 600);
        else if (chat.restoredCount() > 0 || chat.hasSummary()) showBubbleText("다시 만나서 반가워요! 지난 대화를 기억하고 있어요.", false);
        else showBubbleText("안녕하세요! 말을 걸어 주세요.", false);
        if (chat.hasKey()) scheduleHideBubble(4000);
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
        if (t.isEmpty()) return;
        input.setText("");
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        chat.ask(t);
    }

    private void showBubbleText(String text, boolean user) {
        if (hideBubbleTask != null) uiHandler.removeCallbacks(hideBubbleTask);
        bubble.setText(text);
        bubble.setTextColor(user ? 0xFF1A4D8F : 0xFF222222);
        bubble.setVisibility(View.VISIBLE);
    }

    private void scheduleHideBubble(long ms) {
        if (hideBubbleTask != null) uiHandler.removeCallbacks(hideBubbleTask);
        hideBubbleTask = new Runnable() { public void run() { bubble.setVisibility(View.GONE); } };
        uiHandler.postDelayed(hideBubbleTask, ms);
    }

    private void askApiKey() {
        final EditText e = new EditText(this);
        e.setHint("AIza..."); e.setSingleLine(true);
        e.setText(prefs.getString("api_key", ""));
        new android.app.AlertDialog.Builder(this)
                .setTitle("Gemini API 키")
                .setMessage("aistudio.google.com/apikey 에서 무료로 발급받은 키를 붙여 넣어 주세요. 이 폰에만 저장돼요.")
                .setView(e)
                .setCancelable(chat != null && chat.hasKey())
                .setPositiveButton("저장", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String k = e.getText().toString().trim();
                        if (k.isEmpty()) return;
                        prefs.edit().putString("api_key", k).apply();
                        chat.setApiKey(k);
                        showBubbleText("키를 저장했어요. 말을 걸어 보세요!", false);
                        scheduleHideBubble(3500);
                    }
                })
                .setNegativeButton("취소", null)
                .show();
    }

    private void showMenu() {
        final String[] items = {"API 키 바꾸기", "대화 기억 초기화", "말 멈추기"};
        new android.app.AlertDialog.Builder(this).setItems(items, new android.content.DialogInterface.OnClickListener() {
            public void onClick(android.content.DialogInterface d, int which) {
                if (which == 0) askApiKey();
                else if (which == 1 && chat != null) { chat.resetMemory(); Toast.makeText(MainActivity.this, "대화 기억을 초기화했어요.", Toast.LENGTH_SHORT).show(); }
                else if (which == 2 && chat != null) chat.stopSpeaking();
            }
        }).show();
    }

    // ---------------------------------------------------------------- 음성인식 버튼
    private void setupVoice() {
        voice = new VoiceInput(this, new VoiceInput.Callback() {
            public void onPartial(String text) { input.setText(text); input.setSelection(text.length()); }
            public void onResult(String text) { input.setText(""); if (chat != null) { showBubbleText(text, true); chat.ask(text); } }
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
