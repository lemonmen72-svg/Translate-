/* JNI-обёртка над неизменённым С API TinyASR 10. Указатель живёт только внутри TinyRecognizer. */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "tinyasr.h"

#define API(name) Java_ru_translate_overlay_asr_tiny_TinyNative_##name

typedef struct {
    tinyasr_models *models;
    tinyasr_session *session;
} State;

static double now_seconds(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}

static void dispose(State *state) {
    if (state) {
        tinyasr_session_free(state->session);
        tinyasr_free(state->models);
        free(state);
    }
}

static void fail(JNIEnv *env, const char *why) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls) (*env)->ThrowNew(env, cls, why);
}

JNIEXPORT jlong JNICALL API(open)(JNIEnv *env, jobject self, jstring asr, jstring vad, jstring language) {
    (void)self;
    if (tinyasr_version() != 10) {
        fail(env, "Несовместимая версия библиотеки TinyASR");
        return 0;
    }
    State *state = calloc(1, sizeof(*state));
    if (!state) {
        fail(env, "Недостаточно памяти для TinyASR");
        return 0;
    }
    char err[512] = {0};
    const char *a = (*env)->GetStringUTFChars(env, asr, NULL);
    const char *v = a ? (*env)->GetStringUTFChars(env, vad, NULL) : NULL;
    if (a && v) state->models = tinyasr_load_file(a, v, err, sizeof(err));
    if (v) (*env)->ReleaseStringUTFChars(env, vad, v);
    if (a) (*env)->ReleaseStringUTFChars(env, asr, a);
    if (!state->models) {
        dispose(state);
        fail(env, "Не удалось открыть встроенные модели TinyASR");
        return 0;
    }
    // Один дополнительный поток для повторного прохода и экономный пересчёт черновиков.
    tinyasr_set_threads(state->models, 2);
    const char *lang = (*env)->GetStringUTFChars(env, language, NULL);
    if (lang) {
        state->session = tinyasr_session_new(state->models, lang, now_seconds, 4, 1, err, sizeof(err));
        (*env)->ReleaseStringUTFChars(env, language, lang);
    }
    if (!state->session) {
        dispose(state);
        fail(env, "Не удалось начать сеанс TinyASR");
        return 0;
    }
    return (jlong)(intptr_t)state;
}

JNIEXPORT jbyteArray JNICALL API(process)(JNIEnv *env, jobject self, jlong handle, jfloatArray audio) {
    (void)self;
    State *state = (State *)(intptr_t)handle;
    if (!state) {
        fail(env, "Сеанс TinyASR закрыт");
        return NULL;
    }
    const char *json;
    if (audio) {
        // Кадр захвата в приложении состоит из 512 отсчётов. Не держим Java-массив во время инференса.
        jfloat pcm[512];
        jsize n = (*env)->GetArrayLength(env, audio);
        if (n < 1 || n > 512) {
            fail(env, "Неверная длина кадра TinyASR");
            return NULL;
        }
        (*env)->GetFloatArrayRegion(env, audio, 0, n, pcm);
        if ((*env)->ExceptionCheck(env)) return NULL;
        json = tinyasr_session_push(state->session, pcm, (size_t)n);
    } else {
        json = tinyasr_session_finish(state->session);
    }
    if (!json) {
        fail(env, "TinyASR не вернул результат");
        return NULL;
    }
    if (!strcmp(json, "[]")) return NULL;
    // UTF-8 библиотеки отличается от Modified UTF-8 JNI. Передаём копию до следующего вызова.
    jsize n = (jsize)strlen(json);
    jbyteArray output = (*env)->NewByteArray(env, n);
    if (output) (*env)->SetByteArrayRegion(env, output, 0, n, (const jbyte *)json);
    return output;
}

JNIEXPORT void JNICALL API(close)(JNIEnv *env, jobject self, jlong handle) {
    (void)env; (void)self;
    dispose((State *)(intptr_t)handle);
}
