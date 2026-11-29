/**
 * Copyright(c) Live2D Inc. All rights reserved.
 *
 * Use of this source code is governed by the Live2D Open Software license
 * that can be found at https://www.live2d.com/eula/live2d-open-software-license-agreement_en.html.
 */

#include <vector>
#include <string>
#include <algorithm>
#include <jni.h>
#include "JniBridgeC.hpp"
#include "LAppMinimumDelegate.hpp"
#include "LAppPal.hpp"
#include "LAppMinimumLive2DManager.hpp"
#include "LAppMinimumModel.hpp"

using namespace Csm;

static JavaVM* g_JVM; // JavaVM is valid for all threads, so just save it globally
static jclass  g_JniBridgeJavaClass;
static jmethodID g_LoadFileMethodId;
static jmethodID g_MoveTaskToBackMethodId;
static jmethodID g_ReportDiagMethodId;

JNIEnv* GetEnv()
{
    JNIEnv* env = NULL;
    g_JVM->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

// The VM calls JNI_OnLoad when the native library is loaded
jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved)
{
    g_JVM = vm;

    JNIEnv *env;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK)
    {
        return JNI_ERR;
    }

    jclass clazz = env->FindClass("com/live2d/demo/JniBridgeJava");
    g_JniBridgeJavaClass = reinterpret_cast<jclass>(env->NewGlobalRef(clazz));
    g_LoadFileMethodId = env->GetStaticMethodID(g_JniBridgeJavaClass, "LoadFile", "(Ljava/lang/String;)[B");
    g_MoveTaskToBackMethodId = env->GetStaticMethodID(g_JniBridgeJavaClass, "MoveTaskToBack", "()V");
    g_ReportDiagMethodId = env->GetStaticMethodID(g_JniBridgeJavaClass, "ReportDiag", "(Ljava/lang/String;)V");

    return JNI_VERSION_1_6;
}

void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved)
{
    JNIEnv *env = GetEnv();
    env->DeleteGlobalRef(g_JniBridgeJavaClass);
}

char* JniBridgeC::LoadFileAsBytesFromJava(const char* filePath, unsigned int* outSize)
{
    JNIEnv *env = GetEnv();

    // ファイルロード
    jbyteArray obj = (jbyteArray)env->CallStaticObjectMethod(g_JniBridgeJavaClass, g_LoadFileMethodId, env->NewStringUTF(filePath));

    // ファイルが見つからなかったらnullが返ってくるためチェック
    if (!obj)
    {
        return NULL;
    }

    *outSize = static_cast<unsigned int>(env->GetArrayLength(obj));

    char* buffer = new char[*outSize];
    env->GetByteArrayRegion(obj, 0, *outSize, reinterpret_cast<jbyte *>(buffer));

    return buffer;
}

#include <cstdio>
#include <unistd.h>
static char g_TracePath[512] = {0};
void JniBridgeC::Trace(const char* step)
{
    if (!g_TracePath[0]) return;
    FILE* f = fopen(g_TracePath, "a");
    if (!f) return;
    fprintf(f, "%s\n", step);
    fflush(f); fsync(fileno(f)); fclose(f);
}

void JniBridgeC::ReportDiag(const char* msg)
{
    JNIEnv *env = GetEnv();
    if (!env || !g_ReportDiagMethodId) return;
    jstring js = env->NewStringUTF(msg);
    env->CallStaticVoidMethod(g_JniBridgeJavaClass, g_ReportDiagMethodId, js);
    env->DeleteLocalRef(js);
}

void JniBridgeC::MoveTaskToBack()
{
    JNIEnv *env = GetEnv();

    // アプリ終了
    env->CallStaticVoidMethod(g_JniBridgeJavaClass, g_MoveTaskToBackMethodId, NULL);
}

