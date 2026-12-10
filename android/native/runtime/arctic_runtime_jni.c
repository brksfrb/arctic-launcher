// JNI for com.arcticlauncher.android.GameBridge (the :game process).
#include "arctic_runtime.h"

#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <unistd.h>

#define FN(name) Java_com_arcticlauncher_android_GameBridge_##name

static int with_path(JNIEnv *env, jstring s, int (*f)(const char *)) {
    const char *p = (*env)->GetStringUTFChars(env, s, NULL);
    int rc = f(p);
    (*env)->ReleaseStringUTFChars(env, s, p);
    return rc;
}

JNIEXPORT jint JNICALL FN(nativePreload)(JNIEnv *env, jclass c, jstring path) { return with_path(env, path, arctic_runtime_preload); }
JNIEXPORT jint JNICALL FN(nativeLoadWindow)(JNIEnv *env, jclass c, jstring glfw, jstring launch) {
    const char *g = (*env)->GetStringUTFChars(env, glfw, NULL);
    const char *l = (*env)->GetStringUTFChars(env, launch, NULL);
    int rc = arctic_runtime_load_window(g, l);
    (*env)->ReleaseStringUTFChars(env, glfw, g);
    (*env)->ReleaseStringUTFChars(env, launch, l);
    return rc;
}

// The game ends the :game process when it's done, as the game's own exit would.
static void on_game_exit(int code) {
    __android_log_print(ANDROID_LOG_INFO, "ArcticRuntime", "game exited with %d", code);
    _exit(code);
}

JNIEXPORT jint JNICALL FN(nativeStart)(JNIEnv *env, jclass c, jstring launch, jstring log) {
    const char *l = (*env)->GetStringUTFChars(env, launch, NULL);
    const char *o = (*env)->GetStringUTFChars(env, log, NULL);
    int rc = arctic_runtime_start(l, o, on_game_exit, 0);
    (*env)->ReleaseStringUTFChars(env, launch, l);
    (*env)->ReleaseStringUTFChars(env, log, o);
    return rc;
}

JNIEXPORT void JNICALL FN(nativeSetSurface)(JNIEnv *env, jclass c, jobject surface, jint w, jint h) {
    ANativeWindow *win = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    arctic_runtime_set_surface(win, w, h);
    if (win) ANativeWindow_release(win);  // GLFW holds its own reference
}
JNIEXPORT void JNICALL FN(nativeSetScale)(JNIEnv *env, jclass c, jfloat s) { arctic_runtime_set_scale(s); }
JNIEXPORT void JNICALL FN(nativeKey)(JNIEnv *env, jclass c, jint k, jint sc, jint a, jint m) { arctic_runtime_key(k, sc, a, m); }
JNIEXPORT void JNICALL FN(nativeChar)(JNIEnv *env, jclass c, jint cp, jint m) { arctic_runtime_char((unsigned)cp, m); }
JNIEXPORT void JNICALL FN(nativeButton)(JNIEnv *env, jclass c, jint b, jint a, jint m) { arctic_runtime_button(b, a, m); }
JNIEXPORT void JNICALL FN(nativeCursor)(JNIEnv *env, jclass c, jdouble x, jdouble y) { arctic_runtime_cursor(x, y); }
JNIEXPORT void JNICALL FN(nativeCursorDelta)(JNIEnv *env, jclass c, jdouble x, jdouble y) { arctic_runtime_cursor_delta(x, y); }
JNIEXPORT void JNICALL FN(nativeScroll)(JNIEnv *env, jclass c, jdouble x, jdouble y) { arctic_runtime_scroll(x, y); }
JNIEXPORT void JNICALL FN(nativeFocus)(JNIEnv *env, jclass c, jboolean f) { arctic_runtime_focus(f); }
JNIEXPORT void JNICALL FN(nativeClose)(JNIEnv *env, jclass c) { arctic_runtime_close(); }
JNIEXPORT jint JNICALL FN(nativeCursorMode)(JNIEnv *env, jclass c) { return arctic_runtime_cursor_mode(); }
