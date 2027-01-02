/* chaya-listen: what Chaya for Windows runs to make subtitles with Cohere Transcribe (core::speech::whisper), on
 * transcribe.cpp. It reads a 16 kHz mono 16-bit WAV and a model, and writes what was said, each word with its times,
 * as the JSON whisper-cli writes with -ojf, so Chaya reads both the same way; and like whisper-cli it says how far it
 * has got ("progress = 42%"), and that it uses the graphics card ("using Vulkan0 backend").
 *
 *   chaya-listen -m MODEL.gguf -f SOUND.wav -l en|auto -t THREADS -of OUT      # writes OUT.json
 *
 * The sound is heard a piece at a time, each of 20 to 30 seconds and cut at its quietest moment: that is what says how
 * far it has got, and a long video never has to be in memory whole. A piece the model got stuck on (it says one thing
 * over and over until it runs out of room) is heard again in halves, which gets most of them through.
 *
 * Built by desktop/engine/build_listen.sh.
 */
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "transcribe.h"

#define RATE 16000
#define SHORTEST (20 * RATE)
#define LONGEST (30 * RATE)
/* The stretch whose loudness is compared when looking for the quietest place to cut. */
#define QUIET (RATE / 5)
/* A piece is not halved again below this. */
#define SMALLEST (4 * RATE)

static void said(transcribe_log_level level, const char *text, void *unused) {
    (void)unused;
    if (level == TRANSCRIBE_LOG_LEVEL_WARN || level == TRANSCRIBE_LOG_LEVEL_ERROR) fputs(text, stderr);
}

static uint32_t u32(const unsigned char *b) {
    return (uint32_t)b[0] | (uint32_t)b[1] << 8 | (uint32_t)b[2] << 16 | (uint32_t)b[3] << 24;
}

/* Opens the WAV at its first sample; how many samples it has goes in *count. NULL when it is not one. */
static FILE *open_wav(const char *path, int64_t *count) {
    FILE *file = fopen(path, "rb");
    unsigned char head[12], chunk[8];
    if (!file) return NULL;
    if (fread(head, 1, 12, file) != 12 || memcmp(head, "RIFF", 4) || memcmp(head + 8, "WAVE", 4)) goto no;
    while (fread(chunk, 1, 8, file) == 8) {
        uint32_t size = u32(chunk + 4);
        if (!memcmp(chunk, "data", 4)) {
            *count = size / 2;
            return file;
        }
        if (!memcmp(chunk, "fmt ", 4)) {
            unsigned char format[16];
            if (size < 16 || fread(format, 1, 16, file) != 16) goto no;
            /* PCM or its extensible form, one channel, 16 kHz, 16 bits. */
            bool pcm = (format[0] == 1 && format[1] == 0) || (format[0] == 0xFE && format[1] == 0xFF);
            if (!pcm || format[2] != 1 || u32(format + 4) != RATE || format[14] != 16) goto no;
            size -= 16;
        }
        if (fseek(file, (long)(size + (size & 1)), SEEK_CUR)) goto no;
    }
no:
    fclose(file);
    return NULL;
}

/* Where to cut `have` samples: the middle of the quietest QUIET between `from` and `to`. */
static int quietest(const float *sound, int from, int to) {
    double least = INFINITY;
    int cut = to;
    for (int at = from; at + QUIET <= to; at += QUIET / 2) {
        double sum = 0;
        for (int i = at; i < at + QUIET; i++) sum += (double)sound[i] * sound[i];
        if (sum < least) {
            least = sum;
            cut = at + QUIET / 2;
        }
    }
    return cut;
}

static void put_json(FILE *out, const char *text, size_t length) {
    for (size_t i = 0; i < length; i++) {
        unsigned char c = (unsigned char)text[i];
        if (c == '"' || c == '\\') fprintf(out, "\\%c", c);
        else if (c < 0x20) fprintf(out, "\\u%04x", c);
        else fputc(c, out);
    }
}

struct listener {
    struct transcribe_session *session;
    struct transcribe_run_params params;
    FILE *out;
    bool wrote;
};

/* Hears `count` samples, which start `offset` ms into the sound, and writes them as one segment. */
static bool hear(struct listener *me, const float *sound, int count, int64_t offset) {
    transcribe_status status = transcribe_run(me->session, sound, count, &me->params);
    bool stuck = status == TRANSCRIBE_ERR_OUTPUT_TRUNCATED || status == TRANSCRIBE_ERR_OUTPUT_REPETITION;
    if (stuck && count >= 2 * SMALLEST) {
        int cut = quietest(sound, count / 4, count - count / 4);
        return hear(me, sound, cut, offset) && hear(me, sound + cut, count - cut, offset + (int64_t)cut * 1000 / RATE);
    }
    if (status != TRANSCRIBE_OK && !stuck) {
        fprintf(stderr, "chaya-listen: %s\n", transcribe_status_string(status));
        return false;
    }
    /* Stuck even so: what it said cannot be told from the repeats, so nothing is written. */
    int words = stuck ? 0 : transcribe_n_words(me->session);
    if (words <= 0) return true;
    const char *text = transcribe_full_text(me->session);
    const char *at = text ? text : "";
    int64_t length = (int64_t)count * 1000 / RATE;
    fprintf(me->out, "%s\n{\"offsets\":{\"from\":%lld,\"to\":%lld},\"text\":\"", me->wrote ? "," : "",
            (long long)offset, (long long)(offset + length));
    put_json(me->out, at, strlen(at));
    fputs("\",\"tokens\":[", me->out);
    bool first = true;
    for (int i = 0; i < words; i++) {
        struct transcribe_word word;
        transcribe_word_init(&word);
        if (transcribe_get_word(me->session, i, &word) != TRANSCRIBE_OK || !word.text || !*word.text) continue;
        /* A word is given without the space before it. Where the text has one it is put back, which is how whisper.cpp
         * marks that a word starts; Chinese and Japanese have none. */
        const char *found = strstr(at, word.text);
        bool space = first || !found || (found > text && strchr(" \n\t", found[-1]));
        if (found) at = found + strlen(word.text);
        int64_t from = word.t0_ms < 0 ? 0 : word.t0_ms > length ? length : word.t0_ms;
        int64_t to = word.t1_ms < from ? from : word.t1_ms > length ? length : word.t1_ms;
        fprintf(me->out, "%s{\"text\":\"%s", first ? "" : ",", space ? " " : "");
        put_json(me->out, word.text, strlen(word.text));
        fprintf(me->out, "\",\"offsets\":{\"from\":%lld,\"to\":%lld},\"p\":1}", (long long)(offset + from),
                (long long)(offset + to));
        first = false;
    }
    fputs("]}", me->out);
    me->wrote = true;
    return true;
}

