#include <jni.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <math.h>
#include <time.h>
#include "picoc/picoc.h"


// ---- Rust kernels (staticlib linked by CMake when CI built it) ----
#ifdef GL_HAS_RUST
extern int gl_rust_version(void);
extern float gl_bomb_damage(float dist, float radius);
extern float gl_warp_fov(float speed);
extern float gl_ai_skill(float level, float perf);
extern float gl_charge_damage(float charge, float base);
extern float gl_separation(float dist, float min_dist);
extern float gl_landing_grade(float sink, float drift);
#endif

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeRustAvailable(
    JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
#ifdef GL_HAS_RUST
    return gl_rust_version() > 0 ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

// Returns NaN when Rust is not linked or fn is unknown, so callers can
// distinguish "no Rust" from a real 0.0 result and fall back honestly.
JNIEXPORT jfloat JNICALL
Java_com_cancode_gameloader_MainActivity_nativeRustCall(
    JNIEnv *env, jobject thiz, jstring jfn, jfloat a, jfloat b) {
    (void)thiz;
#ifdef GL_HAS_RUST
    if (jfn == NULL) return NAN;
    const char *fn = (*env)->GetStringUTFChars(env, jfn, NULL);
    if (fn == NULL) return NAN;
    float out = NAN;
    if (strcmp(fn, "bomb_damage") == 0) out = gl_bomb_damage(a, b);
    else if (strcmp(fn, "warp_fov") == 0) out = gl_warp_fov(a);
    else if (strcmp(fn, "ai_skill") == 0) out = gl_ai_skill(a, b);
    else if (strcmp(fn, "charge_damage") == 0) out = gl_charge_damage(a, b);
    else if (strcmp(fn, "separation") == 0) out = gl_separation(a, b);
    else if (strcmp(fn, "landing_grade") == 0) out = gl_landing_grade(a, b);
    else if (strcmp(fn, "version") == 0) out = (float)gl_rust_version();
    (*env)->ReleaseStringUTFChars(env, jfn, fn);
    return out;
#else
    (void)env; (void)jfn; (void)a; (void)b;
    return NAN;
#endif
}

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
    (void)thiz;
    const char *payload = jpayload ? (*env)->GetStringUTFChars(env, jpayload, 0) : NULL;
    const char *src = payload ? payload : "";

    static pthread_mutex_t ticks_mutex = PTHREAD_MUTEX_INITIALIZER;
    pthread_mutex_lock(&ticks_mutex);
    long ticks = ++g_native_ticks;
    pthread_mutex_unlock(&ticks_mutex);

    /* JSON-escape the echo so the reply is always parseable JSON. */
    size_t cap = strlen(src) * 6 + 128;
    char *out = (char *)malloc(cap);
    if (!out) {
        if (payload) (*env)->ReleaseStringUTFChars(env, jpayload, payload);
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"out of memory\"}");
    }
    int n = snprintf(out, cap, "{\"ok\":true,\"runtime\":\"c\",\"ticks\":%ld,\"echo\":\"", ticks);
    size_t pos = n > 0 ? (size_t)n : 0;
    for (const unsigned char *s = (const unsigned char *)src; *s; s++) {
        const char *esc = NULL;
        char ubuf[8];
        switch (*s) {
            case '"': esc = "\\\""; break;
            case '\\': esc = "\\\\"; break;
            case '\n': esc = "\\n"; break;
            case '\r': esc = "\\r"; break;
            case '\t': esc = "\\t"; break;
            case '\b': esc = "\\b"; break;
            case '\f': esc = "\\f"; break;
            default:
                if (*s < 0x20) {
                    snprintf(ubuf, sizeof(ubuf), "\\u%04x", *s);
                    esc = ubuf;
                }
                break;
        }
        if (esc) {
            size_t elen = strlen(esc);
            memcpy(out + pos, esc, elen);
            pos += elen;
        } else {
            out[pos++] = (char)*s;
        }
    }
    memcpy(out + pos, "\"}", 3); /* includes NUL */

    if (payload) (*env)->ReleaseStringUTFChars(env, jpayload, payload);
    jstring res = (*env)->NewStringUTF(env, out);
    free(out);
    return res;
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeTriggerPython(
    JNIEnv *env,
    jobject thiz,
    jstring jpayload
) {
    jclass cls = (*env)->GetObjectClass(env, thiz);
    if (cls != NULL) {
        jmethodID mid = (*env)->GetMethodID(env, cls, "onNativeEvent", "(Ljava/lang/String;)V");
        if (mid != NULL) {
            (*env)->CallVoidMethod(env, thiz, mid, jpayload);
        }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cls);
    }
}

static void sanitize_utf8(char *s, size_t len);

/* Drain thread for PicoC output: reading only after PicoC returns deadlocks
   once a script prints more than the pipe capacity (~64 KB). Engine 5.6:
   when an emitter is set, each pipe read is also forwarded to Kotlin as
   a streamed chunk (BridgeStreamEmitter.emit) as it lands. The drain
   thread attaches to the JVM itself; the inline fallback runs on the
   owner thread and reuses its JNIEnv without detaching it. */
typedef struct {
    int fd;
    char *buf;
    size_t len;
    size_t cap;
    int truncated;
    JavaVM *vm;
    jobject emitter;      /* global ref, or NULL when not streaming */
    jmethodID emit_mid;
    JNIEnv *owner_env;
    pthread_t owner;
} PipeDrain;

static void *pipe_drain_thread(void *arg) {
    PipeDrain *d = (PipeDrain *)arg;
    const size_t max_keep = 1024 * 1024;
    char chunk[4096];
    ssize_t n;
    JNIEnv *env = NULL;
    int attached = 0;
    if (d->emitter && d->vm) {
        if (pthread_equal(pthread_self(), d->owner)) {
            env = d->owner_env;
        } else if ((*d->vm)->AttachCurrentThread(d->vm, &env, NULL) == JNI_OK) {
            attached = 1;
        }
    }
    while ((n = read(d->fd, chunk, sizeof(chunk))) > 0) {
        if (env && d->emitter && d->emit_mid) {
            char *copy = (char *)malloc((size_t)n + 1);
            if (copy) {
                memcpy(copy, chunk, (size_t)n);
                copy[n] = '\0';
                sanitize_utf8(copy, (size_t)n);
                jstring js = (*env)->NewStringUTF(env, copy);
                free(copy);
                if (js) {
                    (*env)->CallVoidMethod(env, d->emitter, d->emit_mid, js);
                    if ((*env)->ExceptionCheck(env))
                        (*env)->ExceptionClear(env);
                    (*env)->DeleteLocalRef(env, js);
                }
            }
        }
        if (d->len >= max_keep) { d->truncated = 1; continue; }
        size_t want = (size_t)n;
        if (d->len + want > max_keep) { want = max_keep - d->len; d->truncated = 1; }
        if (d->len + want + 1 > d->cap) {
            size_t ncap = d->cap ? d->cap : 4096;
            while (d->len + want + 1 > ncap) ncap *= 2;
            char *tmp = (char *)realloc(d->buf, ncap);
            if (!tmp) { d->truncated = 1; continue; }
            d->buf = tmp;
            d->cap = ncap;
        }
        memcpy(d->buf + d->len, chunk, want);
        d->len += want;
    }
    if (attached) (*d->vm)->DetachCurrentThread(d->vm);
    return NULL;
}

/* Feeder thread for queued C stdin (engine 5.5): writing up to 64 KB
   inline could block on a full pipe before PicoC starts reading. */
typedef struct {
    int fd;
    const char *data;
    size_t len;
} PipeFeed;

static void *pipe_feed_thread(void *arg) {
    PipeFeed *f = (PipeFeed *)arg;
    size_t off = 0;
    while (off < f->len) {
        ssize_t n = write(f->fd, f->data + off, f->len - off);
        if (n <= 0) break; /* EPIPE: program exited without reading */
        off += (size_t)n;
    }
    close(f->fd);
    return NULL;
}

/* NewStringUTF requires valid modified UTF-8; replace invalid bytes. */
static void sanitize_utf8(char *s, size_t len) {
    size_t i = 0;
    while (i < len) {
        unsigned char c = (unsigned char)s[i];
        if (c == 0) { s[i] = '?'; i++; continue; }
        if (c < 0x80) { i++; continue; }
        int cont = (c >= 0xC2 && c <= 0xDF) ? 1
                 : (c >= 0xE0 && c <= 0xEF) ? 2
                 : (c >= 0xF0 && c <= 0xF4) ? 3 : -1;
        int ok = cont > 0 && i + (size_t)cont < len;
        if (ok) {
            for (int k = 1; k <= cont; k++) {
                unsigned char cc = (unsigned char)s[i + k];
                if (cc < 0x80 || cc > 0xBF) { ok = 0; break; }
            }
        }
        if (ok) { i += (size_t)cont + 1; }
        else { s[i] = '?'; i++; }
    }
}

