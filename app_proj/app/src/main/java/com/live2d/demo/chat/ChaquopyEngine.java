package com.live2d.demo.chat;

import android.content.Context;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import com.live2d.demo.chat.tools.PythonTool;

/**
 * 폰 안에서 진짜 CPython 을 돌리는 엔진(Chaquopy). 실행기는 python/avatar_pyexec.py 이고,
 * 시간 제한·오류 정리·출력 제한은 그 파일이 맡는다(데스크톱·iOS 와 같은 파일).
 * 파이썬은 처음 부를 때 시작하므로(수백 ms) 앱 시작 속도에 영향이 없다.
 */
public final class ChaquopyEngine implements PythonTool.PyEngine {
    private final Context ctx;
    private final java.io.File workDir;
    private PyObject module;

    /** workDir: 파이썬이 파일을 만들고 읽는 작업 폴더(파일 도구의 workspace 와 같은 폴더). */
    public ChaquopyEngine(Context ctx, java.io.File workDir) { this.ctx = ctx.getApplicationContext(); this.workDir = workDir; }

    private synchronized PyObject mod() {
        if (module == null) {
            if (!Python.isStarted()) Python.start(new AndroidPlatform(ctx));
            module = Python.getInstance().getModule("avatar_pyexec");
            if (workDir != null) module.callAttr("set_workdir", workDir.getAbsolutePath());
        }
        return module;
    }

    @Override public synchronized String run(String code, double timeoutSeconds, boolean reset) {
        try {
            return mod().callAttr("run", code, timeoutSeconds, reset).toString();
        } catch (Throwable e) {
            return "오류: 파이썬 엔진 오류(" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
        }
    }

    @Override public synchronized String info() {
        try { return mod().callAttr("info").toString(); } catch (Throwable e) { return "파이썬 엔진 사용 불가: " + e.getMessage(); }
    }
}
