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
        // 모델 로드가 끝나기 전에는 파라미터를 건드리지 않는다 (3초 뒤 데모 시작)
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { startDemo(); }
        }, 3000);
        showDiag(crashFile);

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
