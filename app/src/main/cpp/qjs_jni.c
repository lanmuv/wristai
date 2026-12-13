/*
 * run_js 工具的 QuickJS 沙箱。
 * 每次调用新建独立 Runtime：无 std/os 模块（没有文件、网络、进程访问），
 * 用中断回调做超时熔断，用内存上限防止死循环分配撑爆手表内存。
 * 字符串一律以 UTF-8 字节数组进出 JNI，避开 JNI「修改版 UTF-8」对 emoji 的处理问题。
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "quickjs.h"

#define LOG_LIMIT (64 * 1024)

typedef struct {
    int64_t deadline_ms;
    int timed_out;
    char *log;
    size_t log_len;
    size_t log_cap;
    int log_truncated;
} RunState;

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int interrupt_cb(JSRuntime *rt, void *opaque) {
    RunState *s = (RunState *) opaque;
    if (now_ms() > s->deadline_ms) {
        s->timed_out = 1;
        return 1;
    }
    return 0;
}

static void log_append(RunState *s, const char *str, size_t len) {
    if (s->log_truncated) return;
    if (s->log_len + len + 1 > LOG_LIMIT) {
        len = (s->log_len + 1 < LOG_LIMIT) ? LOG_LIMIT - s->log_len - 1 : 0;
        s->log_truncated = 1;
    }
    if (len == 0) return;
    if (s->log_len + len + 1 > s->log_cap) {
        size_t cap = s->log_cap ? s->log_cap : 1024;
        while (cap < s->log_len + len + 1) cap *= 2;
        char *n = (char *) realloc(s->log, cap);
        if (!n) {
            s->log_truncated = 1;
            return;
        }
        s->log = n;
        s->log_cap = cap;
    }
    memcpy(s->log + s->log_len, str, len);
    s->log_len += len;
    s->log[s->log_len] = 0;
}

/* 把任意值转成便于阅读的字符串：对象/数组走 JSON，其它走 String() */
static JSValue value_to_text(JSContext *ctx, JSValueConst v) {
    if (JS_IsObject(v) && !JS_IsFunction(ctx, v)) {
        JSValue s = JS_JSONStringify(ctx, v, JS_UNDEFINED, JS_UNDEFINED);
        if (JS_IsException(s)) {
            JS_FreeValue(ctx, JS_GetException(ctx));
        } else if (JS_IsString(s)) {
            return s;
        } else {
            JS_FreeValue(ctx, s);
        }
    }
    JSValue s = JS_ToString(ctx, v);
    if (JS_IsException(s)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return JS_NewString(ctx, "[无法显示的值]");
    }
    return s;
}

static JSValue js_console_log(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    RunState *s = (RunState *) JS_GetContextOpaque(ctx);
    for (int i = 0; i < argc; i++) {
        if (i) log_append(s, " ", 1);
        JSValue str = value_to_text(ctx, argv[i]);
        size_t len = 0;
        const char *c = JS_ToCStringLen(ctx, &len, str);
        if (c) {
            log_append(s, c, len);
            JS_FreeCString(ctx, c);
        }
        JS_FreeValue(ctx, str);
    }
    log_append(s, "\n", 1);
    return JS_UNDEFINED;
}

