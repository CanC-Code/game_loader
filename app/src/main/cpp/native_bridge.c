#include <jni.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <math.h>
#include <time.h>
#include "picoc/picoc.h"

static long g_native_ticks = 0;
static pthread_mutex_t g_picoc_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_win_mutex = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_native_window = NULL;

static volatile int g_gl_running = 0;

static inline uint32_t argb_to_rgba_le(uint32_t argb) {
    return (argb & 0xFF00FF00U)
         | ((argb & 0x00FF0000U) >> 16)
         | ((argb & 0x000000FFU) << 16);
}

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
    if (g_native_window == NULL || g_gl_running) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(g_native_window, &buf, NULL) != 0) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    if (buf.bits == NULL || buf.width <= 0 || buf.height <= 0 || buf.stride < buf.width) {
        ANativeWindow_unlockAndPost(g_native_window);
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    uint32_t color = argb_to_rgba_le((uint32_t)argb);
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
    if (g_native_window == NULL || g_gl_running) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(g_native_window, &buf, NULL) != 0) {
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }
    if (buf.bits == NULL || buf.width <= 0 || buf.height <= 0 || buf.stride < buf.width) {
        ANativeWindow_unlockAndPost(g_native_window);
        pthread_mutex_unlock(&g_win_mutex);
        return JNI_FALSE;
    }

    uint32_t *pixels = (uint32_t *)buf.bits;
    uint32_t bg = argb_to_rgba_le((uint32_t)clearArgb);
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
                    uint32_t col = argb_to_rgba_le((uint32_t)data[i + 4]);
                    if (rw <= 0 || rh <= 0) continue;
                    int x0 = rx < 0 ? 0 : rx;
                    int y0 = ry < 0 ? 0 : ry;
                    if (x0 >= buf.width || y0 >= buf.height) continue;
                    int x1 = rx + rw;
                    int y1 = ry + rh;
                    if (x1 <= x0 || y1 <= y0) continue;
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
Java_com_cancode_gameloader_MainActivity_nativeInspectGltf(
    JNIEnv *env,
    jobject thiz,
    jstring jpath
) {
    if (jpath == NULL) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"null path\"}");
    }
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    FILE *fp = fopen(path, "rb");
    if (fp == NULL) {
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"open failed\"}");
    }

    fseek(fp, 0, SEEK_END);
    long file_size = ftell(fp);
    fseek(fp, 0, SEEK_SET);

    char out[512];
    if (file_size >= 20) {
        uint32_t hdr[3] = {0, 0, 0};
        size_t n = fread(hdr, sizeof(uint32_t), 3, fp);
        if (n == 3 && hdr[0] == 0x46546C67U) { /* "glTF" little-endian */
            uint32_t chunk0_len = 0, chunk0_type = 0;
            uint32_t json_len = 0, bin_len = 0;
            long pos = 12;
            while (pos + 8 <= file_size) {
                fseek(fp, pos, SEEK_SET);
                if (fread(&chunk0_len, 4, 1, fp) != 1 || fread(&chunk0_type, 4, 1, fp) != 1) break;
                if (chunk0_type == 0x4E4F534AU) json_len = chunk0_len;      /* "JSON" */
                else if (chunk0_type == 0x004E4942U) bin_len = chunk0_len;  /* "BIN\0" */
                pos += 8 + (long)chunk0_len;
            }
            snprintf(out, sizeof(out),
                "{\"ok\":true,\"format\":\"glb\",\"version\":%u,\"length\":%u,\"file_size\":%ld,\"json_bytes\":%u,\"bin_bytes\":%u}",
                hdr[1], hdr[2], file_size, json_len, bin_len);
            fclose(fp);
            (*env)->ReleaseStringUTFChars(env, jpath, path);
            return (*env)->NewStringUTF(env, out);
        }
    }

    snprintf(out, sizeof(out),
        "{\"ok\":true,\"format\":\"gltf_or_other\",\"file_size\":%ld}",
        file_size);
    fclose(fp);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (*env)->NewStringUTF(env, out);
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
        char *pc_argv[] = { "script.c", NULL };
        PicocCallMain(&pc, 1, pc_argv);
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