JNIEXPORT jstring JNICALL
Java_com_cancode_gameloader_MainActivity_nativeRunC(
    JNIEnv *env,
    jobject thiz,
    jstring jcode,
    jstring jworkdir,
    jstring jstdin,
    jobject jemitter
) {
    (void)thiz;
    if (!jcode) {
        return (*env)->NewStringUTF(env, "Error: null C source");
    }
    const char *jni_code = (*env)->GetStringUTFChars(env, jcode, 0);
    if (!jni_code) {
        return (*env)->NewStringUTF(env, "Error: failed to read C source");
    }
    size_t code_len = strlen(jni_code);
    char *code = (char *)malloc(code_len + 1);
    if (!code) {
        (*env)->ReleaseStringUTFChars(env, jcode, jni_code);
        return (*env)->NewStringUTF(env, "Error: out of memory copying C source");
    }
    memcpy(code, jni_code, code_len + 1);
    (*env)->ReleaseStringUTFChars(env, jcode, jni_code);

    char *workdir = NULL;
    if (jworkdir) {
        const char *wd = (*env)->GetStringUTFChars(env, jworkdir, 0);
        if (wd) {
            workdir = strdup(wd);
            (*env)->ReleaseStringUTFChars(env, jworkdir, wd);
        }
    }

    char *stdin_text = NULL;
    size_t stdin_len = 0;
    if (jstdin) {
        const char *si = (*env)->GetStringUTFChars(env, jstdin, 0);
        if (si) {
            stdin_text = strdup(si);
            if (stdin_text) stdin_len = strlen(stdin_text);
            (*env)->ReleaseStringUTFChars(env, jstdin, si);
        }
    }

    pthread_mutex_lock(&g_picoc_mutex);
    /* Run with the cartridge/script directory as cwd so fopen("data.txt")
       and #include "helper.h" resolve next to the script, like Python. */
    char saved_cwd[4096];
    int have_cwd = getcwd(saved_cwd, sizeof(saved_cwd)) != NULL;
    if (workdir && workdir[0]) { if (chdir(workdir) != 0) { /* keep cwd */ } }

    int pipefd[2];
    if (pipe(pipefd) != 0) {
        if (have_cwd) { if (chdir(saved_cwd) != 0) { } }
        pthread_mutex_unlock(&g_picoc_mutex);
        free(code);
        free(workdir);
        free(stdin_text);
        return (*env)->NewStringUTF(env, "Error: failed to create output pipe");
    }

    /* Queued stdin on fd 0 (engine 5.5): always a pipe, so an empty
       queue is immediate EOF and fgets/scanf can never block on the
       app's real stdin. Unbuffered stdin prevents libc buffering
       unread queued bytes into the next run. */
    int inpipe[2] = { -1, -1 };
    PipeFeed feed = { -1, stdin_text, stdin_len };
    pthread_t feed_thread;
    int feed_started = 0;
    int saved_in = -1;
    if (pipe(inpipe) == 0) {
        signal(SIGPIPE, SIG_IGN); /* writer EPIPEs if C never reads */
        saved_in = dup(STDIN_FILENO);
        if (saved_in >= 0) dup2(inpipe[0], STDIN_FILENO);
        close(inpipe[0]);
        feed.fd = inpipe[1];
        setvbuf(stdin, NULL, _IONBF, 0);
        clearerr(stdin);
        feed_started = pthread_create(&feed_thread, NULL,
                                      pipe_feed_thread, &feed) == 0;
        if (!feed_started) close(inpipe[1]); /* EOF; queued input lost */
    }

    PipeDrain drain = { pipefd[0], NULL, 0, 0, 0,
                        NULL, NULL, NULL, env, pthread_self() };
    if (jemitter) { /* streamed C output (engine 5.6) */
        if ((*env)->GetJavaVM(env, &drain.vm) == JNI_OK) {
            drain.emitter = (*env)->NewGlobalRef(env, jemitter);
            jclass ecls = (*env)->GetObjectClass(env, jemitter);
            if (ecls) {
                drain.emit_mid = (*env)->GetMethodID(
                    env, ecls, "emit", "(Ljava/lang/String;)V");
                (*env)->DeleteLocalRef(env, ecls);
            }
            if (!drain.emitter || !drain.emit_mid) {
                if (drain.emitter)
                    (*env)->DeleteGlobalRef(env, drain.emitter);
                drain.emitter = NULL;
                drain.emit_mid = NULL;
            }
        }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    pthread_t drain_thread;
    int drain_started = pthread_create(&drain_thread, NULL, pipe_drain_thread, &drain) == 0;

    fflush(stdout);
    fflush(stderr);
    /* Line-buffer stdout so printf lines reach the drain thread (and
       the streamed emitter) as printed, not only at exit. */
    setvbuf(stdout, NULL, _IOLBF, 0);
    int saved_out = dup(STDOUT_FILENO);
    int saved_err = dup(STDERR_FILENO);
    if (saved_out >= 0) dup2(pipefd[1], STDOUT_FILENO);
    if (saved_err >= 0) dup2(pipefd[1], STDERR_FILENO);
    close(pipefd[1]);

    /* Initialize PicoC with 256 KB stack/heap */
    Picoc pc;
    PicocInitialise(&pc, 256 * 1024);
    PicocIncludeAllSystemHeaders(&pc);

    if (PicocPlatformSetExitPoint(&pc) == 0) {
        /* CleanupSource=0: WE own `code` and free it below. With 1, PicoC
           frees it in PicocCleanup and our free() is a double-free abort
           that kills the whole app on any C run (incl. cartridge
           preflight). EnableDebugger=0: no interactive debugger on device. */
        PicocParse(&pc, "script.c", code, (int)code_len, 1, 0, 0, 0);
        char *pc_argv[] = { "script.c", NULL };
        PicocCallMain(&pc, 1, pc_argv);
    }
    PicocCleanup(&pc);

    fflush(stdout);
    fflush(stderr);
    if (saved_out >= 0) { dup2(saved_out, STDOUT_FILENO); close(saved_out); }
    if (saved_err >= 0) { dup2(saved_err, STDERR_FILENO); close(saved_err); }
    if (saved_in >= 0) { dup2(saved_in, STDIN_FILENO); close(saved_in); }
    clearerr(stdin); /* drop queued-run EOF before the next reader */
    if (feed_started) pthread_join(feed_thread, NULL);

    if (drain_started) {
        pthread_join(drain_thread, NULL);
    } else {
        /* Fallback (thread creation failed): output is already in the pipe. */
        pipe_drain_thread(&drain);
    }
    close(pipefd[0]);
    if (drain.emitter) (*env)->DeleteGlobalRef(env, drain.emitter);
    if (have_cwd) { if (chdir(saved_cwd) != 0) { } }
    pthread_mutex_unlock(&g_picoc_mutex);
    free(code);
    free(workdir);
    free(stdin_text);

    const char *note = drain.truncated ? "\n[output truncated at 1 MB]" : "";
    size_t out_len = drain.len + strlen(note);
    char *out = (char *)malloc(out_len + 1);
    jstring res;
    if (out) {
        if (drain.len) memcpy(out, drain.buf, drain.len);
        memcpy(out + drain.len, note, strlen(note) + 1);
        sanitize_utf8(out, out_len);
        res = (*env)->NewStringUTF(env, out_len ? out : "(C exited with no output)");
        free(out);
    } else {
        res = (*env)->NewStringUTF(env, "(C exited; output lost: out of memory)");
    }
    free(drain.buf);
    return res;
}

static int g_gl_thread_active = 0;
static pthread_t g_gl_thread;
/* Serializes GL start/stop so concurrent callers (UI thread surface
   callbacks vs scheduler-thread gl_loop) can't double-join or race. */
static pthread_mutex_t g_gl_lifecycle_mutex = PTHREAD_MUTEX_INITIALIZER;

static pthread_mutex_t g_gl_state_mutex = PTHREAD_MUTEX_INITIALIZER;
static float g_gl_cam[3] = { 0.0f, 0.0f, 4.0f };
static float g_gl_fov = 62.0f; /* degrees, gl_state fov (speed widen) */
static float g_gl_rot[3] = { 0.4f, 0.0f, 0.0f };
static float g_gl_scale = 1.0f;
static float g_gl_look[3] = { 0.0f, -0.4f, -6.0f };
#define GL_MAX_SLOTS 16 /* 5.30 primitive slots 10-14 */
static float *g_slot_verts[GL_MAX_SLOTS] = {0};
static size_t g_slot_vcount[GL_MAX_SLOTS] = {0};
static uint16_t *g_slot_idx[GL_MAX_SLOTS] = {0};
static size_t g_slot_icount[GL_MAX_SLOTS] = {0};
static volatile int g_slot_dirty[GL_MAX_SLOTS] = {0};
static int g_gl_pending_slot = 0;
static float g_gl_atmo[3] = { 0.05f, 0.10f, 0.18f };
static float g_gl_ground[3] = { 0.30f, 0.48f, 0.34f };
static float g_gl_fog = 0.016f; /* gl_atmo fog density (weather) */
static float g_gl_water = 0.0f; /* gl_atmo water level 0..1 (biome) */
static float g_gl_gravity = 1.0f; /* gl_atmo gravity (planet); 1 = neutral */
static float g_gl_aurora = 0.0f; /* gl_atmo aurora front strength 0..1 */
static float g_gl_depth = 0.0f; /* 5.30 atmosphere depth 0 vacuum..1 surface */
static float g_gl_horizon = 0.52f; /* 5.30 horizon screen Y from pitch */
/* Terrain texture (gl_texture): RGBA bytes queued from Kotlin, uploaded
   on the GL thread; sampled by terrain kind in the default shader. */
static unsigned char *g_gl_tex_pending = NULL;
static int g_gl_tex_w = 0, g_gl_tex_h = 0;
static volatile int g_gl_tex_dirty = 0;
static int g_gl_auto_spin = 1;
static char *g_gl_vert_src = NULL;
static char *g_gl_frag_src = NULL;
static volatile int g_gl_shader_dirty = 0;

/* Dynamic GLB mesh upload state (mutex-guarded by g_gl_state_mutex) */
/* Vertex stride 19 (5.31 skeletal): pos(3) + norm(3) + uv(2) +
   material baseColor(3) + joints(4) + weights(4).
   uv.x=-1 / col.r=-1 sentinels = absent (cube, sky, terrain colour). */
#define GL_VERT_STRIDE 19
#define GL_MAX_BONES 32
#define GL_MAX_CLIPS 8
#define GL_MAX_CHANNELS 64
#define GL_MAX_NODES 128
typedef struct { int node; int path; int count; int comp; float *times; float *vals; } GlAnimChannel;
typedef struct { float duration; int nchan; GlAnimChannel chans[GL_MAX_CHANNELS]; } GlAnimClip;
typedef struct {
    int has; int bones; int joints[GL_MAX_BONES]; float ibm[GL_MAX_BONES][16];
    int nodes; int parent[GL_MAX_NODES];
    float bt[GL_MAX_NODES][3]; float br[GL_MAX_NODES][4]; float bs[GL_MAX_NODES][3];
    int clips; GlAnimClip clip[GL_MAX_CLIPS];
    float center[3]; float nsc;
    int anim_clip; float anim_time; float anim_speed;
} GlSkin;
static GlSkin g_skin[GL_MAX_SLOTS];
static void gl_skin_free(GlSkin *sk) {
    for (int c = 0; c < GL_MAX_CLIPS; c++)
        for (int h = 0; h < GL_MAX_CHANNELS; h++) {
            free(sk->clip[c].chans[h].times); free(sk->clip[c].chans[h].vals);
        }
    memset(sk, 0, sizeof(*sk)); sk->anim_speed = 1.0f; sk->nsc = 1.0f;
}
static float *g_gl_mesh_verts = NULL;
static size_t g_gl_mesh_vert_count = 0;
static uint16_t *g_gl_mesh_idx = NULL;
static size_t g_gl_mesh_idx_count = 0;
static volatile int g_gl_mesh_dirty = 0;

/* Impact shockwave uniforms & lightweight debris instance table (mutex-guarded) */
static float g_gl_impact_pos[3] = { 0.0f, 0.0f, 0.0f };
static float g_gl_impact_age = 999.0f;
/* Dynamic instance array (no fixed cap; grown with realloc under g_gl_state_mutex) */
static float *g_gl_instances = NULL; /* x,y,z,scale,tint,yaw,pitch,slot (yaw>900 = auto-spin) */
static int g_gl_instance_count = 0;
static int g_gl_instance_cap = 0;
static volatile int g_gl_target_fps = 60;

/* Dynamic multi-mesh slot table (slot 0 = primary/terrain, 1+ = ship/planets/bosses) */
typedef struct {
    GLuint vao;
    GLuint vbo;
    GLuint ibo;
    GLsizei active_idx_count;
    float *verts;
    size_t vert_count;
    uint16_t *idx;
    size_t idx_count;
    int dirty;
} GlMeshSlot;

static GlMeshSlot *g_gl_slots = NULL;
static int g_gl_slot_count = 0;

/* GLB_PARSE_BEGIN (extracted verbatim by the v84 fuzz harness) */
/* Minimal JSON integer lookup: finds "key": <int> inside a slice.
   Values are clamped: a hostile count must not overflow int via strtol. */
static int glb_find_int(const char *start, const char *end, const char *key, int *out) {
    const char *p = start;
    size_t klen = strlen(key);
    if (!start || !end || end <= start) return 0;
    while (p + klen + 2 < end) {
        if (*p == '"' && strncmp(p + 1, key, klen) == 0 && p[klen + 1] == '"') {
            p += klen + 2;
            while (p < end && (*p == ' ' || *p == '\t' || *p == ':' )) p++;
            if (p < end && ((*p >= '0' && *p <= '9') || *p == '-')) {
                long v = strtol(p, NULL, 10);
                if (v > 2147483647L) v = 2147483647L;
                if (v < -2147483647L - 1L) v = -2147483647L - 1L;
                *out = (int)v;
                return 1;
            }
        }
        p++;
    }
    return 0;
}

/* Locate the Nth {...} object inside a named JSON array within a slice
   (e.g. "accessors":[...]). Requires an array OF OBJECTS: "nodes" also
   appears as scenes:[{"nodes":[0,1]}], which previously matched first and
   made every GLB load fail -> fallback cube. Brace matching is string
   aware so a node named "a{b}c" cannot desync the scan (v84). */
static int glb_slice_array_obj(const char *start, const char *end,
                               const char *arr_name, int idx,
                               const char **o_start, const char **o_end) {
    if (!start || !end || idx < 0) return 0;
    char pat[64];
    const char *p = NULL;
    for (int variant = 0; variant < 2 && !p; variant++) {
        snprintf(pat, sizeof(pat), variant ? "\"%s\": [{" : "\"%s\":[{", arr_name);
        size_t plen = strlen(pat);
        for (const char *q = start; q + plen <= end; q++)
            if (strncmp(q, pat, plen) == 0) { p = q; break; }
    }
    if (!p) return 0;
    p = strchr(p, '[');
    if (!p || p >= end) return 0;
    p++;
    int cur = 0;
    while (p < end) {
        if (*p == ']') return 0;
        if (*p == '{') {
            const char *s = p;
            int depth = 1, in_str = 0, esc = 0;
            p++;
            while (p < end && depth > 0) {
                char c = *p;
                if (in_str) {
                    if (esc) esc = 0;
                    else if (c == '\\') esc = 1;
                    else if (c == '"') in_str = 0;
                } else if (c == '"') in_str = 1;
                else if (c == '{') depth++;
                else if (c == '}') depth--;
                p++;
            }
            if (depth != 0) return 0;
            if (cur == idx) { *o_start = s; *o_end = p; return 1; }
            cur++;
            continue;
        }
        p++;
    }
    return 0;
}
static int glb_array_obj(const char *json, const char *arr_name, int idx,
                         const char **o_start, const char **o_end) {
    if (!json) return 0;
    return glb_slice_array_obj(json, json + strlen(json), arr_name, idx, o_start, o_end);
}

static float glb_finite_or(float v, float fallback) {
    return (v == v && v <= 3.402823466e38f && v >= -3.402823466e38f) ? v : fallback;
}
/* Parse up to count floats from the first [...] inside a slice, bounded
   by the slice end; stops cleanly on malformed numbers. */
static int glb_parse_floats(const char *s, const char *e, const char *key,
                            float *out, int count) {
    const char *p = s;
    size_t klen = strlen(key);
    while (p + klen + 2 < e) {
        if (*p == '"' && strncmp(p + 1, key, klen) == 0 && p[klen + 1] == '"') {
            p = strchr(p + klen + 2, '[');
            if (!p || p >= e) return 0;
            int got = 0;
            while (got < count && p < e) {
                char *e2 = NULL;
                float v = strtof(p + 1, &e2);
                if (!e2 || e2 == p + 1) break;
                out[got++] = v;
                p = e2;
                while (p < e && (*p == ',' || *p == ' ' || *p == '\t')) p++;
                p--; /* loop re-advances past the separator position */
            }
            return got;
        }
        p++;
    }
    return 0;
}
/* Byte range of cnt strided elements must lie fully inside the BIN chunk.
   All arithmetic is 64-bit after sign checks, so hostile offsets/counts
   cannot wrap into range. */
static int glb_range_ok(int off, int cnt, int stride, int elem, uint32_t bin_len) {
    if (off < 0 || cnt <= 0 || stride < elem || stride > 4096) return 0;
    uint64_t need = (uint64_t)off + (uint64_t)(cnt - 1) * (uint64_t)stride + (uint64_t)elem;
    return need <= (uint64_t)bin_len;
}
static int glb_accessor(const char *json, int acc_i, int *bv, int *cnt,
                        int *off, int *comp) {
    const char *as = NULL, *ae = NULL;
    *bv = -1; *cnt = 0; *off = 0; *comp = -1;
    if (!glb_array_obj(json, "accessors", acc_i, &as, &ae)) return 0;
    glb_find_int(as, ae, "bufferView", bv);
    glb_find_int(as, ae, "count", cnt);
    glb_find_int(as, ae, "byteOffset", off);
    glb_find_int(as, ae, "componentType", comp);
    return *bv >= 0;
}
static int glb_buffer_view(const char *json, int bv_i, int *off, int *stride) {
    const char *s = NULL, *e = NULL;
    *off = 0; *stride = 0;
    if (!glb_array_obj(json, "bufferViews", bv_i, &s, &e)) return 0;
    glb_find_int(s, e, "byteOffset", off);
    glb_find_int(s, e, "byteStride", stride);
    return 1;
}


/* 5.31 skeletal helpers */
static int glb_find_str(const char *s, const char *e, const char *key, char *out, int cap) {
    size_t klen = strlen(key);
    for (const char *p = s; p + klen + 2 < e; p++) {
        if (*p == '"' && strncmp(p + 1, key, klen) == 0 && p[klen + 1] == '"') {
            p += klen + 2;
            while (p < e && (*p == ' ' || *p == '\t' || *p == ':')) p++;
            if (p >= e || *p != '"') return 0;
            p++; int n = 0;
            while (p < e && *p != '"' && n < cap - 1) out[n++] = *p++;
            out[n] = 0; return 1;
        }
    }
    return 0;
}
static float *glb_read_floats(const char *json, const uint8_t *bin, uint32_t bin_len,
                              int acc_i, int comp_want, int *out_cnt) {
    *out_cnt = 0;
    int bv, cnt, aoff, comp;
    if (!glb_accessor(json, acc_i, &bv, &cnt, &aoff, &comp)) return NULL;
    if (comp != 5126 || cnt <= 0 || cnt > 100000) return NULL;
    int bvoff, stride;
    if (!glb_buffer_view(json, bv, &bvoff, &stride)) return NULL;
    int elem = comp_want * 4;
    if (!stride) stride = elem;
    if (bvoff < 0 || aoff < 0) return NULL;
    int off = bvoff + aoff;
    if (off < 0 || !glb_range_ok(off, cnt, stride, elem, bin_len)) return NULL;
    float *out = (float *)malloc((size_t)cnt * comp_want * sizeof(float));
    if (!out) return NULL;
    for (int i = 0; i < cnt; i++)
        for (int k = 0; k < comp_want; k++) {
            float v; memcpy(&v, bin + off + (size_t)i * stride + k * 4, 4);
            out[i * comp_want + k] = glb_finite_or(v, 0.0f);
        }
    *out_cnt = cnt; return out;
}
/* Parse nodes TRS/hierarchy, first skin (joints+IBM), animation clips
   (TRS channels). Any failure leaves has=0: mesh renders static. */
static void glb_parse_skin(const char *json, const uint8_t *bin, uint32_t bin_len, GlSkin *sk) {
    memset(sk, 0, sizeof(*sk)); sk->anim_speed = 1.0f; sk->nsc = 1.0f;
    for (int i = 0; i < GL_MAX_NODES; i++) {
        sk->parent[i] = -1; sk->br[i][3] = 1.0f;
        sk->bs[i][0] = sk->bs[i][1] = sk->bs[i][2] = 1.0f;
    }
    int nn = 0;
    for (int i = 0; i < GL_MAX_NODES; i++) {
        const char *ns, *ne;
        if (!glb_array_obj(json, "nodes", i, &ns, &ne)) break;
        nn = i + 1;
        glb_parse_floats(ns, ne, "translation", sk->bt[i], 3);
        glb_parse_floats(ns, ne, "rotation", sk->br[i], 4);
        glb_parse_floats(ns, ne, "scale", sk->bs[i], 3);
        float ch[GL_MAX_NODES];
        int got = glb_parse_floats(ns, ne, "children", ch, GL_MAX_NODES);
        for (int k = 0; k < got; k++) {
            int c = (int)ch[k];
            if (c >= 0 && c < GL_MAX_NODES && c != i) sk->parent[c] = i;
        }
    }
    sk->nodes = nn;
    const char *ss, *se;
    if (!glb_array_obj(json, "skins", 0, &ss, &se)) return;
    float jf[GL_MAX_BONES * 2];
    int got = glb_parse_floats(ss, se, "joints", jf, GL_MAX_BONES * 2);
    if (got <= 0) return;
    sk->bones = got > GL_MAX_BONES ? GL_MAX_BONES : got;
    for (int i = 0; i < sk->bones; i++) {
        int j = (int)jf[i];
        sk->joints[i] = (j >= 0 && j < GL_MAX_NODES) ? j : 0;
        for (int k = 0; k < 16; k++) sk->ibm[i][k] = (k % 5 == 0) ? 1.0f : 0.0f;
    }
    int ibm_acc = -1;
    if (glb_find_int(ss, se, "inverseBindMatrices", &ibm_acc) && ibm_acc >= 0) {
        int cnt = 0;
        float *m = glb_read_floats(json, bin, bin_len, ibm_acc, 16, &cnt);
        if (m) {
            int n = cnt < sk->bones ? cnt : sk->bones;
            for (int i = 0; i < n; i++) memcpy(sk->ibm[i], m + i * 16, 64);
            free(m);
        }
    }
    sk->has = 1;
    for (int ci = 0; ci < GL_MAX_CLIPS; ci++) {
        const char *as, *ae;
        if (!glb_array_obj(json, "animations", ci, &as, &ae)) break;
        GlAnimClip *clip = &sk->clip[ci];
        /* samplers first (input/output accessor pairs) */
        int samp_in[GL_MAX_CHANNELS], samp_out[GL_MAX_CHANNELS], nsamp = 0;
        for (int si = 0; si < GL_MAX_CHANNELS; si++) {
            const char *ps, *pe;
            if (!glb_slice_array_obj(as, ae, "samplers", si, &ps, &pe)) break;
            samp_in[si] = samp_out[si] = -1;
            glb_find_int(ps, pe, "input", &samp_in[si]);
            glb_find_int(ps, pe, "output", &samp_out[si]);
            nsamp = si + 1;
        }
        for (int hi = 0; hi < GL_MAX_CHANNELS; hi++) {
            const char *cs, *ce;
            if (!glb_slice_array_obj(as, ae, "channels", hi, &cs, &ce)) break;
            int samp = -1;
            if (!glb_find_int(cs, ce, "sampler", &samp) || samp < 0 || samp >= nsamp) continue;
            const char *ts, *te;
            if (!glb_slice_array_obj(cs, ce, "target", 0, &ts, &te)) {
                /* target is an object, not array: search raw */
                ts = cs; te = ce;
            }
            int node = -1; char path[16] = {0};
            /* node/path live inside "target":{...} within channel slice */
            const char *tp = strstr(cs, "\"target\"");
            if (tp && tp < ce) { ts = tp; te = ce; }
            glb_find_int(ts, te, "node", &node);
            glb_find_str(ts, te, "path", path, sizeof(path));
            int pth = !strcmp(path, "translation") ? 0 : !strcmp(path, "rotation") ? 1 :
                      !strcmp(path, "scale") ? 2 : -1;
            if (node < 0 || node >= GL_MAX_NODES || pth < 0) continue;
            if (samp_in[samp] < 0 || samp_out[samp] < 0) continue;
            int tcnt = 0, vcnt = 0, comp = pth == 1 ? 4 : 3;
            float *times = glb_read_floats(json, bin, bin_len, samp_in[samp], 1, &tcnt);
            float *vals = glb_read_floats(json, bin, bin_len, samp_out[samp], comp, &vcnt);
            if (!times || !vals || tcnt <= 0 || vcnt < tcnt) { free(times); free(vals); continue; }
            if (clip->nchan >= GL_MAX_CHANNELS) { free(times); free(vals); break; }
            GlAnimChannel *ch = &clip->chans[clip->nchan++];
            ch->node = node; ch->path = pth; ch->count = tcnt; ch->comp = comp;
            ch->times = times; ch->vals = vals;
            if (times[tcnt - 1] > clip->duration) clip->duration = times[tcnt - 1];
        }
        if (clip->nchan > 0) sk->clips = ci + 1;
    }
    __android_log_print(ANDROID_LOG_INFO, "GameLoaderGL",
        "skin parsed: bones=%d clips=%d nodes=%d", sk->bones, sk->clips, sk->nodes);
}

/* Parse a GLB JSON+BIN pair into merged stride-19 vertices + uint16
   indices. v84 hardening/expansion over the original loader:
   - EVERY primitive of every mesh (was: first primitive only, so a
     multi-material editor export silently lost geometry)
   - byteStride (interleaved attributes) honored for POSITION/TEXCOORD_0
   - componentType validated (float pos/uv; ubyte/ushort/uint indices)
   - index values range-checked per triangle (was: base+ix truncated to
     uint16, wrapping corrupt indices onto wrong vertices)
   - total vertices capped at the uint16 index space (extra primitives
     skipped, never wrapped)
   - NaN/Inf positions, matrix and material values sanitized (one NaN
     vertex previously poisoned the bounds and made the mesh vanish)
   - unaligned-safe memcpy reads (accessor offsets need not align)
   - realloc failure preserves the old buffer; counts capped.
   A bad primitive is skipped; the mesh fails only if nothing parses. */
static int glb_parse_mesh(const char *json, const uint8_t *bin, uint32_t bin_len,
                          float **out_verts, size_t *out_vcount,
                          uint16_t **out_idx, size_t *out_icount, GlSkin *out_skin) {
    if (out_skin) glb_parse_skin(json, bin, bin_len, out_skin);
    *out_verts = NULL; *out_vcount = 0; *out_idx = NULL; *out_icount = 0;
    if (!json || !bin || bin_len == 0) return 0;
    float *verts = NULL; uint16_t *indices = NULL;
    size_t vcap = 0, vcount = 0, icap = 0, icount = 0;
    for (int node_i = 0; node_i < 512; node_i++) {
        const char *ns = NULL, *ne = NULL;
        if (!glb_array_obj(json, "nodes", node_i, &ns, &ne)) break;
        int mesh_i = -1;
        if (!glb_find_int(ns, ne, "mesh", &mesh_i)) continue;
        int node_skin = -1; glb_find_int(ns, ne, "skin", &node_skin);
        int skinned = out_skin && out_skin->has && node_skin >= 0;
        float m[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        float raw_m[16];
        if (glb_parse_floats(ns, ne, "matrix", raw_m, 16) == 16)
            for (int k = 0; k < 16; k++)
                m[k] = glb_finite_or(raw_m[k], (k % 5 == 0) ? 1.0f : 0.0f);
        const char *ms = NULL, *me = NULL;
        if (!glb_array_obj(json, "meshes", mesh_i, &ms, &me)) continue;
        for (int prim_i = 0; prim_i < 64; prim_i++) {
            const char *ps = NULL, *pe = NULL;
            if (!glb_slice_array_obj(ms, me, "primitives", prim_i, &ps, &pe)) {
                if (prim_i == 0) { ps = ms; pe = me; } /* legacy flat mesh */
                else break;
            }
            int pos_acc = -1, idx_acc = -1, uv_acc = -1, mat_i = -1;
            int jnt_acc = -1, wgt_acc = -1;
            if (!glb_find_int(ps, pe, "POSITION", &pos_acc)) continue;
            if (!glb_find_int(ps, pe, "indices", &idx_acc)) continue;
            glb_find_int(ps, pe, "TEXCOORD_0", &uv_acc);
            glb_find_int(ps, pe, "JOINTS_0", &jnt_acc);
            glb_find_int(ps, pe, "WEIGHTS_0", &wgt_acc);
            glb_find_int(ps, pe, "material", &mat_i);
            float mat_col[3] = {-1.0f, -1.0f, -1.0f};
            if (mat_i >= 0) {
                const char *mts = NULL, *mte = NULL;
                if (glb_array_obj(json, "materials", mat_i, &mts, &mte)) {
                    float bc[3];
                    if (glb_parse_floats(mts, mte, "baseColorFactor", bc, 3) == 3)
                        for (int k = 0; k < 3; k++) {
                            float c = glb_finite_or(bc[k], -1.0f);
                            mat_col[k] = c < 0 ? -1.0f : (c > 1 ? 1.0f : c);
                        }
                }
            }
            int pos_bv, pos_cnt, pos_aoff, pos_comp, idx_bv, idx_cnt, idx_aoff, idx_comp;
            if (!glb_accessor(json, pos_acc, &pos_bv, &pos_cnt, &pos_aoff, &pos_comp)) continue;
            if (!glb_accessor(json, idx_acc, &idx_bv, &idx_cnt, &idx_aoff, &idx_comp)) continue;
            if (pos_comp != 5126) continue; /* POSITION must be float vec3 */
            int isz = idx_comp == 5125 ? 4 : idx_comp == 5123 ? 2 : idx_comp == 5121 ? 1 : 0;
            if (!isz) continue;
            if (pos_cnt <= 0 || pos_cnt > 200000) continue;
            if (idx_cnt <= 0 || idx_cnt > 600000) continue;
            if (vcount + (size_t)pos_cnt > 65536) continue; /* uint16 space */
            if (icount + (size_t)idx_cnt > 4000000) continue;
            int pos_bvoff, pos_stride, idx_bvoff, idx_stride;
            if (!glb_buffer_view(json, pos_bv, &pos_bvoff, &pos_stride)) continue;
            if (!glb_buffer_view(json, idx_bv, &idx_bvoff, &idx_stride)) continue;
            if (pos_stride == 0) pos_stride = 12;
            if (idx_stride == 0) idx_stride = isz;
            if (pos_bvoff < 0 || pos_aoff < 0 || idx_bvoff < 0 || idx_aoff < 0) continue;
            int pos_off = pos_bvoff + pos_aoff, idx_off = idx_bvoff + idx_aoff;
            if (pos_off < 0 || idx_off < 0) continue; /* int overflow guard */
            if (!glb_range_ok(pos_off, pos_cnt, pos_stride, 12, bin_len)) continue;
            if (!glb_range_ok(idx_off, idx_cnt, idx_stride, isz, bin_len)) continue;
            int uv_off = -1, uv_cnt = 0, uv_stride = 8;
            if (uv_acc >= 0) {
                int uv_bv, uv_aoff, uv_comp, uv_bvoff, uv_bvstride;
                if (glb_accessor(json, uv_acc, &uv_bv, &uv_cnt, &uv_aoff, &uv_comp) &&
                    uv_comp == 5126 && uv_cnt > 0 && uv_cnt <= 200000 &&
                    glb_buffer_view(json, uv_bv, &uv_bvoff, &uv_bvstride) &&
                    uv_bvoff >= 0 && uv_aoff >= 0) {
                    if (uv_bvstride) uv_stride = uv_bvstride;
                    int cand = uv_bvoff + uv_aoff;
                    if (cand >= 0 && glb_range_ok(cand, uv_cnt, uv_stride, 8, bin_len))
                        uv_off = cand;
                }
                if (uv_off < 0) uv_cnt = 0;
            }
            int jnt_off = -1, jnt_stride = 4, jnt_comp = 0, wgt_off = -1, wgt_stride = 16, wgt_comp = 0;
            if (skinned && jnt_acc >= 0 && wgt_acc >= 0) {
                int bv, cnt, aoff, bvoff, bvstride;
                if (glb_accessor(json, jnt_acc, &bv, &cnt, &aoff, &jnt_comp) &&
                    (jnt_comp == 5121 || jnt_comp == 5123) && cnt > 0 &&
                    glb_buffer_view(json, bv, &bvoff, &bvstride) && bvoff >= 0 && aoff >= 0) {
                    int elem = jnt_comp == 5121 ? 4 : 8;
                    if (bvstride) jnt_stride = bvstride; else jnt_stride = elem;
                    int cand = bvoff + aoff;
                    if (cand >= 0 && glb_range_ok(cand, cnt < pos_cnt ? cnt : pos_cnt, jnt_stride, elem, bin_len))
                        jnt_off = cand;
                }
                if (glb_accessor(json, wgt_acc, &bv, &cnt, &aoff, &wgt_comp) &&
                    (wgt_comp == 5126 || wgt_comp == 5121 || wgt_comp == 5123) && cnt > 0 &&
                    glb_buffer_view(json, bv, &bvoff, &bvstride) && bvoff >= 0 && aoff >= 0) {
                    int elem = wgt_comp == 5126 ? 16 : wgt_comp == 5121 ? 4 : 8;
                    if (bvstride) wgt_stride = bvstride; else wgt_stride = elem;
                    int cand = bvoff + aoff;
                    if (cand >= 0 && glb_range_ok(cand, cnt < pos_cnt ? cnt : pos_cnt, wgt_stride, elem, bin_len))
                        wgt_off = cand;
                }
                if (jnt_off < 0 || wgt_off < 0) { jnt_off = wgt_off = -1; }
            }
            if (vcount + (size_t)pos_cnt > vcap) {
                size_t ncap = (vcount + (size_t)pos_cnt) * 2 + 64;
                float *nv = (float *)realloc(verts, ncap * GL_VERT_STRIDE * sizeof(float));
                if (!nv) continue;
                verts = nv; vcap = ncap;
            }
            if (icount + (size_t)idx_cnt > icap) {
                size_t ncap = (icount + (size_t)idx_cnt) * 2 + 64;
                uint16_t *ni = (uint16_t *)realloc(indices, ncap * sizeof(uint16_t));
                if (!ni) continue;
                indices = ni; icap = ncap;
            }
            size_t base = vcount;
            for (int i = 0; i < pos_cnt; i++) {
                float xyz[3];
                memcpy(xyz, bin + pos_off + (size_t)i * (size_t)pos_stride, 12);
                float x = glb_finite_or(xyz[0], 0), y = glb_finite_or(xyz[1], 0),
                      z = glb_finite_or(xyz[2], 0);
                float *v = verts + (vcount + (size_t)i) * GL_VERT_STRIDE;
                if (jnt_off >= 0) { v[0] = x; v[1] = y; v[2] = z; } /* skinned: bind space */
                else {
                    v[0] = glb_finite_or(m[0]*x + m[4]*y + m[8]*z + m[12], 0);
                    v[1] = glb_finite_or(m[1]*x + m[5]*y + m[9]*z + m[13], 0);
                    v[2] = glb_finite_or(m[2]*x + m[6]*y + m[10]*z + m[14], 0);
                }
                v[3] = v[4] = v[5] = 0;
                if (uv_off >= 0 && i < uv_cnt) {
                    float uv[2];
                    memcpy(uv, bin + uv_off + (size_t)i * (size_t)uv_stride, 8);
                    v[6] = glb_finite_or(uv[0], -1.0f);
                    v[7] = glb_finite_or(uv[1], -1.0f);
                } else { v[6] = -1.0f; v[7] = -1.0f; }
                v[8] = mat_col[0]; v[9] = mat_col[1]; v[10] = mat_col[2];
                v[11] = v[12] = v[13] = v[14] = 0.0f;
                v[15] = 1.0f; v[16] = v[17] = v[18] = 0.0f;
                if (jnt_off >= 0) {
                    const uint8_t *jp = bin + jnt_off + (size_t)i * (size_t)jnt_stride;
                    const uint8_t *wp = bin + wgt_off + (size_t)i * (size_t)wgt_stride;
                    float wsum = 0.0f;
                    for (int k = 0; k < 4; k++) {
                        int j = jnt_comp == 5121 ? jp[k] : (jp[k*2] | (jp[k*2+1] << 8));
                        if (j >= GL_MAX_BONES) j = 0;
                        float w;
                        if (wgt_comp == 5126) { memcpy(&w, wp + k * 4, 4); w = glb_finite_or(w, 0.0f); }
                        else if (wgt_comp == 5121) w = wp[k] / 255.0f;
                        else w = (wp[k*2] | (wp[k*2+1] << 8)) / 65535.0f;
                        if (w < 0.0f) w = 0.0f;
                        v[11 + k] = (float)j; v[15 + k] = w; wsum += w;
                    }
                    if (wsum > 1e-6f) { for (int k = 0; k < 4; k++) v[15 + k] /= wsum; }
                    else { v[15] = 1.0f; v[16] = v[17] = v[18] = 0.0f; }
                }
            }
            vcount += (size_t)pos_cnt;
            for (int i = 0; i + 2 < idx_cnt; i += 3) {
                uint32_t ix[3];
                int ok = 1;
                for (int k = 0; k < 3; k++) {
                    const uint8_t *ip = bin + idx_off + (size_t)(i + k) * (size_t)idx_stride;
                    ix[k] = isz == 4 ? (uint32_t)ip[0] | ((uint32_t)ip[1] << 8) |
                                       ((uint32_t)ip[2] << 16) | ((uint32_t)ip[3] << 24)
                          : isz == 2 ? (uint32_t)ip[0] | ((uint32_t)ip[1] << 8)
                          : (uint32_t)ip[0];
                    if (ix[k] >= (uint32_t)pos_cnt) ok = 0;
                }
                if (!ok) continue; /* drop corrupt triangle, keep the rest */
                indices[icount++] = (uint16_t)(base + ix[0]);
                indices[icount++] = (uint16_t)(base + ix[1]);
                indices[icount++] = (uint16_t)(base + ix[2]);
            }
        }
    }
    if (!verts || !indices || vcount == 0 || icount == 0) {
        free(verts); free(indices);
        return 0;
    }
    /* normalize bounds to ~2 units, centered */
    float mn[3] = {1e9f,1e9f,1e9f}, mx[3] = {-1e9f,-1e9f,-1e9f};
    for (size_t i = 0; i < vcount; i++) for (int a = 0; a < 3; a++) {
        float c = verts[i*GL_VERT_STRIDE+a]; if (c < mn[a]) mn[a] = c; if (c > mx[a]) mx[a] = c; }
    float ext = 0; for (int a = 0; a < 3; a++) if (mx[a]-mn[a] > ext) ext = mx[a]-mn[a];
    float nsc = ext > 0 ? 2.0f / ext : 1.0f;
    if (out_skin && out_skin->has) {
        for (int a = 0; a < 3; a++) out_skin->center[a] = (mn[a] + mx[a]) * 0.5f;
        out_skin->nsc = nsc;
    }
    for (size_t i = 0; i < vcount; i++) for (int a = 0; a < 3; a++)
        verts[i*GL_VERT_STRIDE+a] = (verts[i*GL_VERT_STRIDE+a] - (mn[a]+mx[a])*0.5f) * nsc;
    for (size_t i = 0; i + 2 < icount; i += 3) {
        uint16_t i0 = indices[i], i1 = indices[i+1], i2 = indices[i+2];
        float ax = verts[i1*GL_VERT_STRIDE]-verts[i0*GL_VERT_STRIDE], ay = verts[i1*GL_VERT_STRIDE+1]-verts[i0*GL_VERT_STRIDE+1], az = verts[i1*GL_VERT_STRIDE+2]-verts[i0*GL_VERT_STRIDE+2];
        float bx = verts[i2*GL_VERT_STRIDE]-verts[i0*GL_VERT_STRIDE], by = verts[i2*GL_VERT_STRIDE+1]-verts[i0*GL_VERT_STRIDE+1], bz = verts[i2*GL_VERT_STRIDE+2]-verts[i0*GL_VERT_STRIDE+2];
        float nx = ay*bz-az*by, ny = az*bx-ax*bz, nz = ax*by-ay*bx;
        verts[i0*GL_VERT_STRIDE+3]+=nx; verts[i0*GL_VERT_STRIDE+4]+=ny; verts[i0*GL_VERT_STRIDE+5]+=nz;
        verts[i1*GL_VERT_STRIDE+3]+=nx; verts[i1*GL_VERT_STRIDE+4]+=ny; verts[i1*GL_VERT_STRIDE+5]+=nz;
        verts[i2*GL_VERT_STRIDE+3]+=nx; verts[i2*GL_VERT_STRIDE+4]+=ny; verts[i2*GL_VERT_STRIDE+5]+=nz;
    }
    *out_verts = verts; *out_vcount = vcount;
    *out_idx = indices; *out_icount = icount;
    return 1;
}
/* GLB_PARSE_END */

static const char *DEFAULT_VERT_GLSL =
    "#version 300 es\n"
    "layout(location = 0) in vec3 a_pos;\n"
    "layout(location = 1) in vec3 a_norm;\n"
    "layout(location = 2) in vec2 a_uv;\n"
    "layout(location = 3) in vec3 a_col;\n"
    "layout(location = 4) in vec4 a_joints;\n"
    "layout(location = 5) in vec4 a_weights;\n"
    "uniform mat4 u_bones[32];\n"
    "uniform float u_skinOn;\n"
    "uniform mat4 u_mvp;\n"
    "uniform mat4 u_model;\n"
    "uniform float u_time;\n"
    "uniform vec3 u_impact_pos;\n"
    "uniform float u_impact_time;\n"
    "uniform float u_impact_on;\n"
    "out vec3 v_norm;\n"
    "out vec3 v_pos;\n"
    "out vec3 v_world;\n"
    "out vec2 v_uv;\n"
    "out vec3 v_col;\n"
    "void main() {\n"
    "    vec3 skP = a_pos; vec3 skN = a_norm;\n"
    "    if (u_skinOn > 0.5) {\n"
    "        mat4 skinM = a_weights.x * u_bones[int(a_joints.x + 0.5)]\n"
    "                   + a_weights.y * u_bones[int(a_joints.y + 0.5)]\n"
    "                   + a_weights.z * u_bones[int(a_joints.z + 0.5)]\n"
    "                   + a_weights.w * u_bones[int(a_joints.w + 0.5)];\n"
    "        skP = (skinM * vec4(a_pos, 1.0)).xyz;\n"
    "        skN = mat3(skinM) * a_norm;\n"
    "    }\n"
    "    v_norm = normalize(mat3(u_model) * skN);\n" /* 5.30 world normals */
    "    v_uv = a_uv;\n"
    "    v_col = a_col;\n"
    "    vec3 impP = skP;\n"
    "    if (u_impact_on > 0.5 && u_impact_time < 1.2) {\n"
    "        float impD = distance(a_pos, u_impact_pos);\n"
    "        float impQ = (impD - u_impact_time * 2.2) * 3.0;\n"
    "        float impWave = exp(-impQ * impQ);\n"
    "        float impFade = 1.0 - u_impact_time / 1.2;\n"
    "        impP += a_norm * impWave * impFade * impFade * 0.06;\n"
    "    }\n"
    "    v_pos = impP;\n"
    "    v_world = (u_model * vec4(impP, 1.0)).xyz;\n"
    "    gl_Position = u_mvp * vec4(impP, 1.0);\n"
    "}\n";

/* u_kind: 0 lit mesh, 1 terrain (biome palette+noise+slope), 2 emissive.
   u_atmo = sky/horizon colour, u_ground = biome ground colour (gl_atmo). */
static const char *DEFAULT_FRAG_GLSL =
    "#version 300 es\n"
    "precision highp float;\n"
    "in vec3 v_norm;\n"
    "in vec3 v_pos;\n"
    "in vec3 v_world;\n"
    "in vec2 v_uv;\n"
    "in vec3 v_col;\n"
    "uniform float u_time;\n"
    "uniform vec2 u_res;\n"
    "uniform vec3 u_tint;\n"
    "uniform float u_sky;\n"
    "uniform vec3 u_atmo;\n"
    "uniform vec3 u_ground;\n"
    "uniform vec3 u_cam;\n"
    "uniform float u_kind;\n"
    "uniform sampler2D u_tex;\n"
    "uniform float u_texOn;\n"
    "uniform float u_fog;\n"
    "uniform float u_water;\n"
    "uniform float u_gravity;\n"
    "uniform float u_aurora;\n"
    "uniform float u_depth;\n"
    "uniform float u_horizon;\n"
    "uniform vec3 u_impact_pos;\n"
    "uniform float u_impact_time;\n"
    "uniform float u_impact_on;\n"
    "out vec4 fragColor;\n"
    "float hash(vec2 p){ return fract(sin(dot(p, vec2(127.1,311.7))) * 43758.5453); }\n"
    "float vnoise(vec2 p){ vec2 i=floor(p), f=fract(p); f=f*f*(3.0-2.0*f);\n"
    "  return mix(mix(hash(i),hash(i+vec2(1,0)),f.x), mix(hash(i+vec2(0,1)),hash(i+vec2(1,1)),f.x), f.y); }\n"
    "void main() {\n"
    "    if (u_sky > 0.5) {\n"
    "        vec2 uv = gl_FragCoord.xy / u_res;\n"
    "        vec3 zen = mix(vec3(0.004,0.008,0.028), u_atmo * 0.55 + vec3(0.02,0.05,0.10), u_depth);\n"
    "        vec3 hor = mix(u_atmo * 0.35, u_atmo * 1.30 + vec3(0.10,0.08,0.05), u_depth);\n"
    "        vec3 col = mix(hor, zen, smoothstep(u_horizon, 0.98, uv.y));\n"
    "        col = mix(hor, col, smoothstep(u_horizon - 0.22, u_horizon, uv.y));\n"
    "        float horizon = exp(-abs(uv.y - u_horizon) * (14.0 - 4.0 * u_depth));\n"
    "        col += hor * 0.55 * horizon * u_depth;\n"
    "        vec2 sunP = vec2(0.72, u_horizon + 0.20);\n"
    "        float sunD = length((uv - sunP) * vec2(1.0,1.7));\n"
    "        col += vec3(1.0,0.84,0.58) * (pow(max(0.0,1.0-sunD),6.0) * 0.5 + smoothstep(0.045,0.030,sunD) * 0.9);\n"
    "        vec2 g = floor(gl_FragCoord.xy / 3.0);\n"
    "        float h = hash(g);\n"
    "        float starFade = smoothstep(u_horizon + 0.04, 0.85, uv.y) * (1.0 - u_depth) * (1.0 - u_depth);\n"
    "        if (h > 0.997) col += vec3(0.9) * starFade * (0.5 + 0.5 * sin(u_time * 2.0 + h * 40.0));\n"
    "        float neb = sin(uv.x * 6.0 + u_time * 0.02) * sin(uv.y * 5.0 - u_time * 0.015);\n"
    "        col += vec3(0.03, 0.01, 0.06) * max(neb, 0.0) * starFade;\n"
    "        float aurBand = smoothstep(0.58, 0.74, uv.y) * (1.0 - smoothstep(0.88, 1.0, uv.y));\n"
    "        float aurWave = 0.5 + 0.5 * sin(uv.x * 22.0 + sin(uv.x * 7.0 - u_time * 0.35) * 2.4 + u_time * 0.22);\n"
    "        float aurRay = 0.55 + 0.45 * sin(uv.x * 90.0 + u_time * 0.6);\n"
    "        vec3 aurCol = mix(vec3(0.10, 0.85, 0.45), vec3(0.45, 0.20, 0.85), uv.y);\n"
    "        col += aurCol * (aurBand * aurWave * aurRay * u_aurora * 0.55);\n"
    "        fragColor = vec4(col, 1.0); return;\n"
    "    }\n"
    "    vec3 n = normalize(v_norm);\n"
    "    vec3 lightDir = normalize(vec3(0.6, 0.8, 1.0));\n"
    "    float diff = max(dot(n, lightDir), 0.0);\n"
    "    float hemi = 0.5 + 0.5 * n.y;\n"
    "    vec3 viewDir = normalize(u_cam - v_world);\n"
    "    vec3 hv = normalize(lightDir + viewDir);\n"
    "    float spec = pow(max(dot(n, hv), 0.0), 42.0);\n"
    "    float rim = pow(1.0 - max(dot(n, viewDir), 0.0), 3.0);\n"
    "    vec3 base = u_tint;\n"
    "    vec3 col;\n"
    "    if (u_kind > 3.5) { vec3 sp = normalize(v_pos); " /* 5.30 planet kind */
        "float cont = vnoise(sp.xz * 4.0 + sp.y * 3.0) * 0.6 + vnoise(sp.zy * 9.0 - sp.x * 5.0) * 0.4; "
        "float land = smoothstep(0.46, 0.56, cont); "
        "vec3 ocean = mix(vec3(0.02,0.10,0.28), vec3(0.05,0.30,0.48), cont); "
        "vec3 terra = mix(u_ground * 0.55, u_ground * 1.25 + vec3(0.10,0.07,0.02), cont); "
        "vec3 surf = mix(ocean, terra, land); "
        "float ice = smoothstep(0.78, 0.92, abs(sp.y)); surf = mix(surf, vec3(0.88,0.92,0.96), ice); "
        "float swirl = vnoise(sp.xz * 7.0 + vec2(u_time * 0.008, sp.y * 6.0)); "
        "surf = mix(surf, vec3(0.94), smoothstep(0.62, 0.80, swirl) * 0.55); "
        "float term = clamp(dot(n, lightDir) * 1.6 + 0.25, 0.04, 1.15); "
        "float fres = pow(1.0 - max(dot(n, viewDir), 0.0), 3.0); "
        "col = surf * term + u_atmo * fres * 1.4 + vec3(0.35,0.55,0.85) * fres * 0.35; "
        "fragColor = vec4(col, 1.0); return; }\n"
    "    if (u_kind > 2.5) { float cn = vnoise(v_pos.xz * 2.2 + v_pos.y * 1.6); " /* 5.30 soft cloud */
        "float erode = smoothstep(0.18, 0.72, cn * 0.65 + max(n.y,0.0) * 0.45); "
        "col = mix(vec3(0.46,0.50,0.58), vec3(0.97,0.96,0.93), clamp(0.30 + 0.70 * n.y + 0.30 * cn, 0.0, 1.0)); "
        "float cd = length(v_world - u_cam); "
        "col = mix(col, u_atmo * 1.18 + vec3(0.015), (1.0 - exp(-cd * u_fog)) * 0.85); "
        "fragColor = vec4(col, 0.50 * erode); return; }\n"
    "    else if (u_kind > 1.5) { col = base * 1.75; }\n"
    "    else if (u_kind > 0.5) {\n"
    "        float hn = clamp((v_pos.y + 4.1) / 2.9, 0.0, 1.0);\n"
    "        float nz = vnoise(v_pos.xz * 1.9) * 0.55 + vnoise(v_pos.xz * 5.3) * 0.30 + vnoise(v_pos.xz * 13.0) * 0.15;\n"
        "        float patchN = vnoise(v_pos.xz * 0.55 + 7.3);\n"
    "        vec3 low = u_ground * 0.42;\n"
    "        vec3 mid = u_ground * (0.55 + 0.95 * nz);\n"
    "        vec3 high = mix(u_ground, vec3(0.86,0.89,0.92), 0.62);\n"
    "        base = hn < 0.55 ? mix(low, mid, hn / 0.55) : mix(mid, high, (hn - 0.55) / 0.45);\n"
    "        float rock = 1.0 - smoothstep(0.55, 0.86, n.y);\n"
    "        base = mix(base, vec3(0.34,0.32,0.30) * (0.7 + 0.6 * nz), rock * 0.75);\n"
        "        base = mix(base, base * vec3(1.25,1.05,0.62), smoothstep(0.58,0.78,patchN) * 0.80);\n"
        "        base = mix(base, base * vec3(0.55,0.85,0.70), (1.0 - smoothstep(0.22,0.42,patchN)) * 0.65);\n"
    "        float detail = vnoise(v_world.xz * 6.0) * 0.5 + vnoise(v_world.xz * 18.0) * 0.5;\n"
    "        vec2 tuv = v_uv.x >= 0.0 ? v_uv : v_world.xz * 0.045;\n"
    "        vec3 texc = texture(u_tex, tuv).rgb;\n"
    "        base = mix(base, texc * (0.45 + 0.85 * nz), u_texOn * 0.78);\n"
        "        float wl = 0.34 * u_water;\n"
        "        float wmask = step(0.001, u_water) * (1.0 - smoothstep(wl - 0.015, wl + 0.015, hn));\n"
        "        float ripple = vnoise(v_world.xz * 2.6 + vec2(u_time * 0.35, u_time * 0.22) * sqrt(max(u_gravity, 0.01))) * 0.6"
        " + vnoise(v_world.xz * 7.0 - vec2(u_time * 0.5, 0.0)) * 0.4;\n"
        "        vec3 waterC = mix(vec3(0.015, 0.10, 0.24), vec3(0.10, 0.45, 0.55),"
        " clamp(hn / max(wl, 0.001), 0.0, 1.0));\n"
        "        waterC += vec3(0.35, 0.45, 0.45) * pow(ripple, 6.0);\n"
        "        base = mix(base, waterC, wmask);\n"
        "        float foamBand = clamp(1.0 - abs(hn - wl) / 0.030, 0.0, 1.0) * step(0.001, u_water);\n"
        "        float foam = foamBand * (0.45 + 0.55 * vnoise(v_world.xz * 9.0 + u_time * 0.6));\n"
        "        base = mix(base, vec3(0.92, 0.96, 0.97), foam * 0.55);\n"
        "        col = base * (0.72 + 0.55 * detail) * (0.22 + 0.36 * hemi + 0.74 * diff)"
        " + spec * (0.06 + wmask * 0.55);\n"
    "    } else {\n"
    "        if (v_col.r >= 0.0) { vec3 matc = pow(clamp(v_col, 0.0, 1.0), vec3(0.4545));\n"
    "            base = mix(u_tint, matc * 1.0, 0.65); }\n" /* 5.30 not blown white */
    "        if (v_uv.x >= 0.0) { vec2 pg = abs(fract(v_uv * 6.0) - 0.5);\n"
    "            float panel = smoothstep(0.46, 0.50, max(pg.x, pg.y));\n"
    "            base *= 1.0 - panel * 0.16; }\n"
    "        col = base * (0.24 + 0.30 * hemi + 0.62 * diff) + spec * 0.26\n"
    "            + rim * vec3(0.30, 0.52, 0.72) * 0.42;\n"
    "    }\n"
    "    if (u_impact_on > 0.5 && u_impact_time < 1.2) {\n"
    "        float impD = distance(v_pos, u_impact_pos);\n"
    "        float impGlow = exp(-impD * impD * 2.0) * exp(-u_impact_time * 3.0);\n"
    "        col += vec3(1.0, 0.45, 0.15) * impGlow * 0.8;\n"
    "    }\n"
    "    float dist = length(v_world - u_cam);\n"
    "    float fogF = (1.0 - exp(-dist * u_fog * (0.75 + 0.25 * u_gravity))) * (u_kind > 1.5 ? 0.30 : (u_kind > 0.5 ? 0.92 : 0.80)) /* 5.30 terrain rim fogs out */;\n"
    "    col = mix(col, u_atmo * 1.18 + vec3(0.015), fogF);\n"
    "    fragColor = vec4(col, 1.0);\n"
    "}\n";

/* Minimal known-good fallback: if the rich default/custom shader ever
   fails to compile (e.g. a reserved GLSL keyword), the scene still draws
   sky + lit meshes instead of a black screen. */
static const char *FALLBACK_FRAG_GLSL =
    "#version 300 es\n"
    "precision highp float;\n"
    "in vec3 v_norm; in vec3 v_pos; in vec3 v_world; in vec2 v_uv; in vec3 v_col;\n"
    "uniform vec3 u_tint; uniform float u_sky; uniform vec3 u_atmo;\n"
    "uniform vec3 u_ground; uniform vec2 u_res; uniform float u_kind;\n"
    "out vec4 fragColor;\n"
    "void main() {\n"
    "    if (u_sky > 0.5) { float y = gl_FragCoord.y / max(u_res.y, 1.0);\n"
    "        fragColor = vec4(mix(u_ground * 0.45, u_atmo * 1.3 + vec3(0.02,0.04,0.09), smoothstep(0.25, 0.85, y)), 1.0); return; }\n"
    "    vec3 n = normalize(v_norm + vec3(0.0, 0.001, 0.0));\n"
    "    float diff = max(dot(n, normalize(vec3(0.6, 0.8, 1.0))), 0.0);\n"
    "    vec3 base = u_kind > 0.5 && u_kind < 1.5 ? u_ground : u_tint;\n"
    "    fragColor = vec4(base * (0.35 + 0.75 * diff) + vec3(0.03), 1.0);\n"
    "}\n";

static GLuint compile_shader(GLenum type, const char *src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024] = {0};
        glGetShaderInfoLog(s, sizeof(log) - 1, NULL, log);
        __android_log_print(ANDROID_LOG_ERROR, "GameLoaderGL",
            "shader compile FAILED (%s): %s", type == GL_VERTEX_SHADER ? "vert" : "frag", log);
        glDeleteShader(s); return 0;
    }
    return s;
}

