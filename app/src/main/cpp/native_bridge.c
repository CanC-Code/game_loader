#include <jni.h>
#include <string.h>
#include <stdio.h>

static long g_native_ticks = 0;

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