extern "C"
{
    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeSetTracePath(JNIEnv *env, jclass type, jstring path)
    {
        const char* p = env->GetStringUTFChars(path, nullptr);
        snprintf(g_TracePath, sizeof(g_TracePath), "%s", p);
        env->ReleaseStringUTFChars(path, p);
        FILE* f = fopen(g_TracePath, "w"); if (f) fclose(f);   // 새 실행마다 초기화
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnStart(JNIEnv *env, jclass type)
    {
        LAppMinimumDelegate::GetInstance()->OnStart();
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnPause(JNIEnv *env, jclass type)
    {
        LAppMinimumDelegate::GetInstance()->OnPause();
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnStop(JNIEnv *env, jclass type)
    {
        LAppMinimumDelegate::GetInstance()->OnStop();
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnDestroy(JNIEnv *env, jclass type)
    {
        LAppMinimumDelegate::GetInstance()->OnDestroy();
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnSurfaceCreated(JNIEnv *env, jclass type)
    {
        LAppMinimumDelegate::GetInstance()->OnSurfaceCreate();
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnSurfaceChanged(JNIEnv *env, jclass type, jint width, jint height)
    {
        LAppMinimumDelegate::GetInstance()->OnSurfaceChanged(width, height);
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnDrawFrame(JNIEnv *env, jclass type)
    {
        LAppMinimumDelegate::GetInstance()->Run();
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnTouchesBegan(JNIEnv *env, jclass type, jfloat pointX, jfloat pointY)
    {
        LAppMinimumDelegate::GetInstance()->OnTouchBegan(pointX, pointY);
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnTouchesEnded(JNIEnv *env, jclass type, jfloat pointX, jfloat pointY)
    {
        LAppMinimumDelegate::GetInstance()->OnTouchEnded(pointX, pointY);
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeOnTouchesMoved(JNIEnv *env, jclass type, jfloat pointX, jfloat pointY)
    {
        LAppMinimumDelegate::GetInstance()->OnTouchMoved(pointX, pointY);
    }

    // ---- 아바타 파라미터 제어 (입 벌림/표정/고개 등) ----
    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeSetParam(JNIEnv *env, jclass type, jstring id, jfloat value)
    {
        LAppMinimumLive2DManager* mgr = LAppMinimumLive2DManager::PeekInstance();
        if (!mgr || !mgr->GetModel()) return;
        const char* c = env->GetStringUTFChars(id, nullptr);
        mgr->GetModel()->SetOverride(c, value);
        env->ReleaseStringUTFChars(id, c);
    }

    // 한 프레임의 파라미터 전체를 한 번에 받는다(JNI 호출 1회, 문자열 변환은 이름 캐시로 최소화).
    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeSetParams(JNIEnv *env, jclass type, jobjectArray ids, jfloatArray vals, jint n)
    {
        LAppMinimumLive2DManager* mgr = LAppMinimumLive2DManager::PeekInstance();
        if (!mgr || !mgr->GetModel() || n <= 0) return;
        const int len = std::min<int>(n, env->GetArrayLength(ids));
        if (len <= 0) return;
        std::vector<std::string> keep(len);
        std::vector<const char*> names(len);
        for (int i = 0; i < len; i++)
        {
            jstring s = (jstring) env->GetObjectArrayElement(ids, i);
            const char* c = env->GetStringUTFChars(s, nullptr);
            keep[i] = c;
            env->ReleaseStringUTFChars(s, c);
            env->DeleteLocalRef(s);
            names[i] = keep[i].c_str();
        }
        jfloat* v = env->GetFloatArrayElements(vals, nullptr);
        mgr->GetModel()->SetOverrides(names.data(), v, len);
        env->ReleaseFloatArrayElements(vals, v, JNI_ABORT);
    }

    JNIEXPORT void JNICALL
    Java_com_live2d_demo_JniBridgeJava_nativeClearParam(JNIEnv *env, jclass type, jstring id)
    {
        LAppMinimumLive2DManager* mgr = LAppMinimumLive2DManager::PeekInstance();
        if (!mgr || !mgr->GetModel()) return;
        const char* c = env->GetStringUTFChars(id, nullptr);
        mgr->GetModel()->ClearOverride(c);
        env->ReleaseStringUTFChars(id, c);
    }
}