static GLuint link_program(const char *vs_src, const char *fs_src) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src);
    if (!vs) return 0;
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!fs) { glDeleteShader(vs); return 0; }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024] = {0};
        glGetProgramInfoLog(prog, sizeof(log) - 1, NULL, log);
        __android_log_print(ANDROID_LOG_ERROR, "GameLoaderGL", "program link FAILED: %s", log);
        glDeleteProgram(prog); return 0;
    }
    return prog;
}

static void mat4_identity(float *m) {
    memset(m, 0, 16 * sizeof(float));
    m[0] = m[5] = m[10] = m[15] = 1.0f;
}

static void mat4_mul(float *out, const float *a, const float *b) {
    float r[16];
    for (int c = 0; c < 4; c++) {
        for (int row = 0; row < 4; row++) {
            r[c * 4 + row] =
                a[0 * 4 + row] * b[c * 4 + 0] +
                a[1 * 4 + row] * b[c * 4 + 1] +
                a[2 * 4 + row] * b[c * 4 + 2] +
                a[3 * 4 + row] * b[c * 4 + 3];
        }
    }
    memcpy(out, r, sizeof(r));
}

static void mat4_perspective(float *m, float fovy_rad, float aspect, float zn, float zf) {
    (void)zf;
    float f = 1.0f / tanf(fovy_rad * 0.5f);
    memset(m, 0, 16 * sizeof(float));
    m[0] = f / aspect;
    m[5] = f;
    /* Infinite far-plane projection (epsilon-nudged for ES 3.0 [-1, 1] NDC) */
    m[10] = -1.0f + 1e-6f;
    m[11] = -1.0f;
    m[14] = -2.0f * zn;
}

