/*
 * TinyASR 的 JNI 桥（Telegram 开源，GPL-3.0）。
 *
 * 只做最薄的一层：把 Java 侧的 long 句柄映射成 tinyasr_models / tinyasr_session，
 * 把 C API 返回的 JSON 字符串原样交给 Java（解析在 Java 里用 org.json 做）。
 *
 * 为什么不用 sherpa-onnx 那套：TinyASR 是 Rust 库 + 自有 .tzf 模型格式，不是 ONNX，
 * 只能靠这层 JNI 接进来。模型是 int4 量化的，中文包 37MB 压缩、50MB 展开，
 * 比原来的中英混合 48MB 更小，而且 75 种语言都能覆盖。
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"

/* 一个 Java 对象背后的全部状态。线程安全：tinyasr 自己不是每对象线程安全的，
 * 我们这里也约定所有调用都从同一个后台线程进（Java 侧用单线程 Executor）。 */
typedef struct {
    tinyasr_models *m;
    tinyasr_session *s;
    char err[512];
} yhandle_t;

static yhandle_t *hd(jlong ptr) {
    return (yhandle_t *) (intptr_t) ptr;
}

/*
 * 单调时钟。这个必须传：传 NULL 时 tinyasr 只做事后整段解码，
 * push 永远只吐空 partial —— 实测（x86 上同一份代码）传 NULL 时
 * 全句只在 finish 时才出现，等于把「边说边出字」废掉了。
 */
static double now_s(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double) ts.tv_sec + (double) ts.tv_nsec / 1e9;
}

static void jstr_copy(JNIEnv *env, char *dst, size_t cap, jstring s) {
    if (s == NULL) {
        dst[0] = 0;
        return;
    }
    const char *c = (*env)->GetStringUTFChars(env, s, NULL);
    if (c == NULL) {
        dst[0] = 0;
        return;
    }
    strncpy(dst, c, cap - 1);
    dst[cap - 1] = 0;
    (*env)->ReleaseStringUTFChars(env, s, c);
}

JNIEXPORT jstring JNICALL
Java_org_yaonet_app_TinyAsr_version(JNIEnv *env, jclass cls) {
    char b[32];
    snprintf(b, sizeof b, "%u", (unsigned) tinyasr_version());
    return (*env)->NewStringUTF(env, b);
}

/* 建句柄并加载模型（.tzf 未压缩的路径 + silero_vad.onnx 路径）。失败时 err 里是原因。 */
JNIEXPORT jlong JNICALL
Java_org_yaonet_app_TinyAsr_open0(JNIEnv *env, jclass cls, jstring asr, jstring vad, jint threads) {
    yhandle_t *h = (yhandle_t *) calloc(1, sizeof(yhandle_t));
    if (h == NULL) return 0;

    char asrPath[1024], vadPath[1024];
    jstr_copy(env, asrPath, sizeof asrPath, asr);
    jstr_copy(env, vadPath, sizeof vadPath, vad);

    h->m = tinyasr_load_file(asrPath, vadPath[0] ? vadPath : NULL, h->err, sizeof h->err);
    if (h->m == NULL) return (jlong) (intptr_t) h;   /* 句柄仍然返回，err 里留着原因 */
    if (threads > 0) tinyasr_set_threads(h->m, (uint32_t) threads);
    return (jlong) (intptr_t) h;
}

