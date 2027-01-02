// The bridge between Transcriber.kt and transcribe.cpp: a model loaded from its file, and what it hears in a stretch of
// sound, each word with its times. Cutting the sound into stretches, and what to do with what was heard, is Kotlin's.
#include <android/log.h>
#include <jni.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "transcribe.h"

#define FN(name) Java_com_chaya_app_speech_Transcriber_##name

struct loaded {
    struct transcribe_model *model;
    struct transcribe_session *session;
};

static atomic_bool stopping;

static bool stop_asked(void *unused) {
    (void)unused;
    return atomic_load(&stopping);
}

static void said(transcribe_log_level level, const char *text, void *unused) {
    (void)unused;
    if (level == TRANSCRIBE_LOG_LEVEL_WARN || level == TRANSCRIBE_LOG_LEVEL_ERROR) {
        __android_log_print(ANDROID_LOG_WARN, "ChayaTranscribe", "%s", text);
    }
}

static void unload(struct loaded *me) {
    transcribe_session_free(me->session);
    transcribe_model_free(me->model);
    free(me);
}

JNIEXPORT jlong JNICALL FN(loadNative)(JNIEnv *env, jclass cls, jstring path, jint threads) {
    (void)cls;
    transcribe_log_set(said, NULL);
    struct loaded *me = calloc(1, sizeof *me);
    const char *file = me ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
    if (!file) {
        free(me);
        return 0;
    }
    struct transcribe_model_load_params loading;
    transcribe_model_load_params_init(&loading);
    loading.backend = TRANSCRIBE_BACKEND_CPU;
    transcribe_status status = transcribe_model_load_file(file, &loading, &me->model);
    (*env)->ReleaseStringUTFChars(env, path, file);
    if (status == TRANSCRIBE_OK) {
        struct transcribe_session_params session;
        transcribe_session_params_init(&session);
        session.n_threads = threads;
        status = transcribe_session_init(me->model, &session, &me->session);
    }
    if (status != TRANSCRIBE_OK) {
        __android_log_print(ANDROID_LOG_WARN, "ChayaTranscribe", "not loaded: %s", transcribe_status_string(status));
        unload(me);
        return 0;
    }
    transcribe_set_abort_callback(me->session, stop_asked, NULL);
    return (jlong)(intptr_t)me;
}

JNIEXPORT void JNICALL FN(freeNative)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    unload((struct loaded *)(intptr_t)handle);
}

JNIEXPORT void JNICALL FN(stopNative)(JNIEnv *env, jclass cls, jboolean stop) {
    (void)env;
    (void)cls;
    atomic_store(&stopping, stop);
}

// Text that grows as it is written to.
struct text {
    char *bytes;
    size_t length, room;
    bool failed;
};

static void put(struct text *to, const char *bytes, size_t length) {
    if (to->failed) return;
    if (to->length + length > to->room) {
        size_t room = (to->length + length) * 2 + 256;
        char *grown = realloc(to->bytes, room);
        if (!grown) {
            to->failed = true;
            return;
        }
        to->bytes = grown;
        to->room = room;
    }
    memcpy(to->bytes + to->length, bytes, length);
    to->length += length;
}

// A word's or the whole text, on one line: what parts one from the next (a tab, a new line) is written as a space.
static void put_text(struct text *to, const char *text) {
    for (const char *c = text; *c; c++) put(to, (unsigned char)*c < 0x20 ? " " : c, 1);
}

// What was said in `count` samples from `from`, as UTF-8 lines: "ok" or "stuck" (the model said one thing over and over
// until it ran out of room), the whole text, then "FROM TAB TO TAB WORD" for each word, in milliseconds from the
// stretch's start. Null when it failed or was stopped.
JNIEXPORT jbyteArray JNICALL FN(hearNative)(
    JNIEnv *env, jclass cls, jlong handle, jfloatArray samples, jint from, jint count, jstring language) {
    (void)cls;
    struct loaded *me = (struct loaded *)(intptr_t)handle;
    float *sound = malloc((size_t)count * sizeof *sound);
    if (!sound) return NULL;
    (*env)->GetFloatArrayRegion(env, samples, from, count, sound);
    const char *chosen = language ? (*env)->GetStringUTFChars(env, language, NULL) : NULL;
    struct transcribe_run_params params;
    transcribe_run_params_init(&params);
    params.timestamps = TRANSCRIBE_TIMESTAMPS_WORD;
    params.language = chosen;
    transcribe_status status = transcribe_run(me->session, sound, count, &params);
    if (chosen) (*env)->ReleaseStringUTFChars(env, language, chosen);
    free(sound);
    bool stuck = status == TRANSCRIBE_ERR_OUTPUT_TRUNCATED || status == TRANSCRIBE_ERR_OUTPUT_REPETITION;
    if (status != TRANSCRIBE_OK && !stuck) {
        __android_log_print(ANDROID_LOG_WARN, "ChayaTranscribe", "not heard: %s", transcribe_status_string(status));
        return NULL;
    }
    struct text out = {0};
    put(&out, stuck ? "stuck\n" : "ok\n", stuck ? 6 : 3);
    const char *whole = transcribe_full_text(me->session);
    put_text(&out, whole ? whole : "");
    int words = transcribe_n_words(me->session);
    for (int i = 0; i < words; i++) {
        struct transcribe_word word;
        transcribe_word_init(&word);
        if (transcribe_get_word(me->session, i, &word) != TRANSCRIBE_OK || !word.text || !*word.text) continue;
        char times[64];
        int length = snprintf(times, sizeof times, "\n%lld\t%lld\t", (long long)word.t0_ms, (long long)word.t1_ms);
        put(&out, times, (size_t)length);
        put_text(&out, word.text);
    }
    jbyteArray answer = out.failed ? NULL : (*env)->NewByteArray(env, (jsize)out.length);
    if (answer) (*env)->SetByteArrayRegion(env, answer, 0, (jsize)out.length, (const jbyte *)out.bytes);
    free(out.bytes);
    return answer;
}
