#include <jni.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <android/native_window_jni.h>
#include "picoc/picoc.h"

static long g_native_ticks = 0;
static pthread_mutex_t g_picoc_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_win_mutex = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_native_window = NULL;

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetSurface(
    JNIEnv *env,
    jobject thiz,
    jobject surface
) {
    pthread_mutex_lock(&g_win_mutex);
    if (g_native_window != NULL) {
        ANativeWindow_release(g_native_window);
        g_native_window = NULL;
    }
    if (surface != NULL) {
        g_native_window = ANativeWindow_fromSurface(env, surface);
    }
    pthread_mutex_unlock(&g_win_mutex);
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeBlitClear(
    JNIEnv *env,
    jobject thiz,
    jint argb
) {
    pthread_mutex_lock(&g_win_mutex);
    if (g_native_window == NULL) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    ANativeWindow_setBuffersGeometry(g_native_window, 0, 0, WINDOW_FORMAT_RGBA_8888);
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(g_native_window, &buf, NULL) != 0) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    uint32_t color = (uint32_t)argb;
    uint32_t *pixels = (uint32_t *)buf.bits;
    for (int y = 0; y < buf.height; y++) {
        uint32_t *row = pixels + (y * buf.stride);
        for (int x = 0; x < buf.width; x++) {
            row[x] = color;
        }
    }
    ANativeWindow_unlockAndPost(g_native_window);
    pthread_mutex_unlock(&g_win_mutex);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeDrawBatch(
    JNIEnv *env,
    jobject thiz,
    jint clearArgb,
    jintArray jrects
) {
    pthread_mutex_lock(&g_win_mutex);
    if (g_native_window == NULL) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    ANativeWindow_setBuffersGeometry(g_native_window, 0, 0, WINDOW_FORMAT_RGBA_8888);
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(g_native_window, &buf, NULL) != 0) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }

    uint32_t *pixels = (uint32_t *)buf.bits;
    uint32_t bg = (uint32_t)clearArgb;
    for (int y = 0; y < buf.height; y++) {
        uint32_t *row = pixels + (y * buf.stride);
        for (int x = 0; x < buf.width; x++) {
            row[x] = bg;
        }
    }

    if (jrects != NULL) {
        jsize len = (*env)->GetArrayLength(env, jrects);
        if (len >= 5) {
            jint *data = (*env)->GetIntArrayElements(env, jrects, NULL);
            if (data != NULL) {
                for (jsize i = 0; i + 4 < len; i += 5) {
                    int rx = data[i];
                    int ry = data[i + 1];
                    int rw = data[i + 2];
                    int rh = data[i + 3];
                    uint32_t col = (uint32_t)data[i + 4];
                    int x0 = rx < 0 ? 0 : rx;
                    int y0 = ry < 0 ? 0 : ry;
                    int x1 = rx + rw;
                    int y1 = ry + rh;
                    if (x1 > buf.width) x1 = buf.width;
                    if (y1 > buf.height) y1 = buf.height;
                    for (int y = y0; y < y1; y++) {
                        uint32_t *row = pixels + (y * buf.stride);
                        for (int x = x0; x < x1; x++) {
                            row[x] = col;
                        }
                    }
                }
                (*env)->ReleaseIntArrayElements(env, jrects, data, JNI_ABORT);
            }
        }
    }

    ANativeWindow_unlockAndPost(g_native_window);
    pthread_mutex_unlock(&g_win_mutex);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_cancode_gameloader_MainActivity_nativeCall(
    JNIEnv *env,
    jobject thiz,
    jstring jpayload
) {
    const char *payload = (*env)->GetStringUTFChars(env, jpayload, 0);
    g_native_ticks++;

    char out[512];
    snprintf(
        out,
        sizeof(out),
        "{\"ok\":true,\"runtime\":\"c\",\"ticks\":%ld,\"echo\":\"%s\"}",
        g_native_ticks,
        payload ? payload : ""
    );

    if (payload) {
        (*env)->ReleaseStringUTFChars(env, jpayload, payload);
    }

    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeTriggerPython(
    JNIEnv *env,
    jobject thiz,
    jstring jpayload
) {
    jclass cls = (*env)->GetObjectClass(env, thiz);
    jmethodID mid = (*env)->GetMethodID(env, cls, "onNativeEvent", "(Ljava/lang/String;)V");
    if (mid != NULL) {
        (*env)->CallVoidMethod(env, thiz, mid, jpayload);
    }
}

JNIEXPORT jstring JNICALL
Java_com_cancode_gameloader_MainActivity_nativeRunC(
    JNIEnv *env,
    jobject thiz,
    jstring jcode
) {
    const char *code = (*env)->GetStringUTFChars(env, jcode, 0);
    if (!code) {
        return (*env)->NewStringUTF(env, "Error: null C source");
    }

    pthread_mutex_lock(&g_picoc_mutex);
    // Redirect stdout & stderr into a pipe so printf() / PicoC errors return to CONSOLE
    int pipefd[2];
    if (pipe(pipefd) != 0) {
        pthread_mutex_unlock(&g_picoc_mutex);
        (*env)->ReleaseStringUTFChars(env, jcode, code);
        return (*env)->NewStringUTF(env, "Error: failed to create output pipe");
    }

    fflush(stdout);
    fflush(stderr);
    int saved_out = dup(STDOUT_FILENO);
    int saved_err = dup(STDERR_FILENO);
    dup2(pipefd[1], STDOUT_FILENO);
    dup2(pipefd[1], STDERR_FILENO);
    close(pipefd[1]);

    // Initialize PicoC with 256 KB stack/heap (supports structs, pointers, recursion, stdlib)
    Picoc pc;
    PicocInitialise(&pc, 256 * 1024);
    PicocIncludeAllSystemHeaders(&pc);

    if (PicocPlatformSetExitPoint(&pc) == 0) {
        PicocParse(&pc, "script.c", code, (int)strlen(code), 1, 0, 1, 1);
    }
    PicocCleanup(&pc);

    fflush(stdout);
    fflush(stderr);
    dup2(saved_out, STDOUT_FILENO);
    dup2(saved_err, STDERR_FILENO);
    close(saved_out);
    close(saved_err);

    // Read captured output
    size_t cap = 4096, len = 0;
    char *buf = (char *)malloc(cap);
    if (buf) {
        ssize_t n;
        while ((n = read(pipefd[0], buf + len, cap - len - 1)) > 0) {
            len += (size_t)n;
            if (cap - len < 512) {
                cap *= 2;
                char *tmp = (char *)realloc(buf, cap);
                if (!tmp) break;
                buf = tmp;
            }
        }
        buf[len] = '\0';
    }
    close(pipefd[0]);
    pthread_mutex_unlock(&g_picoc_mutex);
    (*env)->ReleaseStringUTFChars(env, jcode, code);

    jstring res = (*env)->NewStringUTF(env, (buf && len > 0) ? buf : "(C exited with no output)");
    if (buf) free(buf);
    return res;
}