static void mat4_look_at(float *m, float ex, float ey, float ez, float tx, float ty, float tz) {
    float fx = tx - ex, fy = ty - ey, fz = tz - ez;
    float fl = sqrtf(fx * fx + fy * fy + fz * fz);
    if (fl < 1e-5f) { mat4_identity(m); m[12] = -ex; m[13] = -ey; m[14] = -ez; return; }
    fx /= fl; fy /= fl; fz /= fl;
    /* up = (0, 1, 0) */
    float sx = -fz, sy = 0.0f, sz = fx;
    float sl = sqrtf(sx * sx + sy * sy + sz * sz);
    if (sl < 1e-5f) { sx = 1.0f; sy = 0.0f; sz = 0.0f; } else { sx /= sl; sy /= sl; sz /= sl; }
    float ux = sy * fz - sz * fy;
    float uy = sz * fx - sx * fz;
    float uz = sx * fy - sy * fx;
    m[0] = sx;  m[4] = sy;  m[8]  = sz;  m[12] = -(sx * ex + sy * ey + sz * ez);
    m[1] = ux;  m[5] = uy;  m[9]  = uz;  m[13] = -(ux * ex + uy * ey + uz * ez);
    m[2] = -fx; m[6] = -fy; m[10] = -fz; m[14] =  (fx * ex + fy * ey + fz * ez);
    m[3] = 0.0f; m[7] = 0.0f; m[11] = 0.0f; m[15] = 1.0f;
}

