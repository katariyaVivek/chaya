// TinyASR for Chaya's "Make subtitles": what Kotlin (speech/TinyAsr.kt) calls of its C API (include/tinyasr.h). A
// recording is fed a second at a time and what was heard so far is asked for in between, so Kotlin can say how far it
// is and stop it; nothing here calls back into Kotlin.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <android/log.h>

#include "tinyasr.h"

#define FN(name) Java_com_chaya_app_speech_TinyAsr_##name

static void say(const char *what, const char *why) {
    __android_log_print(ANDROID_LOG_WARN, "ChayaTinyAsr", "%s: %s", what, why);
}

// The models in two files (uncompressed), run on `threads` threads, or 0.
JNIEXPORT jlong JNICALL FN(loadNative)(JNIEnv *env, jclass cls, jstring asr, jstring vad, jint threads) {
    (void)cls;
    const char *asr_path = (*env)->GetStringUTFChars(env, asr, NULL);
    const char *vad_path = asr_path == NULL ? NULL : (*env)->GetStringUTFChars(env, vad, NULL);
    tinyasr_models *models = NULL;
    if (vad_path != NULL) {
        char err[256] = "";
        models = tinyasr_load_file(asr_path, vad_path, err, sizeof err);
        if (models == NULL) say("the model would not load", err);
        else tinyasr_set_threads(models, threads < 1 ? 1 : (uint32_t)threads);
        (*env)->ReleaseStringUTFChars(env, vad, vad_path);
    }
    if (asr_path != NULL) (*env)->ReleaseStringUTFChars(env, asr, asr_path);
    return (jlong)(intptr_t)models;
}

JNIEXPORT void JNICALL FN(freeNative)(JNIEnv *env, jclass cls, jlong models) {
    (void)env;
    (void)cls;
    tinyasr_free((tinyasr_models *)(intptr_t)models);
}

// A recording to listen to in `language`, one of the model's own codes, or 0. Freed before its models are.
JNIEXPORT jlong JNICALL FN(startNative)(JNIEnv *env, jclass cls, jlong models, jstring language) {
    (void)cls;
    const char *code = (*env)->GetStringUTFChars(env, language, NULL);
    if (code == NULL) return 0;
    char err[256] = "";
    tinyasr_file *file = tinyasr_file_new((tinyasr_models *)(intptr_t)models, code, 0, err, sizeof err);
    if (file == NULL) say("the language would not start", err);
    (*env)->ReleaseStringUTFChars(env, language, code);
    return (jlong)(intptr_t)file;
}

// The next `count` samples (16 kHz mono) from `from` on; false when they could not be read.
JNIEXPORT jboolean JNICALL FN(pushNative)(JNIEnv *env, jclass cls, jlong file, jfloatArray samples, jint from, jint count) {
    (void)cls;
    float *pcm = malloc(sizeof(float) * (size_t)(count > 0 ? count : 1));
    if (pcm == NULL) return JNI_FALSE;
    (*env)->GetFloatArrayRegion(env, samples, from, count, pcm);
    jboolean read = !(*env)->ExceptionCheck(env);
    if (read) tinyasr_file_push((tinyasr_file *)(intptr_t)file, pcm, (size_t)count);
    free(pcm);
    return read;
}

// No more samples come: what is left is heard.
JNIEXPORT void JNICALL FN(finishNative)(JNIEnv *env, jclass cls, jlong file) {
    (void)env;
    (void)cls;
    tinyasr_file_finish((tinyasr_file *)(intptr_t)file);
}

// The next piece heard, its words as JSON in UTF-8 (bytes: JNI's strings are not UTF-8), or null when it needs more
// samples or there are no more.
JNIEXPORT jbyteArray JNICALL FN(nextNative)(JNIEnv *env, jclass cls, jlong file) {
    (void)cls;
    const char *json = tinyasr_file_next((tinyasr_file *)(intptr_t)file);
    if (json == NULL) return NULL;
    jsize length = (jsize)strlen(json);
    jbyteArray bytes = (*env)->NewByteArray(env, length);
    if (bytes != NULL) (*env)->SetByteArrayRegion(env, bytes, 0, length, (const jbyte *)json);
    return bytes;
}

JNIEXPORT void JNICALL FN(endNative)(JNIEnv *env, jclass cls, jlong file) {
    (void)env;
    (void)cls;
    tinyasr_file_free((tinyasr_file *)(intptr_t)file);
}