static bool hear_all(struct listener *me, FILE *wav, int64_t total) {
    static int16_t read[LONGEST];
    static float sound[LONGEST];
    int have = 0;
    int64_t done = 0;
    bool more = true;
    while (true) {
        while (more && have < LONGEST) {
            size_t got = fread(read, 2, (size_t)(LONGEST - have), wav);
            for (size_t i = 0; i < got; i++) sound[have + (int)i] = (float)read[i] / 32768.0f;
            have += (int)got;
            more = got > 0;
        }
        if (have == 0) return true;
        int cut = have < LONGEST ? have : quietest(sound, SHORTEST, LONGEST);
        if (!hear(me, sound, cut, done * 1000 / RATE)) return false;
        memmove(sound, sound + cut, (size_t)(have - cut) * sizeof *sound);
        have -= cut;
        done += cut;
        int64_t percent = total > 0 ? done * 100 / total : 0;
        printf("progress = %d%%\n", (int)(percent > 100 ? 100 : percent));
        fflush(stdout);
    }
}

int main(int argc, char **argv) {
    const char *model_path = NULL, *wav_path = NULL, *language = "auto", *to = NULL;
    int threads = 4;
    if (argc == 2 && !strcmp(argv[1], "--help")) {
        puts("chaya-listen -m MODEL.gguf -f SOUND.wav -l en|auto -t THREADS -of OUT");
        return 0;
    }
    for (int i = 1; i + 1 < argc; i += 2) {
        if (!strcmp(argv[i], "-m")) model_path = argv[i + 1];
        else if (!strcmp(argv[i], "-f")) wav_path = argv[i + 1];
        else if (!strcmp(argv[i], "-l")) language = argv[i + 1];
        else if (!strcmp(argv[i], "-t")) threads = atoi(argv[i + 1]);
        else if (!strcmp(argv[i], "-of")) to = argv[i + 1];
        else argc = 0;
    }
    if (argc % 2 == 0 || !model_path || !wav_path || !to) {
        fputs("chaya-listen: give -m, -f and -of; see --help\n", stderr);
        return 2;
    }
    transcribe_log_set(said, NULL);
    int64_t total = 0;
    FILE *wav = open_wav(wav_path, &total);
    if (!wav) {
        fputs("chaya-listen: not a 16 kHz mono 16-bit WAV\n", stderr);
        return 1;
    }
    struct transcribe_model_load_params loading;
    transcribe_model_load_params_init(&loading);
    struct transcribe_model *model = NULL;
    transcribe_status status = transcribe_model_load_file(model_path, &loading, &model);
    if (status != TRANSCRIBE_OK) {
        fprintf(stderr, "chaya-listen: the model would not load: %s\n", transcribe_status_string(status));
        return 1;
    }
    printf("chaya-listen: using %s backend\n", transcribe_model_backend(model));
    fflush(stdout);
    struct transcribe_session_params session;
    transcribe_session_params_init(&session);
    session.n_threads = threads;
    struct listener me = {0};
    status = transcribe_session_init(model, &session, &me.session);
    if (status != TRANSCRIBE_OK) {
        fprintf(stderr, "chaya-listen: %s\n", transcribe_status_string(status));
        return 1;
    }
    transcribe_run_params_init(&me.params);
    me.params.timestamps = TRANSCRIBE_TIMESTAMPS_WORD;
    bool detect = !strcmp(language, "auto");
    me.params.language = detect ? NULL : language;

    char *json = malloc(strlen(to) + 6);
    if (!json) return 1;
    sprintf(json, "%s.json", to);
    me.out = fopen(json, "wb");
    if (!me.out) {
        fputs("chaya-listen: cannot write its answer\n", stderr);
        return 1;
    }
    /* Which language it detected, the model does not say; Chaya tells from the words. */
    fputs("{\"result\":{\"language\":\"", me.out);
    if (!detect) put_json(me.out, language, strlen(language));
    fputs("\"},\"transcription\":[", me.out);
    bool heard = hear_all(&me, wav, total);
    fputs("\n]}\n", me.out);
    bool kept = fclose(me.out) == 0;
    if (!heard || !kept) remove(json);
    fclose(wav);
    free(json);
    transcribe_session_free(me.session);
    transcribe_model_free(model);
    return heard && kept ? 0 : 1;
}
