/**
 * Copyright(c) Live2D Inc. All rights reserved.
 *
 * Use of this source code is governed by the Live2D Open Software license
 * that can be found at https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html.
 */

package com.live2d.demo;

import android.app.Activity;
import android.content.Context;

import java.io.IOException;
import java.io.InputStream;

public class JniBridgeJava {
    // Native -----------------------------------------------------------------

    public static native void nativeOnStart();

    public static native void nativeOnPause();

    public static native void nativeOnStop();

    public static native void nativeOnDestroy();

    public static native void nativeOnSurfaceCreated();

    public static native void nativeOnSurfaceChanged(int width, int height);

    public static native void nativeOnDrawFrame();

    public static native void nativeOnTouchesBegan(float pointX, float pointY);

    public static native void nativeOnTouchesEnded(float pointX, float pointY);

    public static native void nativeOnTouchesMoved(float pointX, float pointY);

    /** 파라미터를 지정값으로 고정 (예: ParamMouthOpenY 0~1). 매 프레임 마지막에 적용된다. */
    public static native void nativeSetParam(String id, float value);

    public static native void nativeClearParam(String id);

    /** 한 프레임의 파라미터 전체를 한 번에 보낸다(JNI 호출·문자열 변환 횟수를 줄여 프레임 끊김 방지). ids[0..n) 의 값이 vals[0..n). */
    public static native void nativeSetParams(String[] ids, float[] vals, int n);

    public static native void nativeSetTracePath(String path);

    // Java -----------------------------------------------------------------

    public static void SetContext(Context context) {
        JniBridgeJava.context = context;
    }

    public static void SetActivityInstance(Activity activity) {
        activityInstance = activity;
    }

    public static byte[] LoadFile(String filePath) {
        InputStream fileData = null;
        try {
            fileData = context.getAssets().open(filePath);
            int fileSize = fileData.available();
            byte[] fileBuffer = new byte[fileSize];
            fileData.read(fileBuffer, 0, fileSize);
            return fileBuffer;
        } catch (IOException e) {
            e.printStackTrace();
            return null;
        } finally {
            try {
                if (fileData != null) {
                    fileData.close();
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    /** 네이티브 쪽 진단 메시지를 모아 화면에 표시한다 (크래시 원인 파악용). */
    public static final java.util.List<String> DIAG = new java.util.concurrent.CopyOnWriteArrayList<String>();
    public static void ReportDiag(String msg) { DIAG.add(msg); android.util.Log.i("AvatarDIAG", msg); }          // 진단 기록은 logcat 에도 바로 남긴다(에뮬레이터 시험이 짧아도 읽을 수 있게)

    public static void MoveTaskToBack() {
        activityInstance.moveTaskToBack(true);
    }

    private static Activity activityInstance;
    private static Context context;
    private static final String LIBRARY_NAME = "Demo";


    static {
        System.loadLibrary(LIBRARY_NAME);
    }
}