static void mat4_model(float *m, float rx, float ry, float rz, float s) {
    float cx = cosf(rx), sx = sinf(rx);
    float cy = cosf(ry), sy = sinf(ry);
    float cz = cosf(rz), sz = sinf(rz);
    mat4_identity(m);
    /* Ry * Rx * Rz * scale */
    m[0] = (cy * cz + sy * sx * sz) * s;
    m[1] = (cx * sz) * s;
    m[2] = (-sy * cz + cy * sx * sz) * s;
    m[4] = (-cy * sz + sy * sx * cz) * s;
    m[5] = (cx * cz) * s;
    m[6] = (sy * sz + cy * sx * cz) * s;
    m[8] = (sy * cx) * s;
    m[9] = (-sx) * s;
    m[10] = (cy * cx) * s;
}

/* Conservative sphere-vs-frustum test (Gribb-Hartmann planes from the
   column-major view-projection). Radius is generous (mesh extents are
   normalized, terrain/cloud instances are huge) so nothing visible is
   culled; it only skips draw calls fully outside the view. */
static int gl_sphere_visible(const float *vp, float x, float y, float z, float r) {
    for (int pl = 0; pl < 6; pl++) {
        int axis = pl >> 1;              /* 0=x 1=y 2=z */
        float sign = (pl & 1) ? -1.0f : 1.0f;
        /* plane = row3 +/- row<axis>; row i = vp[i],vp[4+i],vp[8+i],vp[12+i] */
        float a = vp[3] + sign * vp[axis];
        float b = vp[7] + sign * vp[4 + axis];
        float c = vp[11] + sign * vp[8 + axis];
        float d = vp[15] + sign * vp[12 + axis];
        float len = sqrtf(a * a + b * b + c * c);
        if (len < 1e-6f) continue;
        if ((a * x + b * y + c * z + d) / len < -r) return 0;
    }
    return 1;
}



/* 5.31 skeletal animation sampling: bind TRS overridden by clip
   channels (linear lerp / quaternion slerp), hierarchy world matrices,
   bone = N * jointWorld * IBM * N^-1 (N = loader normalization), so
   skinned vertices live in the same normalized space as static ones. */
static void quat_slerp(float *o, const float *a, const float *b, float t) {
    float d = a[0]*b[0] + a[1]*b[1] + a[2]*b[2] + a[3]*b[3];
    float bb[4]; for (int k = 0; k < 4; k++) bb[k] = b[k];
    if (d < 0) { d = -d; for (int k = 0; k < 4; k++) bb[k] = -bb[k]; }
    if (d > 0.9995f) {
        for (int k = 0; k < 4; k++) o[k] = a[k] + (bb[k] - a[k]) * t;
    } else {
        float th = acosf(d > 1.0f ? 1.0f : d), sn = sinf(th);
        float wa = sinf((1.0f - t) * th) / sn, wb = sinf(t * th) / sn;
        for (int k = 0; k < 4; k++) o[k] = wa * a[k] + wb * bb[k];
    }
    float l = sqrtf(o[0]*o[0] + o[1]*o[1] + o[2]*o[2] + o[3]*o[3]);
    if (l < 1e-6f) { o[0] = o[1] = o[2] = 0; o[3] = 1; }
    else for (int k = 0; k < 4; k++) o[k] /= l;
}
static void trs_matrix(float *m, const float *t, const float *q, const float *sc) {
    float x = q[0], y = q[1], z = q[2], w = q[3];
    float l = sqrtf(x*x + y*y + z*z + w*w);
    if (l < 1e-6f) { x = y = z = 0; w = 1; } else { x/=l; y/=l; z/=l; w/=l; }
    m[0] = (1 - 2*(y*y + z*z)) * sc[0]; m[1] = 2*(x*y + z*w) * sc[0];
    m[2] = 2*(x*z - y*w) * sc[0];       m[3] = 0;
    m[4] = 2*(x*y - z*w) * sc[1];       m[5] = (1 - 2*(x*x + z*z)) * sc[1];
    m[6] = 2*(y*z + x*w) * sc[1];       m[7] = 0;
    m[8] = 2*(x*z + y*w) * sc[2];       m[9] = 2*(y*z - x*w) * sc[2];
    m[10] = (1 - 2*(x*x + y*y)) * sc[2]; m[11] = 0;
    m[12] = t[0]; m[13] = t[1]; m[14] = t[2]; m[15] = 1;
}
static void skin_bone_matrices(GlSkin *sk, float *out /* GL_MAX_BONES*16 */) {
    static float lt[GL_MAX_NODES][3], lr[GL_MAX_NODES][4], ls[GL_MAX_NODES][3];
    static float world[GL_MAX_NODES][16];
    static int done[GL_MAX_NODES];
    int nn = sk->nodes > 0 ? sk->nodes : 1;
    for (int i = 0; i < nn; i++) {
        memcpy(lt[i], sk->bt[i], 12); memcpy(lr[i], sk->br[i], 16); memcpy(ls[i], sk->bs[i], 12);
        done[i] = 0;
    }
    if (sk->clips > 0) {
        int ci = sk->anim_clip;
        if (ci < 0 || ci >= sk->clips) ci = 0;
        GlAnimClip *clip = &sk->clip[ci];
        float dur = clip->duration > 0.001f ? clip->duration : 1.0f;
        float time = fmodf(sk->anim_time, dur);
        if (time < 0) time += dur;
        for (int h = 0; h < clip->nchan; h++) {
            GlAnimChannel *ch = &clip->chans[h];
            if (ch->count <= 0 || ch->node >= nn) continue;
            int k = 0;
            while (k + 1 < ch->count && ch->times[k + 1] < time) k++;
            int k2 = k + 1 < ch->count ? k + 1 : k;
            float span = ch->times[k2] - ch->times[k];
            float f = span > 1e-6f ? (time - ch->times[k]) / span : 0.0f;
            if (f < 0) f = 0; if (f > 1) f = 1;
            const float *va = ch->vals + (size_t)k * ch->comp;
            const float *vb = ch->vals + (size_t)k2 * ch->comp;
            if (ch->path == 0) for (int a = 0; a < 3; a++) lt[ch->node][a] = va[a] + (vb[a] - va[a]) * f;
            else if (ch->path == 2) for (int a = 0; a < 3; a++) ls[ch->node][a] = va[a] + (vb[a] - va[a]) * f;
            else quat_slerp(lr[ch->node], va, vb, f);
        }
    }
    for (int pass = 0; pass < GL_MAX_NODES; pass++) {
        int progressed = 0;
        for (int i = 0; i < nn; i++) {
            if (done[i]) continue;
            int par = sk->parent[i];
            if (par >= 0 && par < nn && !done[par]) continue;
            float local[16];
            trs_matrix(local, lt[i], lr[i], ls[i]);
            if (par >= 0 && par < nn) mat4_mul(world[i], world[par], local);
            else memcpy(world[i], local, 64);
            done[i] = 1; progressed = 1;
        }
        if (!progressed) break;
    }
    float nmat[16], ninv[16];
    mat4_identity(nmat); mat4_identity(ninv);
    float nsc = sk->nsc > 1e-6f ? sk->nsc : 1.0f;
    nmat[0] = nmat[5] = nmat[10] = nsc;
    nmat[12] = -sk->center[0] * nsc; nmat[13] = -sk->center[1] * nsc; nmat[14] = -sk->center[2] * nsc;
    ninv[0] = ninv[5] = ninv[10] = 1.0f / nsc;
    ninv[12] = sk->center[0]; ninv[13] = sk->center[1]; ninv[14] = sk->center[2];
    for (int b = 0; b < GL_MAX_BONES; b++) {
        float *o = out + b * 16;
        if (b >= sk->bones) { mat4_identity(o); continue; }
        int jn = sk->joints[b];
        float tmp[16], tmp2[16];
        if (jn >= 0 && jn < nn && done[jn]) mat4_mul(tmp, world[jn], sk->ibm[b]);
        else memcpy(tmp, sk->ibm[b], 64);
        mat4_mul(tmp2, nmat, tmp);
        mat4_mul(o, tmp2, ninv);
    }
}
static void upload_skin(int slot, GLint u_bones, GLint u_skinOn) {
    if (u_skinOn < 0) return;
    if (slot < 0 || slot >= GL_MAX_SLOTS || !g_skin[slot].has || g_skin[slot].bones <= 0) {
        glUniform1f(u_skinOn, 0.0f); return;
    }
    float bones[GL_MAX_BONES * 16];
    pthread_mutex_lock(&g_gl_state_mutex);
    skin_bone_matrices(&g_skin[slot], bones);
    pthread_mutex_unlock(&g_gl_state_mutex);
    if (u_bones >= 0) glUniformMatrix4fv(u_bones, GL_MAX_BONES, GL_FALSE, bones);
    glUniform1f(u_skinOn, 1.0f);
}

/* 5.30 procedural primitive slots: 10 planet sphere, 11 cloud puffs,
   12 rock, 13 tree cone, 14 pad disc. Generated once into slot table;
   cartridges instance them like GLB slots. No ship hulls borrowed. */