static jbyteArray to_bytes(JNIEnv *env, const char *c, size_t len) {
    jbyteArray arr = (*env)->NewByteArray(env, (jsize) len);
    if (arr) (*env)->SetByteArrayRegion(env, arr, 0, (jsize) len, (const jbyte *) c);
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_wristai_agent_js_QuickJs_nativeEval(JNIEnv *env, jclass clazz, jbyteArray code,
                                             jint timeout_ms, jint mem_limit_mb) {
    jsize n = (*env)->GetArrayLength(env, code);
    char *src = (char *) malloc((size_t) n + 1);
    if (!src) {
        static const char oom[] = "{\"ok\":false,\"error\":\"内存不足\",\"logs\":\"\"}";
        return to_bytes(env, oom, sizeof(oom) - 1);
    }
    (*env)->GetByteArrayRegion(env, code, 0, n, (jbyte *) src);
    src[n] = 0;

    RunState st;
    memset(&st, 0, sizeof(st));
    st.deadline_ms = now_ms() + timeout_ms;

    static const char init_fail[] = "{\"ok\":false,\"error\":\"内存不足，JS 引擎无法启动\",\"logs\":\"\"}";
    JSRuntime *rt = JS_NewRuntime();
    if (!rt) {
        free(src);
        return to_bytes(env, init_fail, sizeof(init_fail) - 1);
    }
    JS_SetMemoryLimit(rt, (size_t) mem_limit_mb * 1024 * 1024);
    JS_SetMaxStackSize(rt, 256 * 1024);
    JS_SetInterruptHandler(rt, interrupt_cb, &st);
    JSContext *ctx = JS_NewContext(rt);
    if (!ctx) {
        // 内存紧张时创建上下文可能失败，直接解引用会让整个进程崩溃
        JS_FreeRuntime(rt);
        free(src);
        return to_bytes(env, init_fail, sizeof(init_fail) - 1);
    }
    JS_SetContextOpaque(ctx, &st);

    JSValue global = JS_GetGlobalObject(ctx);
    JSValue console = JS_NewObject(ctx);
    static const char *names[] = {"log", "info", "warn", "error", "debug"};
    for (int i = 0; i < 5; i++) {
        JS_SetPropertyStr(ctx, console, names[i], JS_NewCFunction(ctx, js_console_log, names[i], 1));
    }
    JS_SetPropertyStr(ctx, global, "console", console);
    JS_FreeValue(ctx, global);

    JSValue val = JS_Eval(ctx, src, (size_t) n, "<run_js>", JS_EVAL_TYPE_GLOBAL);
    int timed_out = st.timed_out;
    // 组装结果期间重新给一点时间，避免沿用已过期的超时
    st.deadline_ms = now_ms() + 1000;
    st.timed_out = 0;

    JSValue out = JS_NewObject(ctx);
    if (JS_IsException(val)) {
        JSValue exc = JS_GetException(ctx);
        JS_SetPropertyStr(ctx, out, "ok", JS_FALSE);
        if (timed_out) {
            JS_SetPropertyStr(ctx, out, "error", JS_NewString(ctx, "执行超时"));
        } else {
            JS_SetPropertyStr(ctx, out, "error", value_to_text(ctx, exc));
            if (JS_IsObject(exc)) {
                JSValue stack = JS_GetPropertyStr(ctx, exc, "stack");
                if (JS_IsString(stack)) JS_SetPropertyStr(ctx, out, "stack", stack);
                else JS_FreeValue(ctx, stack);
            }
        }
        JS_FreeValue(ctx, exc);
    } else {
        JS_SetPropertyStr(ctx, out, "ok", JS_TRUE);
        JS_SetPropertyStr(ctx, out, "result", value_to_text(ctx, val));
    }
    JS_SetPropertyStr(ctx, out, "logs", JS_NewStringLen(ctx, st.log ? st.log : "", st.log_len));
    if (st.log_truncated) JS_SetPropertyStr(ctx, out, "logsTruncated", JS_TRUE);
    JS_FreeValue(ctx, val);

    jbyteArray result = NULL;
    JSValue json = JS_JSONStringify(ctx, out, JS_UNDEFINED, JS_UNDEFINED);
    if (JS_IsException(json)) JS_FreeValue(ctx, JS_GetException(ctx));
    size_t len = 0;
    const char *c = JS_IsString(json) ? JS_ToCStringLen(ctx, &len, json) : NULL;
    if (c) {
        result = to_bytes(env, c, len);
        JS_FreeCString(ctx, c);
    } else {
        static const char fail[] = "{\"ok\":false,\"error\":\"结果序列化失败（可能超出内存上限）\",\"logs\":\"\"}";
        result = to_bytes(env, fail, sizeof(fail) - 1);
    }
    JS_FreeValue(ctx, json);
    JS_FreeValue(ctx, out);
    JS_FreeContext(ctx);
    JS_FreeRuntime(rt);
    free(src);
    free(st.log);
    return result;
}
