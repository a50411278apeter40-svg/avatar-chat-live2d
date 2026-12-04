package com.live2d.demo.chat;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

/**
 * '폰의 모든 파일' 접근 권한.
 *  - 안드로이드 11(API 30) 이상: '모든 파일 액세스'(MANAGE_EXTERNAL_STORAGE). 시스템 대화상자가 없고, 설정 화면에서 사용자가 직접 켜야 한다.
 *  - 안드로이드 10 이하(API 26~29): 저장공간 읽기/쓰기 런타임 권한.
 * 허용하지 않아도 앱은 계속 쓸 수 있다(앱 작업 폴더와 올린 파일은 권한 없이 된다).
 */
public final class StorageAccess {
    private StorageAccess() { }

    public static final int REQ_STORAGE = 72;
    private static final String PREF_ASKED = "storage_asked";

    /** 지금 폰의 모든 파일에 접근할 수 있는가. */
    public static boolean hasAllFiles(Activity a) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return a.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                && (Build.VERSION.SDK_INT >= 29 || a.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED);
    }

    /** 처음 한 번만 안내(이미 허용했거나 이미 물었으면 아무것도 하지 않는다). 사용자가 '나중에' 를 눌러도 다시 묻지 않는다. 메뉴에서는 언제든 다시 열 수 있다. */
    public static void askOnce(final Activity a, SharedPreferences prefs) {
        if (hasAllFiles(a) || prefs.getBoolean(PREF_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_ASKED, true).apply();
        explainAndOpen(a);
    }

    /** 이유를 먼저 설명한 뒤 설정 화면(또는 권한 요청)으로 보낸다. */
    public static void explainAndOpen(final Activity a) {
        if (hasAllFiles(a)) { android.widget.Toast.makeText(a, "이미 폰의 모든 파일에 접근할 수 있어요.", android.widget.Toast.LENGTH_SHORT).show(); return; }
        new android.app.AlertDialog.Builder(a)
                .setTitle("폰의 모든 파일 접근")
                .setMessage("AI 가 폰 안의 파일(다운로드·사진·문서 등)을 찾고, 읽고, 정리하려면 '모든 파일 액세스' 권한이 필요해요.\n\n"
                        + "다음 화면에서 이 앱을 찾아 스위치를 켜 주세요. 허용하지 않아도 앱은 쓸 수 있지만, AI 는 앱 안의 파일과 올린 파일만 다룰 수 있어요.\n\n"
                        + "※ 파일을 지우거나 옮기는 일은 사용자가 요청했을 때만 해요.")
                .setPositiveButton("설정 열기", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { open(a); }
                })
                .setNegativeButton("나중에", null)
                .show();
    }

    public static void open(Activity a) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + a.getPackageName()));
                a.startActivityForResult(i, REQ_STORAGE);
            } else {
                a.requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            }
        } catch (Exception e) {
            try {      // 일부 기기는 앱별 화면이 없다: 모든 앱 목록 화면으로
                a.startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), REQ_STORAGE);
            } catch (Exception e2) {
                android.widget.Toast.makeText(a, "설정 화면을 열지 못했어요. 설정 > 앱 > 이 앱 > 권한에서 '모든 파일'을 허용해 주세요.", android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }
}