static void prim_push(float **v, size_t *n, size_t *cap, uint16_t **ix, size_t *in, size_t *icap,
                      float x,float y,float z,float nx,float ny,float nz) {
    if (*n >= *cap) { *cap = *cap ? *cap*2 : 1024; *v = (float*)realloc(*v, *cap*GL_VERT_STRIDE*sizeof(float)); }
    float *d = *v + (*n)*GL_VERT_STRIDE;
    d[0]=x; d[1]=y; d[2]=z; d[3]=nx; d[4]=ny; d[5]=nz; d[6]=-1; d[7]=-1; d[8]=-1; d[9]=-1; d[10]=-1;
    d[11]=d[12]=d[13]=d[14]=0; d[15]=1; d[16]=d[17]=d[18]=0;
    (*n)++;
    (void)ix; (void)in; (void)icap;
}
static void prim_tri(uint16_t **ix, size_t *in, size_t *icap, int a,int b,int c) {
    if (*in + 3 > *icap) { *icap = *icap ? *icap*2 : 2048; *ix = (uint16_t*)realloc(*ix, *icap*sizeof(uint16_t)); }
    (*ix)[(*in)++]=(uint16_t)a; (*ix)[(*in)++]=(uint16_t)b; (*ix)[(*in)++]=(uint16_t)c;
}
static void prim_sphere(float **v,size_t*n,size_t*cap,uint16_t**ix,size_t*in,size_t*icap,
                        float cx,float cy,float cz,float r,float sy,int lat,int lon,float rough) {
    int base=(int)*n;
    for (int i=0;i<=lat;i++){ float th=3.14159265f*i/lat;
      for (int j=0;j<=lon;j++){ float ph=6.2831853f*j/lon;
        float rr=r*(1.0f+rough*sinf(ph*3.0f+th*5.0f)*sinf(th*4.0f));
        float x=cx+rr*sinf(th)*cosf(ph), y=cy+rr*cosf(th)*sy, z=cz+rr*sinf(th)*sinf(ph);
        float nx=sinf(th)*cosf(ph), ny=cosf(th), nz=sinf(th)*sinf(ph);
        prim_push(v,n,cap,ix,in,icap,x,y,z,nx,ny,nz); } }
    for (int i=0;i<lat;i++) for (int j=0;j<lon;j++){
      int a=base+i*(lon+1)+j, b=a+lon+1;
      prim_tri(ix,in,icap,a,b,a+1); prim_tri(ix,in,icap,b,b+1,a+1); }
}
static void ensure_primitives(void) {
    static int done=0; if (done) return; done=1;
    struct {int slot; int kind;} defs[5]={{10,0},{11,1},{12,2},{13,3},{14,4}};
    for (int di=0;di<5;di++){ int slot=defs[di].slot; if (g_slot_verts[slot]) continue;
      float *v=NULL; size_t n=0,cap=0; uint16_t *ix=NULL; size_t in=0,icap=0;
      if (defs[di].kind==0) prim_sphere(&v,&n,&cap,&ix,&in,&icap,0,0,0,1.0f,1.0f,28,40,0.0f);
      else if (defs[di].kind==1){ /* cloud: flattened puff cluster */
        prim_sphere(&v,&n,&cap,&ix,&in,&icap,0,0,0,0.85f,0.42f,12,18,0.06f);
        prim_sphere(&v,&n,&cap,&ix,&in,&icap,-0.75f,-0.08f,0.15f,0.55f,0.38f,10,14,0.06f);
        prim_sphere(&v,&n,&cap,&ix,&in,&icap,0.78f,-0.05f,-0.10f,0.60f,0.40f,10,14,0.06f);
        prim_sphere(&v,&n,&cap,&ix,&in,&icap,0.25f,0.28f,0.30f,0.50f,0.42f,10,14,0.06f);
        prim_sphere(&v,&n,&cap,&ix,&in,&icap,-0.30f,0.22f,-0.35f,0.45f,0.40f,10,14,0.06f);
      }
      else if (defs[di].kind==2) prim_sphere(&v,&n,&cap,&ix,&in,&icap,0,0,0,0.9f,0.8f,9,12,0.28f);
      else if (defs[di].kind==3){ /* tree: cone canopy + trunk */
        int base=(int)n; int seg=12;
        prim_push(&v,&n,&cap,&ix,&in,&icap,0,1.15f,0,0,1,0);
        for(int j=0;j<=seg;j++){float a=6.2831853f*j/seg;
          prim_push(&v,&n,&cap,&ix,&in,&icap,cosf(a)*0.62f,-0.25f,sinf(a)*0.62f,cosf(a)*0.7f,0.7f,sinf(a)*0.7f);}
        for(int j=0;j<seg;j++) prim_tri(&ix,&in,&icap,base,base+2+j,base+1+j);
        prim_sphere(&v,&n,&cap,&ix,&in,&icap,0,-0.65f,0,0.16f,2.2f,6,8,0.0f);
      } else { /* pad disc */
        int seg=28; int base=(int)n;
        prim_push(&v,&n,&cap,&ix,&in,&icap,0,0.06f,0,0,1,0);
        for(int j=0;j<=seg;j++){float a=6.2831853f*j/seg;
          prim_push(&v,&n,&cap,&ix,&in,&icap,cosf(a),0.06f,sinf(a),0,1,0);}
        for(int j=0;j<seg;j++) prim_tri(&ix,&in,&icap,base,base+1+j,base+2+j);
        int b2=(int)n;
        for(int j=0;j<=seg;j++){float a=6.2831853f*j/seg;
          prim_push(&v,&n,&cap,&ix,&in,&icap,cosf(a),0.06f,sinf(a),cosf(a),0,sinf(a));
          prim_push(&v,&n,&cap,&ix,&in,&icap,cosf(a),-0.10f,sinf(a),cosf(a),0,sinf(a));}
        for(int j=0;j<seg;j++){int a=b2+j*2; prim_tri(&ix,&in,&icap,a,a+2,a+1); prim_tri(&ix,&in,&icap,a+1,a+2,a+3);}
      }
      g_slot_verts[slot]=v; g_slot_vcount[slot]=n; g_slot_idx[slot]=ix; g_slot_icount[slot]=in; g_slot_dirty[slot]=1;
    }
}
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

    const EGLint config_attribs_24[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 24,
        EGL_NONE
    };
    const EGLint config_attribs_16[] = {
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
    if ((!eglChooseConfig(display, config_attribs_24, &config, 1, &num_configs) || num_configs < 1) &&
        (!eglChooseConfig(display, config_attribs_16, &config, 1, &num_configs) || num_configs < 1)) {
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

    /* Build indexed 3D cube VAO/VBO/IBO (stride 19, uv/col sentinel) */
    const float cube_verts[] = {
        -1, -1, 1, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, -1, 1, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, 1, 1, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 1, 1, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, -1, -1, 0, 0, -1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, -1, -1, 0, 0, -1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 1, -1, 0, 0, -1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, 1, -1, 0, 0, -1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, -1, 1, 1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, -1, -1, 1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, 1, -1, 1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, 1, 1, 1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, -1, -1, -1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, -1, 1, -1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 1, 1, -1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 1, -1, -1, 0, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 1, 1, 0, 1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, 1, 1, 0, 1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, 1, -1, 0, 1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 1, -1, 0, 1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, -1, -1, 0, -1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, -1, -1, 0, -1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        1, -1, 1, 0, -1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, -1, 1, 0, -1, 0, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0
    };
    const uint16_t cube_idx[] = {
         0, 1, 2,  2, 3, 0,   4, 5, 6,  6, 7, 4,   8, 9,10, 10,11, 8,
        12,13,14, 14,15,12,  16,17,18, 18,19,16,  20,21,22, 22,23,20
    };
    GLuint vao = 0, vbo = 0, ibo = 0;
    glGenVertexArrays(1, &vao);
    glGenBuffers(1, &vbo);
    glGenBuffers(1, &ibo);
    glBindVertexArray(vao);
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(cube_verts), cube_verts, GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(cube_idx), cube_idx, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(3 * sizeof(float)));
    glEnableVertexAttribArray(2);
    glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(6 * sizeof(float)));
    glEnableVertexAttribArray(3);
    glVertexAttribPointer(3, 3, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(8 * sizeof(float)));
    glEnableVertexAttribArray(4);
    glVertexAttribPointer(4, 4, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(11 * sizeof(float)));
    glEnableVertexAttribArray(5);
    glVertexAttribPointer(5, 4, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(15 * sizeof(float)));
    glBindVertexArray(0);
    /* Dedicated fullscreen sky triangle (was reusing ship indices: diagonal split). */
    GLuint sky_vao = 0, sky_vbo = 0;
    {
        float sky_verts[] = {
        -1, -1, 0, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        3, -1, 0, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0,
        -1, 3, 0, 0, 0, 1, -1, -1, -1, -1, -1, 0,0,0,0, 1,0,0,0
    };
        glGenVertexArrays(1, &sky_vao); glGenBuffers(1, &sky_vbo);
        glBindVertexArray(sky_vao);
        glBindBuffer(GL_ARRAY_BUFFER, sky_vbo);
        glBufferData(GL_ARRAY_BUFFER, sizeof(sky_verts), sky_verts, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)0);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(3 * sizeof(float)));
        glEnableVertexAttribArray(2);
        glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(6 * sizeof(float)));
        glEnableVertexAttribArray(3);
        glVertexAttribPointer(3, 3, GL_FLOAT, GL_FALSE, GL_VERT_STRIDE * sizeof(float), (void *)(8 * sizeof(float)));
        glBindVertexArray(0);
    }

    GLsizei active_idx_count = 36;
    GLuint slot_vao[GL_MAX_SLOTS] = {0}, slot_vbo[GL_MAX_SLOTS] = {0}, slot_ibo[GL_MAX_SLOTS] = {0};
    GLsizei slot_idx_count[GL_MAX_SLOTS] = {0};
    GLuint prog = link_program(DEFAULT_VERT_GLSL, DEFAULT_FRAG_GLSL);
    if (!prog) {
        __android_log_print(ANDROID_LOG_ERROR, "GameLoaderGL",
            "default shader failed; using fallback shader (scene stays visible)");
        prog = link_program(DEFAULT_VERT_GLSL, FALLBACK_FRAG_GLSL);
    }
    /* Fresh GL context: re-upload retained mesh/shader instead of silently
       reverting to the cube/default shader after surface recreation. */
    pthread_mutex_lock(&g_gl_state_mutex);
    if (g_gl_mesh_verts && g_gl_mesh_idx) g_gl_mesh_dirty = 1;
    ensure_primitives(); /* 5.30 */
    for (int si = 0; si < GL_MAX_SLOTS; si++) if (g_slot_verts[si]) g_slot_dirty[si] = 1;
    if (g_gl_vert_src || g_gl_frag_src) g_gl_shader_dirty = 1;
    pthread_mutex_unlock(&g_gl_state_mutex);
    glEnable(GL_DEPTH_TEST);

    float t = 0.0f;
    float *inst_buf = NULL; int inst_buf_cap = 0; /* reused snapshot, no per-frame malloc */
    float cull_log_t = 0.0f; int cull_drawn = 0, cull_culled = 0;
    struct timespec prev_ts;
    clock_gettime(CLOCK_MONOTONIC, &prev_ts);
    while (g_gl_running) {
        struct timespec frame_start;
        clock_gettime(CLOCK_MONOTONIC, &frame_start);
        double dt_d = (double)(frame_start.tv_sec - prev_ts.tv_sec) +
                      (double)(frame_start.tv_nsec - prev_ts.tv_nsec) * 1e-9;
        prev_ts = frame_start;
        if (dt_d < 0.0) dt_d = 0.0;
        if (dt_d > 0.1) dt_d = 0.1;
        float dt = (float)dt_d;
        if (g_gl_mesh_dirty) {
            pthread_mutex_lock(&g_gl_state_mutex);
            if (g_gl_mesh_verts && g_gl_mesh_idx && g_gl_mesh_vert_count > 0 && g_gl_mesh_idx_count > 0) {
                glBindVertexArray(vao);
                glBindBuffer(GL_ARRAY_BUFFER, vbo);
                glBufferData(GL_ARRAY_BUFFER,
                             (GLsizeiptr)(g_gl_mesh_vert_count * GL_VERT_STRIDE * sizeof(float)),
                             g_gl_mesh_verts, GL_DYNAMIC_DRAW);
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ibo);
                glBufferData(GL_ELEMENT_ARRAY_BUFFER,
                             (GLsizeiptr)(g_gl_mesh_idx_count * sizeof(uint16_t)),
                             g_gl_mesh_idx, GL_DYNAMIC_DRAW);
                glBindVertexArray(0);
                active_idx_count = (GLsizei)g_gl_mesh_idx_count;
            }
            g_gl_mesh_dirty = 0;
            pthread_mutex_unlock(&g_gl_state_mutex);
        }

        for (int si = 0; si < GL_MAX_SLOTS; si++) if (g_slot_dirty[si]) {
            pthread_mutex_lock(&g_gl_state_mutex);
            if (g_slot_verts[si] && g_slot_idx[si] && g_slot_vcount[si] > 0) {
                if (!slot_vao[si]) { glGenVertexArrays(1,&slot_vao[si]); glGenBuffers(1,&slot_vbo[si]); glGenBuffers(1,&slot_ibo[si]); }
                glBindVertexArray(slot_vao[si]);
                glBindBuffer(GL_ARRAY_BUFFER, slot_vbo[si]);
                glBufferData(GL_ARRAY_BUFFER,(GLsizeiptr)(g_slot_vcount[si]*GL_VERT_STRIDE*sizeof(float)),g_slot_verts[si],GL_DYNAMIC_DRAW);
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, slot_ibo[si]);
                glBufferData(GL_ELEMENT_ARRAY_BUFFER,(GLsizeiptr)(g_slot_icount[si]*sizeof(uint16_t)),g_slot_idx[si],GL_DYNAMIC_DRAW);
                glEnableVertexAttribArray(0); glVertexAttribPointer(0,3,GL_FLOAT,GL_FALSE,GL_VERT_STRIDE*sizeof(float),(void*)0);
                glEnableVertexAttribArray(1); glVertexAttribPointer(1,3,GL_FLOAT,GL_FALSE,GL_VERT_STRIDE*sizeof(float),(void*)(3*sizeof(float)));
                glEnableVertexAttribArray(2); glVertexAttribPointer(2,2,GL_FLOAT,GL_FALSE,GL_VERT_STRIDE*sizeof(float),(void*)(6*sizeof(float)));
                glEnableVertexAttribArray(3); glVertexAttribPointer(3,3,GL_FLOAT,GL_FALSE,GL_VERT_STRIDE*sizeof(float),(void*)(8*sizeof(float)));
                glEnableVertexAttribArray(4); glVertexAttribPointer(4,4,GL_FLOAT,GL_FALSE,GL_VERT_STRIDE*sizeof(float),(void*)(11*sizeof(float)));
                glEnableVertexAttribArray(5); glVertexAttribPointer(5,4,GL_FLOAT,GL_FALSE,GL_VERT_STRIDE*sizeof(float),(void*)(15*sizeof(float)));
                glBindVertexArray(0);
                slot_idx_count[si] = (GLsizei)g_slot_icount[si];
            }
            g_slot_dirty[si] = 0;
            pthread_mutex_unlock(&g_gl_state_mutex);
        }
        if (g_gl_shader_dirty) {
            pthread_mutex_lock(&g_gl_state_mutex);
            const char *vs = g_gl_vert_src ? g_gl_vert_src : DEFAULT_VERT_GLSL;
            const char *fs = g_gl_frag_src ? g_gl_frag_src : DEFAULT_FRAG_GLSL;
            GLuint next = link_program(vs, fs);
            if (!next) next = link_program(DEFAULT_VERT_GLSL, FALLBACK_FRAG_GLSL);
            g_gl_shader_dirty = 0;
            pthread_mutex_unlock(&g_gl_state_mutex);
            if (next) {
                if (prog) glDeleteProgram(prog);
                prog = next;
            }
        }

        EGLint w = 0, h = 0;
        eglQuerySurface(display, surface, EGL_WIDTH, &w);
        eglQuerySurface(display, surface, EGL_HEIGHT, &h);
        if (w <= 0) w = 1;
        if (h <= 0) h = 1;
        glViewport(0, 0, w, h);

        float cx, cy, cz, rx, ry, rz, sc;
        int spin;
        pthread_mutex_lock(&g_gl_state_mutex);
        cx = g_gl_cam[0]; cy = g_gl_cam[1]; cz = g_gl_cam[2];
        rx = g_gl_rot[0]; ry = g_gl_rot[1]; rz = g_gl_rot[2];
        sc = g_gl_scale;
        spin = g_gl_auto_spin;
        pthread_mutex_unlock(&g_gl_state_mutex);
        if (spin) { ry += t * 0.8f; rx += sinf(t * 0.4f) * 0.25f; }

        glClearColor(g_gl_atmo[0] * 0.7f + 0.02f, g_gl_atmo[1] * 0.7f + 0.03f, g_gl_atmo[2] * 0.7f + 0.06f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

        if (prog) {
            float proj[16], view[16], model[16], vp[16], mvp[16];
            mat4_perspective(proj, g_gl_fov * 0.0174533f, (float)w / (float)h, 0.25f, 280.0f); /* 5.30 planet limb fits */
            mat4_look_at(view, cx, cy, cz, g_gl_look[0], g_gl_look[1], g_gl_look[2]);
            mat4_model(model, rx, ry, rz, sc);
            mat4_mul(vp, proj, view);
            mat4_mul(mvp, vp, model);

            glUseProgram(prog);
            /* Upload queued terrain texture on GL thread */
            static GLuint terrain_tex = 0;
            if (g_gl_tex_dirty) {
                pthread_mutex_lock(&g_gl_state_mutex);
                unsigned char *px = g_gl_tex_pending; int tw = g_gl_tex_w, th = g_gl_tex_h;
                g_gl_tex_pending = NULL; g_gl_tex_dirty = 0;
                pthread_mutex_unlock(&g_gl_state_mutex);
                if (px && tw > 0 && th > 0) {
                    if (!terrain_tex) glGenTextures(1, &terrain_tex);
                    glBindTexture(GL_TEXTURE_2D, terrain_tex);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
                    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, tw, th, 0, GL_RGBA, GL_UNSIGNED_BYTE, px);
                    glGenerateMipmap(GL_TEXTURE_2D);
                    __android_log_print(ANDROID_LOG_INFO, "GameLoaderGL", "terrain texture %dx%d uploaded", tw, th);
                }
                if (px) free(px);
            }
            if (terrain_tex) { glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, terrain_tex); }
            /* Uniform locations cached per program (was ~14 driver
               lookups every frame); refreshed only when prog changes. */
            static GLuint u_prog_cached = 0;
            static GLint u_tex, u_texOn, u_fog, u_water, u_gravity, u_aurora, u_depth, u_horizon, u_mvp, u_time, u_res, u_tint,
                         u_sky, u_atmo, u_ground, u_cam, u_kind, u_model,
                         u_imp_pos, u_imp_age, u_imp_on, u_bones, u_skinOn;
            if (u_prog_cached != prog) {
                u_prog_cached = prog;
                u_tex = glGetUniformLocation(prog, "u_tex");
                u_texOn = glGetUniformLocation(prog, "u_texOn");
                u_fog = glGetUniformLocation(prog, "u_fog");
                u_water = glGetUniformLocation(prog, "u_water");
                u_gravity = glGetUniformLocation(prog, "u_gravity");
                u_aurora = glGetUniformLocation(prog, "u_aurora");
                u_depth = glGetUniformLocation(prog, "u_depth");
                u_horizon = glGetUniformLocation(prog, "u_horizon");
                u_mvp = glGetUniformLocation(prog, "u_mvp");
                u_time = glGetUniformLocation(prog, "u_time");
                u_res = glGetUniformLocation(prog, "u_res");
                u_tint = glGetUniformLocation(prog, "u_tint");
                u_sky = glGetUniformLocation(prog, "u_sky");
                u_atmo = glGetUniformLocation(prog, "u_atmo");
                u_ground = glGetUniformLocation(prog, "u_ground");
                u_cam = glGetUniformLocation(prog, "u_cam");
                u_kind = glGetUniformLocation(prog, "u_kind");
                u_model = glGetUniformLocation(prog, "u_model");
                u_imp_pos = glGetUniformLocation(prog, "u_impact_pos");
                u_imp_age = glGetUniformLocation(prog, "u_impact_time");
                u_imp_on = glGetUniformLocation(prog, "u_impact_on");
                u_bones = glGetUniformLocation(prog, "u_bones[0]");
                u_skinOn = glGetUniformLocation(prog, "u_skinOn");
            }
            if (u_tex >= 0) glUniform1i(u_tex, 0);
            if (u_texOn >= 0) glUniform1f(u_texOn, terrain_tex ? 1.0f : 0.0f);
            if (u_fog >= 0) glUniform1f(u_fog, g_gl_fog);
            if (u_water >= 0) glUniform1f(u_water, g_gl_water);
            if (u_gravity >= 0) glUniform1f(u_gravity, g_gl_gravity);
            if (u_aurora >= 0) glUniform1f(u_aurora, g_gl_aurora);
            if (u_depth >= 0) glUniform1f(u_depth, g_gl_depth);
            if (u_horizon >= 0) glUniform1f(u_horizon, g_gl_horizon);
            float imp_x, imp_y, imp_z, imp_age;
            int inst_cnt;
            float *inst_local = NULL;
            pthread_mutex_lock(&g_gl_state_mutex);
            imp_x = g_gl_impact_pos[0]; imp_y = g_gl_impact_pos[1]; imp_z = g_gl_impact_pos[2];
            imp_age = g_gl_impact_age;
            if (g_gl_impact_age < 10.0f) g_gl_impact_age += dt; /* real dt, capped: no float drift */
            inst_cnt = g_gl_instance_count;
            if (inst_cnt > 0 && g_gl_instances) {
                if (inst_cnt > inst_buf_cap) {
                    float *nb = (float *)realloc(inst_buf, (size_t)inst_cnt * 8 * sizeof(float));
                    if (nb) { inst_buf = nb; inst_buf_cap = inst_cnt; }
                }
                if (inst_cnt <= inst_buf_cap) {
                    inst_local = inst_buf;
                    memcpy(inst_local, g_gl_instances, (size_t)inst_cnt * 8 * sizeof(float));
                } else inst_cnt = 0;
            }
            pthread_mutex_unlock(&g_gl_state_mutex);

            if (u_mvp >= 0) glUniformMatrix4fv(u_mvp, 1, GL_FALSE, mvp);
            if (u_time >= 0) glUniform1f(u_time, t);
            if (u_res >= 0) glUniform2f(u_res, (float)w, (float)h);
            if (u_imp_pos >= 0) glUniform3f(u_imp_pos, imp_x, imp_y, imp_z);
            if (u_imp_age >= 0) glUniform1f(u_imp_age, imp_age);

            pthread_mutex_lock(&g_gl_state_mutex);
            for (int si = 0; si < GL_MAX_SLOTS; si++)
                if (g_skin[si].has && g_skin[si].anim_speed != 0.0f)
                    g_skin[si].anim_time += dt * g_skin[si].anim_speed;
            pthread_mutex_unlock(&g_gl_state_mutex);
            if (u_skinOn >= 0) glUniform1f(u_skinOn, 0.0f);
            if (u_imp_on >= 0) glUniform1f(u_imp_on, 0.0f); /* sky/instances: no ripple */
            if (u_sky >= 0) glUniform1f(u_sky, 1.0f);
            if (u_atmo >= 0) glUniform3f(u_atmo, g_gl_atmo[0], g_gl_atmo[1], g_gl_atmo[2]);
            if (u_ground >= 0) glUniform3f(u_ground, g_gl_ground[0], g_gl_ground[1], g_gl_ground[2]);
            if (u_cam >= 0) glUniform3f(u_cam, cx, cy, cz);
            {
                float ident[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
                if (u_mvp >= 0) glUniformMatrix4fv(u_mvp, 1, GL_FALSE, ident);
                glDisable(GL_DEPTH_TEST);
                glBindVertexArray(sky_vao);
                glDrawArrays(GL_TRIANGLES, 0, 3);
                glEnable(GL_DEPTH_TEST);
                if (u_mvp >= 0) glUniformMatrix4fv(u_mvp, 1, GL_FALSE, mvp);
            }
            if (u_sky >= 0) glUniform1f(u_sky, 0.0f);
            if (u_kind >= 0) glUniform1f(u_kind, 0.0f);
            if (u_model >= 0) glUniformMatrix4fv(u_model, 1, GL_FALSE, model);
            if (u_tint >= 0) glUniform3f(u_tint, 0.34f, 0.40f, 0.48f); /* 5.30 steel, not white */
            if (u_imp_on >= 0) glUniform1f(u_imp_on, 1.0f); /* primary mesh only */
            upload_skin(0, u_bones, u_skinOn);
            glBindVertexArray(vao);
            glDrawElements(GL_TRIANGLES, active_idx_count, GL_UNSIGNED_SHORT, 0);
            if (u_imp_on >= 0) glUniform1f(u_imp_on, 0.0f);
            int last_tint_bucket = -999, last_kind = -999, bound_slot = 0, skin_slot = -2;
            for (int pass = 0; pass < 2; pass++) {
              if (pass == 1) { glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA); glDepthMask(GL_FALSE); }
            for (int ii = 0; ii < inst_cnt; ii++) {
                { float _t9 = inst_local[ii * 8 + 4]; int _cloud = (_t9 > 8.5f && _t9 < 9.5f); if ((pass == 0 && _cloud) || (pass == 1 && !_cloud)) continue; } /* 5.30 */
                float ix = inst_local[ii * 8 + 0];
                float iy = inst_local[ii * 8 + 1];
                float iz = inst_local[ii * 8 + 2];
                float is = inst_local[ii * 8 + 3];
                float tint = inst_local[ii * 8 + 4];
                float iyaw = inst_local[ii * 8 + 5];
                float ipitch = inst_local[ii * 8 + 6];
                /* Frustum cull fully-offscreen instances (radius generous:
                   normalized mesh ~1 unit x scale, plus margin). */
                if (!gl_sphere_visible(vp, ix, iy, iz, fabsf(is) * 3.0f + 0.5f)) {
                    cull_culled++; continue;
                }
                cull_drawn++;
                int tint_bucket = (int)(tint + 0.5f);
                if (u_tint >= 0 && tint_bucket != last_tint_bucket) {
                    last_tint_bucket = tint_bucket;
                    if (tint < 0.5f) glUniform3f(u_tint, 0.88f, 0.15f, 0.12f);
                    else if (tint < 1.5f) glUniform3f(u_tint, 0.10f, 0.65f, 0.85f);
                    else if (tint < 2.5f) glUniform3f(u_tint, 0.38f, 0.34f, 0.30f);
                    else if (tint < 3.5f) glUniform3f(u_tint, 0.65f, 0.95f, 1.10f);
                    else if (tint < 4.5f) glUniform3f(u_tint, 1.05f, 0.55f, 0.18f);
                    else if (tint < 5.5f) glUniform3f(u_tint, 0.08f, 0.40f, 0.16f);
                    else if (tint < 6.5f) glUniform3f(u_tint, 1.00f, 0.62f, 0.08f);
                    else if (tint < 7.5f) glUniform3f(u_tint, 0.25f, 0.75f, 1.00f);
                    else if (tint < 8.5f) glUniform3f(u_tint, 0.30f, 0.48f, 0.34f);
                    else if (tint < 9.5f) glUniform3f(u_tint, 0.62f, 0.66f, 0.72f); /* 9 cloud */
                    else glUniform3f(u_tint, 0.30f, 0.48f, 0.34f); /* 10 planet */
                }
                { int kind_i = tint > 9.5f ? 4 : tint > 8.5f ? 3 : tint > 7.5f && tint < 8.5f ? 1 : /* 5.30 planet4/cloud3/terrain1 */
                    ((tint > 2.5f && tint < 4.5f) || (tint > 6.5f && tint < 7.5f)) ? 2 : 0;
                  if (u_kind >= 0 && kind_i != last_kind) {
                      last_kind = kind_i; glUniform1f(u_kind, (float)kind_i); } }
                float imodel[16], imvp[16];
                if (iyaw > 900.0f) mat4_model(imodel, t * 1.3f + (float)ii, t * 0.9f + (float)ii * 0.7f, 0.0f, is);
                else mat4_model(imodel, ipitch, iyaw, 0.0f, is);
                imodel[12] = ix; imodel[13] = iy; imodel[14] = iz;
                mat4_mul(imvp, vp, imodel);
                if (u_model >= 0) glUniformMatrix4fv(u_model, 1, GL_FALSE, imodel);
                if (u_mvp >= 0) glUniformMatrix4fv(u_mvp, 1, GL_FALSE, imvp);
                int islot = (int)(inst_local[ii * 8 + 7] + 0.5f);
                int eff_slot = (islot > 0 && islot < GL_MAX_SLOTS && slot_vao[islot] && slot_idx_count[islot] > 0) ? islot : 0;
                if (eff_slot != skin_slot) { skin_slot = eff_slot; upload_skin(eff_slot, u_bones, u_skinOn); }
                if (islot > 0 && islot < GL_MAX_SLOTS && slot_vao[islot] && slot_idx_count[islot] > 0) {
                    if (bound_slot != islot) { glBindVertexArray(slot_vao[islot]); bound_slot = islot; }
                    glDrawElements(GL_TRIANGLES, slot_idx_count[islot], GL_UNSIGNED_SHORT, 0);
                } else {
                    if (bound_slot != 0) { glBindVertexArray(vao); bound_slot = 0; }
                    glDrawElements(GL_TRIANGLES, active_idx_count, GL_UNSIGNED_SHORT, 0);
                }
            }
              if (pass == 1) { glDepthMask(GL_TRUE); glDisable(GL_BLEND); }
            }
            glBindVertexArray(0);
            if (t - cull_log_t >= 5.0f) {
                cull_log_t = t;
                __android_log_print(ANDROID_LOG_INFO, "GameLoaderGL",
                    "instances drawn=%d culled=%d (5s window)", cull_drawn, cull_culled);
                cull_drawn = 0; cull_culled = 0;
            }
        }

        if (!eglSwapBuffers(display, surface)) {
            /* Surface lost (backgrounded/destroyed): stop instead of
               spinning forever while reporting "running". */
            g_gl_running = 0;
            break;
        }
        t += dt;
        int target_fps = g_gl_target_fps;
        if (target_fps > 0) {
            long budget_ns = 1000000000L / (long)target_fps;
            struct timespec frame_end;
            clock_gettime(CLOCK_MONOTONIC, &frame_end);
            long elapsed_ns = (frame_end.tv_sec - frame_start.tv_sec) * 1000000000L +
                              (frame_end.tv_nsec - frame_start.tv_nsec);
            long remain_ns = budget_ns - elapsed_ns;
            if (remain_ns > 0) {
                struct timespec sleep_ts = { remain_ns / 1000000000L, remain_ns % 1000000000L };
                nanosleep(&sleep_ts, NULL);
            }
        }
    }

    if (inst_buf) free(inst_buf);
    if (prog) glDeleteProgram(prog);
    if (vao) glDeleteVertexArrays(1, &vao);
    if (vbo) glDeleteBuffers(1, &vbo);
    if (ibo) glDeleteBuffers(1, &ibo);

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
    pthread_mutex_lock(&g_gl_lifecycle_mutex);
    if (g_gl_running && g_gl_thread_active) {
        pthread_mutex_unlock(&g_gl_lifecycle_mutex);
        return JNI_TRUE;
    }
    if (g_gl_thread_active) {
        /* Previous render thread exited on its own (EGL/surface failure):
           join it before starting another so handles never leak/overwrite. */
        pthread_join(g_gl_thread, NULL);
        g_gl_thread_active = 0;
    }
    pthread_mutex_lock(&g_win_mutex);
    int have_window = g_native_window != NULL;
    pthread_mutex_unlock(&g_win_mutex);
    if (!have_window) {
        pthread_mutex_unlock(&g_gl_lifecycle_mutex);
        return JNI_FALSE;
    }
    g_gl_running = 1;
    if (pthread_create(&g_gl_thread, NULL, gl_render_thread, NULL) == 0) {
        g_gl_thread_active = 1;
        pthread_mutex_unlock(&g_gl_lifecycle_mutex);
        return JNI_TRUE;
    }
    g_gl_running = 0;
    pthread_mutex_unlock(&g_gl_lifecycle_mutex);
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeStopGlLoop(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    /* Held across join: the render thread never takes this mutex, and
       start/stop callers serialize instead of double-joining. */
    pthread_mutex_lock(&g_gl_lifecycle_mutex);
    g_gl_running = 0;
    if (g_gl_thread_active) {
        pthread_join(g_gl_thread, NULL);
        g_gl_thread_active = 0;
    }
    pthread_mutex_unlock(&g_gl_lifecycle_mutex);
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

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlShader(
    JNIEnv *env, jobject thiz, jstring jvert, jstring jfrag
) {
    (void)thiz;
    const char *v = jvert ? (*env)->GetStringUTFChars(env, jvert, NULL) : NULL;
    const char *f = jfrag ? (*env)->GetStringUTFChars(env, jfrag, NULL) : NULL;
    pthread_mutex_lock(&g_gl_state_mutex);
    if (g_gl_vert_src) { free(g_gl_vert_src); g_gl_vert_src = NULL; }
    if (g_gl_frag_src) { free(g_gl_frag_src); g_gl_frag_src = NULL; }
    if (v && v[0]) g_gl_vert_src = strdup(v);
    if (f && f[0]) g_gl_frag_src = strdup(f);
    g_gl_shader_dirty = 1;
    pthread_mutex_unlock(&g_gl_state_mutex);
    if (jvert && v) (*env)->ReleaseStringUTFChars(env, jvert, v);
    if (jfrag && f) (*env)->ReleaseStringUTFChars(env, jfrag, f);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlState(
    JNIEnv *env, jobject thiz,
    jfloat camX, jfloat camY, jfloat camZ,
    jfloat rotX, jfloat rotY, jfloat rotZ,
    jfloat scale, jboolean autoSpin, jfloat lookX, jfloat lookY, jfloat lookZ, jfloat fov
) {
    (void)env; (void)thiz;
    /* NaN/Inf guards: a bad camera value must never blank the scene. */
    if (!isfinite(camX)) camX = 0.0f; if (!isfinite(camY)) camY = 0.0f;
    if (!isfinite(camZ)) camZ = 4.0f;
    if (!isfinite(rotX)) rotX = 0.4f; if (!isfinite(rotY)) rotY = 0.0f;
    if (!isfinite(rotZ)) rotZ = 0.0f;
    if (!isfinite(lookX)) lookX = 0.0f; if (!isfinite(lookY)) lookY = -0.4f;
    if (!isfinite(lookZ)) lookZ = -6.0f;
    if (!isfinite(scale) || scale <= 0.01f) scale = 1.0f;
    pthread_mutex_lock(&g_gl_state_mutex);
    g_gl_cam[0] = camX; g_gl_cam[1] = camY; g_gl_cam[2] = camZ;
    g_gl_rot[0] = rotX; g_gl_rot[1] = rotY; g_gl_rot[2] = rotZ;
    g_gl_scale = scale;
    g_gl_auto_spin = autoSpin ? 1 : 0;
    g_gl_look[0] = lookX; g_gl_look[1] = lookY; g_gl_look[2] = lookZ;
    g_gl_fov = isfinite(fov) ? (fov < 40.0f ? 40.0f : (fov > 90.0f ? 90.0f : fov)) : 62.0f;
    pthread_mutex_unlock(&g_gl_state_mutex);
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlAtmo(
    JNIEnv *env, jobject thiz, jfloat r, jfloat g, jfloat b,
    jfloat gr, jfloat gg, jfloat gb, jfloat fog, jfloat water, jfloat gravity, jfloat aurora, jfloat depth, jfloat horizon
) {
    (void)env; (void)thiz;
    pthread_mutex_lock(&g_gl_state_mutex);
    if (isfinite(r)) g_gl_atmo[0] = r; if (isfinite(g)) g_gl_atmo[1] = g;
    if (isfinite(b)) g_gl_atmo[2] = b;
    if (isfinite(gr)) g_gl_ground[0] = gr; if (isfinite(gg)) g_gl_ground[1] = gg;
    if (isfinite(gb)) g_gl_ground[2] = gb;
    if (isfinite(fog)) g_gl_fog = fog < 0.002f ? 0.002f : (fog > 0.08f ? 0.08f : fog);
    if (isfinite(water)) g_gl_water = water < 0.0f ? 0.0f : (water > 1.0f ? 1.0f : water);
    if (isfinite(gravity)) g_gl_gravity = gravity < 0.2f ? 0.2f : (gravity > 3.0f ? 3.0f : gravity);
    if (isfinite(aurora)) g_gl_aurora = aurora < 0.0f ? 0.0f : (aurora > 1.0f ? 1.0f : aurora);
    if (isfinite(depth)) g_gl_depth = depth < 0.0f ? 0.0f : (depth > 1.0f ? 1.0f : depth);
    if (isfinite(horizon)) g_gl_horizon = horizon < 0.05f ? 0.05f : (horizon > 0.95f ? 0.95f : horizon);
    pthread_mutex_unlock(&g_gl_state_mutex);
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlTexture(
    JNIEnv *env, jobject thiz, jbyteArray jpx, jint w, jint h
) {
    (void)thiz;
    if (!jpx || w <= 0 || h <= 0 || w > 4096 || h > 4096) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, jpx);
    if (len < (jsize)w * h * 4) return JNI_FALSE;
    unsigned char *px = (unsigned char *)malloc((size_t)w * h * 4);
    if (!px) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, jpx, 0, w * h * 4, (jbyte *)px);
    pthread_mutex_lock(&g_gl_state_mutex);
    if (g_gl_tex_pending) free(g_gl_tex_pending);
    g_gl_tex_pending = px; g_gl_tex_w = w; g_gl_tex_h = h; g_gl_tex_dirty = 1;
    pthread_mutex_unlock(&g_gl_state_mutex);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeLoadGlMesh(
    JNIEnv *env, jobject thiz, jstring jpath
) {
    (void)thiz;
    if (!jpath) return JNI_FALSE;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    FILE *fp = fopen(path, "rb");
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (!fp) return JNI_FALSE;

    uint32_t hdr[3] = {0, 0, 0};
    if (fread(hdr, sizeof(uint32_t), 3, fp) != 3 || hdr[0] != 0x46546C67U || hdr[1] != 2) {
        fclose(fp);
        return JNI_FALSE;
    }

    char *json_buf = NULL;
    uint32_t json_len = 0;
    uint8_t *bin_buf = NULL;
    uint32_t bin_len = 0;

    while (!feof(fp)) {
        uint32_t ch[2] = {0, 0};
        if (fread(ch, sizeof(uint32_t), 2, fp) != 2) break;
        uint32_t clen = ch[0], ctype = ch[1];
        if (clen == 0 || clen > 16U * 1024U * 1024U) break;
        if (ctype == 0x4E4F534AU) { /* JSON */
            free(json_buf); json_buf = (char *)malloc(clen + 1);
            if (!json_buf || fread(json_buf, 1, clen, fp) != clen) { free(json_buf); json_buf = NULL; break; }
            json_buf[clen] = '\0';
            json_len = clen;
        } else if (ctype == 0x004E4942U) { /* BIN */
            free(bin_buf); bin_buf = (uint8_t *)malloc(clen);
            if (!bin_buf || fread(bin_buf, 1, clen, fp) != clen) { free(bin_buf); bin_buf = NULL; break; }
            bin_len = clen;
        } else {
            if (fseek(fp, (long)clen, SEEK_CUR) != 0) break;
        }
    }
    fclose(fp);

    if (!json_buf || !bin_buf || json_len == 0 || bin_len == 0) {
        free(json_buf); free(bin_buf);
        return JNI_FALSE;
    }

    /* Native-first GLB loader (core: glb_parse_mesh above). */
    float *verts = NULL; uint16_t *indices = NULL;
    size_t vcount = 0, icount = 0;
    GlSkin skin; memset(&skin, 0, sizeof(skin));
    int parsed = glb_parse_mesh(json_buf, bin_buf, bin_len,
                                &verts, &vcount, &indices, &icount, &skin);
    free(json_buf);
    free(bin_buf);
    if (!parsed) { gl_skin_free(&skin); return JNI_FALSE; }
    int pos_cnt = (int)vcount, idx_cnt = (int)icount;

    pthread_mutex_lock(&g_gl_state_mutex);
    int slot = g_gl_pending_slot;
    gl_skin_free(&g_skin[slot]);
    g_skin[slot] = skin;
    if (slot == 0) {
        if (g_gl_mesh_verts) free(g_gl_mesh_verts);
        if (g_gl_mesh_idx) free(g_gl_mesh_idx);
        g_gl_mesh_verts = verts;
        g_gl_mesh_vert_count = (size_t)pos_cnt;
        g_gl_mesh_idx = indices;
        g_gl_mesh_idx_count = (size_t)idx_cnt;
        g_gl_mesh_dirty = 1;
    }
    if (slot > 0 && slot < GL_MAX_SLOTS) {
        if (g_slot_verts[slot]) free(g_slot_verts[slot]);
        if (g_slot_idx[slot]) free(g_slot_idx[slot]);
        size_t vb = (size_t)pos_cnt * GL_VERT_STRIDE * sizeof(float), ib = (size_t)idx_cnt * sizeof(uint16_t);
        g_slot_verts[slot] = (float *)malloc(vb); g_slot_idx[slot] = (uint16_t *)malloc(ib);
        if (g_slot_verts[slot] && g_slot_idx[slot]) {
            memcpy(g_slot_verts[slot], verts, vb); memcpy(g_slot_idx[slot], indices, ib);
            g_slot_vcount[slot] = (size_t)pos_cnt; g_slot_icount[slot] = (size_t)idx_cnt;
            g_slot_dirty[slot] = 1;
        }
        free(verts); free(indices);
    }
    pthread_mutex_unlock(&g_gl_state_mutex);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeLoadGlMeshSlot(
    JNIEnv *env, jobject thiz, jstring jpath, jint slot
) {
    pthread_mutex_lock(&g_gl_state_mutex);
    g_gl_pending_slot = (slot > 0 && slot < GL_MAX_SLOTS) ? slot : 0;
    pthread_mutex_unlock(&g_gl_state_mutex);
    jboolean ok = Java_com_cancode_gameloader_MainActivity_nativeLoadGlMesh(env, thiz, jpath);
    pthread_mutex_lock(&g_gl_state_mutex); g_gl_pending_slot = 0; pthread_mutex_unlock(&g_gl_state_mutex);
    return ok;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlTerrain(
    JNIEnv *env, jobject thiz, jfloatArray jheights, jint grid, jfloat extent, jint slot
) {
    (void)thiz;
    if (!jheights || grid < 2 || grid > 64 || slot <= 0 || slot >= GL_MAX_SLOTS) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, jheights);
    if (len < grid * grid) return JNI_FALSE;
    float *h = (float *)malloc((size_t)grid * grid * sizeof(float));
    if (!h) return JNI_FALSE;
    (*env)->GetFloatArrayRegion(env, jheights, 0, grid * grid, h);
    size_t vc = (size_t)grid * grid, ic = (size_t)(grid - 1) * (grid - 1) * 6;
    float *verts = (float *)malloc(vc * GL_VERT_STRIDE * sizeof(float));
    uint16_t *idx = (uint16_t *)malloc(ic * sizeof(uint16_t));
    if (!verts || !idx) { free(h); free(verts); free(idx); return JNI_FALSE; }
    for (int z = 0; z < grid; z++) for (int x = 0; x < grid; x++) {
        float *v = verts + ((size_t)z * grid + x) * GL_VERT_STRIDE;
        v[0] = -extent + 2.0f * extent * x / (grid - 1);
        v[1] = h[z * grid + x];
        v[2] = -extent + 2.0f * extent * z / (grid - 1);
        float hx = h[z*grid + (x+1<grid?x+1:x)] - h[z*grid + (x>0?x-1:x)];
        float hz = h[(z+1<grid?z+1:z)*grid + x] - h[(z>0?z-1:z)*grid + x];
        float cell = 2.0f * extent / (grid - 1);
        float nx = -hx / cell, ny = 1.0f, nz = -hz / cell;
        float nl = sqrtf(nx*nx + ny*ny + nz*nz); if (nl < 1e-6f) nl = 1;
        v[3] = nx/nl; v[4] = ny/nl; v[5] = nz/nl;
        v[6] = 8.0f * x / (grid - 1); v[7] = 8.0f * z / (grid - 1);
        v[8] = v[9] = v[10] = -1.0f;
        v[11]=v[12]=v[13]=v[14]=0; v[15]=1; v[16]=v[17]=v[18]=0;
    }
    size_t k = 0;
    for (int z = 0; z < grid - 1; z++) for (int x = 0; x < grid - 1; x++) {
        uint16_t a = (uint16_t)(z*grid+x), b = (uint16_t)(a+1), c = (uint16_t)(a+grid), d = (uint16_t)(c+1);
        idx[k++]=a; idx[k++]=c; idx[k++]=b; idx[k++]=b; idx[k++]=c; idx[k++]=d;
    }
    free(h);
    pthread_mutex_lock(&g_gl_state_mutex);
    if (g_slot_verts[slot]) free(g_slot_verts[slot]);
    if (g_slot_idx[slot]) free(g_slot_idx[slot]);
    gl_skin_free(&g_skin[slot]);
    g_slot_verts[slot] = verts; g_slot_idx[slot] = idx;
    g_slot_vcount[slot] = vc; g_slot_icount[slot] = ic; g_slot_dirty[slot] = 1;
    pthread_mutex_unlock(&g_gl_state_mutex);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeDeformGlMesh(
    JNIEnv *env, jobject thiz,
    jfloat cx, jfloat cy, jfloat cz,
    jfloat radius, jfloat depth
) {
    (void)env; (void)thiz;
    if (radius <= 0.001f) return JNI_FALSE;
    pthread_mutex_lock(&g_gl_state_mutex);
    g_gl_impact_pos[0] = cx;
    g_gl_impact_pos[1] = cy;
    g_gl_impact_pos[2] = cz;
    g_gl_impact_age = 0.0f;

    if (!g_gl_mesh_verts || !g_gl_mesh_idx || g_gl_mesh_vert_count == 0 || g_gl_mesh_idx_count == 0) {
        pthread_mutex_unlock(&g_gl_state_mutex);
        return JNI_FALSE;
    }

    float rim_r = radius * 1.35f;
    for (size_t i = 0; i < g_gl_mesh_vert_count; i++) {
        float vx = g_gl_mesh_verts[i * GL_VERT_STRIDE + 0];
        float vy = g_gl_mesh_verts[i * GL_VERT_STRIDE + 1];
        float vz = g_gl_mesh_verts[i * GL_VERT_STRIDE + 2];
        float dx = vx - cx;
        float dz = vz - cz;
        float d = sqrtf(dx * dx + dz * dz);
        if (d < radius) {
            float u = 1.0f - (d / radius);
            g_gl_mesh_verts[i * GL_VERT_STRIDE + 1] = vy - depth * u * u;
        } else if (d < rim_r) {
            float u = 1.0f - fabsf(d - (radius + rim_r) * 0.5f) / ((rim_r - radius) * 0.5f);
            if (u > 0.0f) g_gl_mesh_verts[i * GL_VERT_STRIDE + 1] = vy + (depth * 0.28f) * u;
        }
        g_gl_mesh_verts[i * GL_VERT_STRIDE + 3] = 0.0f;
        g_gl_mesh_verts[i * GL_VERT_STRIDE + 4] = 0.0f;
        g_gl_mesh_verts[i * GL_VERT_STRIDE + 5] = 0.0f;
    }

    for (size_t i = 0; i + 2 < g_gl_mesh_idx_count; i += 3) {
        uint16_t i0 = g_gl_mesh_idx[i], i1 = g_gl_mesh_idx[i + 1], i2 = g_gl_mesh_idx[i + 2];
        if (i0 >= g_gl_mesh_vert_count || i1 >= g_gl_mesh_vert_count || i2 >= g_gl_mesh_vert_count) continue;
        float ax = g_gl_mesh_verts[i1*GL_VERT_STRIDE+0] - g_gl_mesh_verts[i0*GL_VERT_STRIDE+0];
        float ay = g_gl_mesh_verts[i1*GL_VERT_STRIDE+1] - g_gl_mesh_verts[i0*GL_VERT_STRIDE+1];
        float az = g_gl_mesh_verts[i1*GL_VERT_STRIDE+2] - g_gl_mesh_verts[i0*GL_VERT_STRIDE+2];
        float bx = g_gl_mesh_verts[i2*GL_VERT_STRIDE+0] - g_gl_mesh_verts[i0*GL_VERT_STRIDE+0];
        float by = g_gl_mesh_verts[i2*GL_VERT_STRIDE+1] - g_gl_mesh_verts[i0*GL_VERT_STRIDE+1];
        float bz = g_gl_mesh_verts[i2*GL_VERT_STRIDE+2] - g_gl_mesh_verts[i0*GL_VERT_STRIDE+2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        g_gl_mesh_verts[i0*GL_VERT_STRIDE+3] += nx; g_gl_mesh_verts[i0*GL_VERT_STRIDE+4] += ny; g_gl_mesh_verts[i0*GL_VERT_STRIDE+5] += nz;
        g_gl_mesh_verts[i1*GL_VERT_STRIDE+3] += nx; g_gl_mesh_verts[i1*GL_VERT_STRIDE+4] += ny; g_gl_mesh_verts[i1*GL_VERT_STRIDE+5] += nz;
        g_gl_mesh_verts[i2*GL_VERT_STRIDE+3] += nx; g_gl_mesh_verts[i2*GL_VERT_STRIDE+4] += ny; g_gl_mesh_verts[i2*GL_VERT_STRIDE+5] += nz;
    }

    g_gl_mesh_dirty = 1;
    pthread_mutex_unlock(&g_gl_state_mutex);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlInstances(
    JNIEnv *env, jobject thiz, jfloatArray jdata
) {
    (void)thiz;
    pthread_mutex_lock(&g_gl_state_mutex);
    if (!jdata) {
        g_gl_instance_count = 0;
        pthread_mutex_unlock(&g_gl_state_mutex);
        return JNI_TRUE;
    }
    jsize len = (*env)->GetArrayLength(env, jdata);
    int cnt = len / 8;
    if (cnt > g_gl_instance_cap) {
        int new_cap = (cnt < 64) ? 64 : cnt;
        float *nbuf = (float *)realloc(g_gl_instances, (size_t)new_cap * 8 * sizeof(float));
        if (!nbuf) {
            pthread_mutex_unlock(&g_gl_state_mutex);
            return JNI_FALSE;
        }
        g_gl_instances = nbuf;
        g_gl_instance_cap = new_cap;
    }
    if (cnt > 0) {
        (*env)->GetFloatArrayRegion(env, jdata, 0, cnt * 8, g_gl_instances);
        for (int i = 0; i < cnt * 8; i++)
            if (!isfinite(g_gl_instances[i])) g_gl_instances[i] = (i % 8 == 3) ? 0.3f : 0.0f;
    }
    g_gl_instance_count = cnt;
    pthread_mutex_unlock(&g_gl_state_mutex);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlTargetFps(
    JNIEnv *env, jobject thiz, jint fps
) {
    (void)env; (void)thiz;
    if (fps < 0) fps = 0;
    if (fps > 240) fps = 240;
    g_gl_target_fps = fps;
}

/* 5.31 skeletal animation control: clip index, time (s, looped),
   speed multiplier (0 = paused/scrub). Returns false if slot unrigged. */
JNIEXPORT jboolean JNICALL
Java_com_cancode_gameloader_MainActivity_nativeSetGlAnim(
    JNIEnv *env, jobject thiz, jint slot, jint clip, jfloat time, jfloat speed
) {
    (void)env; (void)thiz;
    if (slot < 0 || slot >= GL_MAX_SLOTS) return JNI_FALSE;
    pthread_mutex_lock(&g_gl_state_mutex);
    GlSkin *sk = &g_skin[slot];
    if (!sk->has) { pthread_mutex_unlock(&g_gl_state_mutex); return JNI_FALSE; }
    if (clip >= 0) sk->anim_clip = sk->clips > 0 ? (clip % sk->clips) : 0;
    if (isfinite(time) && time >= 0.0f) sk->anim_time = time;
    if (isfinite(speed)) sk->anim_speed = speed < -4.0f ? -4.0f : (speed > 4.0f ? 4.0f : speed);
    pthread_mutex_unlock(&g_gl_state_mutex);
    return JNI_TRUE;
}