JNIEXPORT jboolean JNICALL
Java_org_yaonet_app_TinyAsr_loaded(JNIEnv *env, jclass cls, jlong ptr) {
    yhandle_t *h = hd(ptr);
    return (h != NULL && h->m != NULL) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_org_yaonet_app_TinyAsr_lastErr(JNIEnv *env, jclass cls, jlong ptr) {
    yhandle_t *h = hd(ptr);
    if (h == NULL) return (*env)->NewStringUTF(env, "句柄已释放");
    return (*env)->NewStringUTF(env, h->err);
}

/* 这个模型文件里带的语言代码，逗号分隔（zh 包就是 "zh"）。 */
JNIEXPORT jstring JNICALL
Java_org_yaonet_app_TinyAsr_langs(JNIEnv *env, jclass cls, jlong ptr) {
    yhandle_t *h = hd(ptr);
    if (h == NULL || h->m == NULL) return (*env)->NewStringUTF(env, "");
    char b[512];
    b[0] = 0;
    uint32_t n = tinyasr_lang_count(h->m);
    for (uint32_t i = 0; i < n; i++) {
        const char *c = tinyasr_lang(h->m, i);
        if (c == NULL) continue;
        if (b[0]) strncat(b, ",", sizeof b - strlen(b) - 1);
        strncat(b, c, sizeof b - strlen(b) - 1);
    }
    return (*env)->NewStringUTF(env, b);
}

/* 段落切分模型（tinypar，可选）。没有它就只在句末断句。 */
JNIEXPORT jboolean JNICALL
Java_org_yaonet_app_TinyAsr_setPara0(JNIEnv *env, jclass cls, jlong ptr, jstring tpar) {
    yhandle_t *h = hd(ptr);
    if (h == NULL || h->m == NULL) return JNI_FALSE;
    char p[1024];
    jstr_copy(env, p, sizeof p, tpar);
    int ok = tinyasr_set_para_file(h->m, p, h->err, sizeof h->err);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_yaonet_app_TinyAsr_sessionStart0(JNIEnv *env, jclass cls, jlong ptr, jstring lang) {
    yhandle_t *h = hd(ptr);
    if (h == NULL || h->m == NULL) return JNI_FALSE;
    char code[64];
    jstr_copy(env, code, sizeof code, lang);
    if (h->s != NULL) {
        tinyasr_session_free(h->s);
        h->s = NULL;
    }
    h->s = tinyasr_session_new(h->m, code[0] ? code : NULL, now_s, 0, 0, h->err, sizeof h->err);
    return h->s != NULL ? JNI_TRUE : JNI_FALSE;
}

/* 喂一块 16k/mono/[-1,1] 的 PCM，返回 JSON 事件数组（可能为 NULL = 没有新东西）。 */
JNIEXPORT jstring JNICALL
Java_org_yaonet_app_TinyAsr_push(JNIEnv *env, jclass cls, jlong ptr, jfloatArray pcm, jint n) {
    yhandle_t *h = hd(ptr);
    if (h == NULL || h->s == NULL || pcm == NULL || n <= 0) return NULL;
    jfloat *buf = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (buf == NULL) return NULL;
    const char *ev = tinyasr_session_push(h->s, (const float *) buf, (size_t) n);
    jstring out = ev == NULL ? NULL : (*env)->NewStringUTF(env, ev);
    (*env)->ReleaseFloatArrayElements(env, pcm, buf, JNI_ABORT);
    return out;
}

JNIEXPORT jstring JNICALL
Java_org_yaonet_app_TinyAsr_finish0(JNIEnv *env, jclass cls, jlong ptr) {
    yhandle_t *h = hd(ptr);
    if (h == NULL || h->s == NULL) return NULL;
    const char *ev = tinyasr_session_finish(h->s);
    return ev == NULL ? NULL : (*env)->NewStringUTF(env, ev);
}

JNIEXPORT void JNICALL
Java_org_yaonet_app_TinyAsr_sessionStop0(JNIEnv *env, jclass cls, jlong ptr) {
    yhandle_t *h = hd(ptr);
    if (h == NULL) return;
    if (h->s != NULL) {
        tinyasr_session_free(h->s);
        h->s = NULL;
    }
}

JNIEXPORT void JNICALL
Java_org_yaonet_app_TinyAsr_close0(JNIEnv *env, jclass cls, jlong ptr) {
    yhandle_t *h = hd(ptr);
    if (h == NULL) return;
    if (h->s != NULL) {
        tinyasr_session_free(h->s);
        h->s = NULL;
    }
    if (h->m != NULL) {
        tinyasr_free(h->m);
        h->m = NULL;
    }
    free(h);
}
