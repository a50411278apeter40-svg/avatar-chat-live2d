package com.live2d.demo.chat;

import android.content.Context;
import android.net.Uri;

import androidx.core.content.FileProvider;

import java.io.File;

/** 올린 파일을 다른 앱으로 열 때 쓰는 content:// 주소를 만든다(앱 전용 폴더 history/ 안의 파일만). */
public final class AttachmentProvider {
    private AttachmentProvider() { }

    public static Uri uriFor(Context c, File f) {
        return FileProvider.getUriForFile(c, c.getPackageName() + ".files", f);
    }
}