static int g_gl_thread_active = 0;
static pthread_t g_gl_thread;

static void *gl_render_thread(void *arg) {
    (void)arg;
    pthread_mutex_lock(&g_win_mutex);
    if (g_native_window == NULL) {
        pthread_mutex_unlock(&g_win_mutex);
        g_gl_running = 0;
        return NULL;
    }
    ANativeWindow_acquire(g_native_window);
    ANativeWindow *win = g_native_window;
    pthread_mutex_unlock(&g_win_mutex);

    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || !eglInitialize(display, NULL, NULL)) {
        ANativeWindow_release(win);
        g_gl_running = 0;
        return NULL;
    }

    const EGLint config_attribs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 16,
        EGL_NONE
    };
    EGLConfig config;
    EGLint num_configs = 0;
    if (!eglChooseConfig(display, config_attribs, &config, 1, &num_configs) || num_configs < 1) {
        eglTerminate(display);
        ANativeWindow_release(win);
        g_gl_running = 0;
        return NULL;
    }

    EGLint format = 0;
    eglGetConfigAttrib(display, config, EGL_NATIVE_VISUAL_ID, &format);
    ANativeWindow_setBuffersGeometry(win, 0, 0, format);

    EGLSurface surface = eglCreateWindowSurface(display, config, win, NULL);
    const EGLint ctx_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, ctx_attribs);
    if (surface == EGL_NO_SURFACE || context == EGL_NO_CONTEXT ||
        !eglMakeCurrent(display, surface, surface, context)) {
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
        eglTerminate(display);
        ANativeWindow_release(win);
        g_gl_running = 0;
        return NULL;
    }

    float t = 0.0f;
    struct timespec ts = { 0, 16666667L }; /* ~60 Hz */
    while (g_gl_running) {
        EGLint w = 0, h = 0;
        eglQuerySurface(display, surface, EGL_WIDTH, &w);
        eglQuerySurface(display, surface, EGL_HEIGHT, &h);
        if (w > 0 && h > 0) glViewport(0, 0, w, h);

        float r = 0.04f + 0.06f * (0.5f + 0.5f * sinf(t));
        float g = 0.06f + 0.14f * (0.5f + 0.5f * sinf(t + 2.094f));
        float b = 0.10f + 0.20f * (0.5f + 0.5f * sinf(t + 4.188f));
        glClearColor(r, g, b, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        eglSwapBuffers(display, surface);

        t += 0.03f;
        nanosleep(&ts, NULL);
    }

    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    ANativeWindow_release(win);
    return NULL;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeStartGlLoop(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (g_gl_running) return JNI_TRUE;
    pthread_mutex_lock(&g_win_mutex);
    int has_win = (g_native_window != NULL);
    pthread_mutex_unlock(&g_win_mutex);
    if (!has_win) return JNI_FALSE;

    g_gl_running = 1;
    if (pthread_create(&g_gl_thread, NULL, gl_render_thread, NULL) == 0) {
        g_gl_thread_active = 1;
        return JNI_TRUE;
    }
    g_gl_running = 0;
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeStopGlLoop(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    if (!g_gl_running && !g_gl_thread_active) return;
    g_gl_running = 0;
    if (g_gl_thread_active) {
        pthread_join(g_gl_thread, NULL);
        g_gl_thread_active = 0;
    }
}

JNIEXPORT jstring JNICALL
Java_com_cancode_gameloader_MainActivity_nativeGetSurfaceSize(JNIEnv *env, jobject thiz) {
    (void)thiz;
    pthread_mutex_lock(&g_win_mutex);
    int w = g_native_window ? ANativeWindow_getWidth(g_native_window) : 0;
    int h = g_native_window ? ANativeWindow_getHeight(g_native_window) : 0;
    pthread_mutex_unlock(&g_win_mutex);
    char out[96];
    snprintf(out, sizeof(out), "{\"ok\":true,\"w\":%d,\"h\":%d}", w, h);
    return (*env)->NewStringUTF(env, out);
}
