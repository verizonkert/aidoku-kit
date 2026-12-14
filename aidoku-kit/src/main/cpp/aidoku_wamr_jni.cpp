#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <cstdlib>
#include <ctime>
#include <vector>
#include <string>

#include "wasm_export.h"
#include "aidoku_html_lexbor.hpp"

#define LOG_TAG "AidokuWamr"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* g_jvm = nullptr;
bool g_runtime_initialized = false;

// Cached JNI method IDs (zero GetObjectClass / GetMethodID per host call)
jmethodID g_on_host_call_mid = nullptr;
jmethodID g_get_net_bytes_mid = nullptr;
jmethodID g_get_net_url_mid = nullptr;

struct WamrInstanceHandle {
    uint8_t* wasm_buf = nullptr;
    uint32_t wasm_buf_size = 0;
    wasm_module_t module = nullptr;
    wasm_module_inst_t inst = nullptr;
    wasm_exec_env_t exec_env = nullptr;
    jobject host_bridge_global = nullptr;
    aidoku_html::NativeHtmlStore html_store;
};

JNIEnv* get_jni_env() {
    if (!g_jvm) return nullptr;
    JNIEnv* env = nullptr;
    jint status = g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return nullptr;
        }
    }
    return env;
}

inline WamrInstanceHandle* get_handle(wasm_exec_env_t exec_env) {
    return reinterpret_cast<WamrInstanceHandle*>(wasm_runtime_get_user_data(exec_env));
}

inline const char* guest_ptr_to_native(WamrInstanceHandle* handle, int32_t guest_ptr, int32_t len) {
    if (!handle || guest_ptr <= 0 || len < 0) return nullptr;
    uint32_t u_ptr = static_cast<uint32_t>(guest_ptr);
    uint32_t u_len = static_cast<uint32_t>(len);
    if (!wasm_runtime_validate_app_addr(handle->inst, u_ptr, u_len)) return nullptr;
    return reinterpret_cast<const char*>(wasm_runtime_addr_app_to_native(handle->inst, u_ptr));
}

inline uint8_t* guest_ptr_to_native_mut(WamrInstanceHandle* handle, int32_t guest_ptr, int32_t len) {
    if (!handle || guest_ptr <= 0 || len < 0) return nullptr;
    uint32_t u_ptr = static_cast<uint32_t>(guest_ptr);
    uint32_t u_len = static_cast<uint32_t>(len);
    if (!wasm_runtime_validate_app_addr(handle->inst, u_ptr, u_len)) return nullptr;
    return reinterpret_cast<uint8_t*>(wasm_runtime_addr_app_to_native(handle->inst, u_ptr));
}

void ensure_bridge_methods_cached(JNIEnv* env, jobject bridge_obj) {
    if (g_on_host_call_mid) return;
    jclass cls = env->GetObjectClass(bridge_obj);
    g_on_host_call_mid = env->GetMethodID(cls, "onHostCall", "(Ljava/lang/String;Ljava/lang/String;[I)I");
    g_get_net_bytes_mid = env->GetMethodID(cls, "getNetResponseBytes", "(I)[B");
    g_get_net_url_mid = env->GetMethodID(cls, "getNetFinalUrl", "(I)Ljava/lang/String;");
    env->DeleteLocalRef(cls);
}

int32_t dispatch_host_i32(wasm_exec_env_t exec_env, const char* module_name, const char* func_name,
                          const int32_t* args, int32_t argc) {
    JNIEnv* env = get_jni_env();
    auto* handle = get_handle(exec_env);
    if (!env || !handle || !handle->host_bridge_global || !g_on_host_call_mid) return -1;

    jstring j_mod = env->NewStringUTF(module_name);
    jstring j_fn = env->NewStringUTF(func_name);
    jintArray j_args = env->NewIntArray(argc);
    if (argc > 0 && args != nullptr) {
        env->SetIntArrayRegion(j_args, 0, argc, reinterpret_cast<const jint*>(args));
    }

    jint result = env->CallIntMethod(handle->host_bridge_global, g_on_host_call_mid, j_mod, j_fn, j_args);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        result = -1;
    }

    env->DeleteLocalRef(j_mod);
    env->DeleteLocalRef(j_fn);
    env->DeleteLocalRef(j_args);
    return static_cast<int32_t>(result);
}

#define HOST_FN_1(mod, name) \
    static int32_t host_##mod##_##name(wasm_exec_env_t env, int32_t a0) { \
        int32_t args[1] = {a0}; \
        return dispatch_host_i32(env, #mod, #name, args, 1); \
    }

#define HOST_FN_2(mod, name) \
    static int32_t host_##mod##_##name(wasm_exec_env_t env, int32_t a0, int32_t a1) { \
        int32_t args[2] = {a0, a1}; \
        return dispatch_host_i32(env, #mod, #name, args, 2); \
    }

#define HOST_FN_3(mod, name) \
    static int32_t host_##mod##_##name(wasm_exec_env_t env, int32_t a0, int32_t a1, int32_t a2) { \
        int32_t args[3] = {a0, a1, a2}; \
        return dispatch_host_i32(env, #mod, #name, args, 3); \
    }

#define HOST_FN_4(mod, name) \
    static int32_t host_##mod##_##name(wasm_exec_env_t env, int32_t a0, int32_t a1, int32_t a2, int32_t a3) { \
        int32_t args[4] = {a0, a1, a2, a3}; \
        return dispatch_host_i32(env, #mod, #name, args, 4); \
    }

#define HOST_FN_5(mod, name) \
    static int32_t host_##mod##_##name(wasm_exec_env_t env, int32_t a0, int32_t a1, int32_t a2, int32_t a3, int32_t a4) { \
        int32_t args[5] = {a0, a1, a2, a3, a4}; \
        return dispatch_host_i32(env, #mod, #name, args, 5); \
    }

#define HOST_VOID_0(mod, name) \
    static void host_##mod##_##name(wasm_exec_env_t env) { \
        dispatch_host_i32(env, #mod, #name, nullptr, 0); \
    }

#define HOST_VOID_1(mod, name) \
    static void host_##mod##_##name(wasm_exec_env_t env, int32_t a0) { \
        int32_t args[1] = {a0}; \
        dispatch_host_i32(env, #mod, #name, args, 1); \
    }

#define HOST_VOID_2(mod, name) \
    static void host_##mod##_##name(wasm_exec_env_t env, int32_t a0, int32_t a1) { \
        int32_t args[2] = {a0, a1}; \
        dispatch_host_i32(env, #mod, #name, args, 2); \
    }

// env module
HOST_VOID_0(env, abort)
HOST_VOID_2(env, print)
HOST_VOID_1(env, sleep)
HOST_VOID_1(env, send_partial_result)

// std module (native Lexbor RIDs handled 100% in C++!)
static void host_std_destroy(wasm_exec_env_t env, int32_t rid) {
    if (aidoku_html::is_native_rid(rid)) {
        if (auto* h = get_handle(env)) h->html_store.destroy(rid);
        return;
    }
    int32_t args[1] = {rid};
    dispatch_host_i32(env, "std", "destroy", args, 1);
}

static int32_t host_std_buffer_len(wasm_exec_env_t env, int32_t rid) {
    if (aidoku_html::is_native_rid(rid)) {
        auto* h = get_handle(env);
        return h ? h->html_store.buffer_len(rid) : -1;
    }
    int32_t args[1] = {rid};
    return dispatch_host_i32(env, "std", "buffer_len", args, 1);
}

static int32_t host_std_read_buffer(wasm_exec_env_t env, int32_t rid, int32_t ptr, int32_t len) {
    if (aidoku_html::is_native_rid(rid)) {
        auto* h = get_handle(env);
        uint8_t* dst = guest_ptr_to_native_mut(h, ptr, len);
        if (!h || (!dst && len > 0)) return -3;
        return h->html_store.read_buffer(rid, dst, static_cast<size_t>(len));
    }
    int32_t args[3] = {rid, ptr, len};
    return dispatch_host_i32(env, "std", "read_buffer", args, 3);
}

static double host_std_current_date(wasm_exec_env_t) {
    return static_cast<double>(std::time(nullptr));
}

static int64_t host_std_utc_offset(wasm_exec_env_t) {
    return 0;
}

static double host_std_parse_date(
    wasm_exec_env_t env,
    int32_t str_ptr, int32_t str_len,
    int32_t fmt_ptr, int32_t fmt_len,
    int32_t loc_ptr, int32_t loc_len,
    int32_t tz_ptr, int32_t tz_len
) {
    int32_t args[8] = {str_ptr, str_len, fmt_ptr, fmt_len, loc_ptr, loc_len, tz_ptr, tz_len};
    int32_t sec = dispatch_host_i32(env, "std", "parse_date", args, 8);
    return static_cast<double>(sec);
}

// net module
HOST_FN_1(net, init)
HOST_FN_1(net, send)
HOST_FN_2(net, send_all)
HOST_FN_3(net, set_url)
HOST_FN_5(net, set_header)
HOST_FN_3(net, set_body)
static int32_t host_net_set_timeout(wasm_exec_env_t env, int32_t rid, double timeout) {
    int32_t args[2] = {rid, static_cast<int32_t>(timeout)};
    return dispatch_host_i32(env, "net", "set_timeout", args, 2);
}
HOST_FN_1(net, data_len)
HOST_FN_3(net, read_data)
HOST_FN_1(net, get_image)
HOST_FN_1(net, get_status_code)
HOST_FN_3(net, get_header)
HOST_FN_1(net, get_url)
static void host_net_set_rate_limit(wasm_exec_env_t, int32_t, int32_t, int32_t) {}

// net.html: pulls response bytes once from Kotlin and parses with native C++ Lexbor
static int32_t host_net_html(wasm_exec_env_t env, int32_t rid) {
    JNIEnv* jenv = get_jni_env();
    auto* handle = get_handle(env);
    if (!jenv || !handle || !handle->host_bridge_global || !g_get_net_bytes_mid || !g_get_net_url_mid) {
        return -1;
    }

    auto j_bytes = static_cast<jbyteArray>(
        jenv->CallObjectMethod(handle->host_bridge_global, g_get_net_bytes_mid, static_cast<jint>(rid))
    );
    if (!j_bytes) return -5;

    auto j_url = static_cast<jstring>(
        jenv->CallObjectMethod(handle->host_bridge_global, g_get_net_url_mid, static_cast<jint>(rid))
    );

    jsize len = jenv->GetArrayLength(j_bytes);
    jbyte* raw = jenv->GetByteArrayElements(j_bytes, nullptr);
    const char* url_chars = j_url ? jenv->GetStringUTFChars(j_url, nullptr) : nullptr;
    size_t url_len = url_chars ? std::strlen(url_chars) : 0;

    int32_t doc_rid = handle->html_store.parse(
        reinterpret_cast<const char*>(raw),
        static_cast<size_t>(len),
        url_chars,
        url_len
    );

    if (url_chars) jenv->ReleaseStringUTFChars(j_url, url_chars);
    if (j_url) jenv->DeleteLocalRef(j_url);
    jenv->ReleaseByteArrayElements(j_bytes, raw, JNI_ABORT);
    jenv->DeleteLocalRef(j_bytes);
    return doc_rid;
}

// html module (100% native C++ Lexbor — zero JNI!)
static int32_t host_html_parse(wasm_exec_env_t env, int32_t html_ptr, int32_t html_len, int32_t base_ptr, int32_t base_len) {
    auto* h = get_handle(env);
    const char* html = guest_ptr_to_native(h, html_ptr, html_len);
    const char* base = guest_ptr_to_native(h, base_ptr, base_len);
    return h ? h->html_store.parse(html, static_cast<size_t>(html_len), base, static_cast<size_t>(base_len)) : -1;
}

static int32_t host_html_parse_fragment(wasm_exec_env_t env, int32_t html_ptr, int32_t html_len, int32_t base_ptr, int32_t base_len) {
    auto* h = get_handle(env);
    const char* html = guest_ptr_to_native(h, html_ptr, html_len);
    const char* base = guest_ptr_to_native(h, base_ptr, base_len);
    return h ? h->html_store.parse_fragment(html, static_cast<size_t>(html_len), base, static_cast<size_t>(base_len)) : -1;
}

static int32_t host_html_escape(wasm_exec_env_t env, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* s = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.put_buffer(s ? std::string(s, len) : std::string()) : -1;
}

static int32_t host_html_unescape(wasm_exec_env_t env, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* s = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.put_buffer(s ? std::string(s, len) : std::string()) : -1;
}

static int32_t host_html_kind(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.kind(rid) : 1;
}

static int32_t host_html_child_nodes(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.child_nodes(rid) : -1;
}

static int32_t host_html_has_attr(wasm_exec_env_t env, int32_t rid, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* k = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.has_attr(rid, k, static_cast<size_t>(len)) : 0;
}

static int32_t host_html_children(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.children(rid) : -1;
}

static int32_t host_html_base_uri(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.base_uri(rid) : -1;
}

static int32_t host_html_own_text(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.own_text(rid) : -1;
}

static int32_t host_html_data(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.data(rid) : -1;
}

static int32_t host_html_id(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.id(rid) : -1;
}

static int32_t host_html_tag_name(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.tag_name(rid) : -1;
}

static int32_t host_html_class_name(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.class_name(rid) : -1;
}

static int32_t host_html_has_class(wasm_exec_env_t env, int32_t rid, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* cls = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.has_class(rid, cls, static_cast<size_t>(len)) : 0;
}

static int32_t host_html_first(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.first(rid) : -5;
}

static int32_t host_html_last(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.last(rid) : -5;
}

static int32_t host_html_get(wasm_exec_env_t env, int32_t rid, int32_t idx) {
    auto* h = get_handle(env);
    return h ? h->html_store.get(rid, idx) : -5;
}

static int32_t host_html_size(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.size(rid) : 0;
}

static int32_t host_html_parent(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.parent(rid) : -5;
}

static int32_t host_html_siblings(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.siblings(rid) : -1;
}

static int32_t host_html_next(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.next(rid) : -5;
}

static int32_t host_html_previous(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.previous(rid) : -5;
}

static int32_t host_html_attr(wasm_exec_env_t env, int32_t rid, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* key = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.attr(rid, key, static_cast<size_t>(len)) : -1;
}

static int32_t host_html_outer_html(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.outer_html(rid) : -1;
}

static int32_t host_html_select(wasm_exec_env_t env, int32_t rid, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* css = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.select(rid, css, static_cast<size_t>(len)) : -4;
}

static int32_t host_html_select_first(wasm_exec_env_t env, int32_t rid, int32_t ptr, int32_t len) {
    auto* h = get_handle(env);
    const char* css = guest_ptr_to_native(h, ptr, len);
    return h ? h->html_store.select_first(rid, css, static_cast<size_t>(len)) : -4;
}

static int32_t host_html_text(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.text(rid) : -1;
}

static int32_t host_html_untrimmed_text(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.untrimmed_text(rid) : -1;
}

static int32_t host_html_html(wasm_exec_env_t env, int32_t rid) {
    auto* h = get_handle(env);
    return h ? h->html_store.html(rid) : -1;
}

// defaults module
HOST_FN_2(defaults, get)
HOST_FN_4(defaults, set)

// canvas module
static inline int32_t f32_to_i32(float v) {
    int32_t bits = 0;
    std::memcpy(&bits, &v, sizeof(float));
    return bits;
}

static inline float i32_to_f32(int32_t bits) {
    float v = 0.0f;
    std::memcpy(&v, &bits, sizeof(float));
    return v;
}

static int32_t host_canvas_new_context(wasm_exec_env_t env, float w, float h) {
    int32_t args[2] = {f32_to_i32(w), f32_to_i32(h)};
    return dispatch_host_i32(env, "canvas", "new_context", args, 2);
}

static int32_t host_canvas_set_transform(wasm_exec_env_t env, int32_t ctx, float tx, float ty, float sx, float sy, float rot) {
    int32_t args[6] = {ctx, f32_to_i32(tx), f32_to_i32(ty), f32_to_i32(sx), f32_to_i32(sy), f32_to_i32(rot)};
    return dispatch_host_i32(env, "canvas", "set_transform", args, 6);
}

static int32_t host_canvas_copy_image(
    wasm_exec_env_t env, int32_t ctx, int32_t img,
    float sx, float sy, float sw, float sh,
    float dx, float dy, float dw, float dh
) {
    int32_t args[10] = {
        ctx, img,
        f32_to_i32(sx), f32_to_i32(sy), f32_to_i32(sw), f32_to_i32(sh),
        f32_to_i32(dx), f32_to_i32(dy), f32_to_i32(dw), f32_to_i32(dh)
    };
    return dispatch_host_i32(env, "canvas", "copy_image", args, 10);
}

static int32_t host_canvas_draw_image(
    wasm_exec_env_t env, int32_t ctx, int32_t img,
    float dx, float dy, float dw, float dh
) {
    int32_t args[6] = {ctx, img, f32_to_i32(dx), f32_to_i32(dy), f32_to_i32(dw), f32_to_i32(dh)};
    return dispatch_host_i32(env, "canvas", "draw_image", args, 6);
}

static int32_t host_canvas_fill(wasm_exec_env_t env, int32_t ctx, int32_t path, float r, float g, float b, float a) {
    int32_t args[6] = {ctx, path, f32_to_i32(r), f32_to_i32(g), f32_to_i32(b), f32_to_i32(a)};
    return dispatch_host_i32(env, "canvas", "fill", args, 6);
}

HOST_FN_3(canvas, stroke)

static int32_t host_canvas_draw_text(
    wasm_exec_env_t env, int32_t ctx, int32_t ptr, int32_t len, float size,
    float x, float y, int32_t font, float r, float g, float b, float a
) {
    int32_t args[11] = {
        ctx, ptr, len, f32_to_i32(size), f32_to_i32(x), f32_to_i32(y),
        font, f32_to_i32(r), f32_to_i32(g), f32_to_i32(b), f32_to_i32(a)
    };
    return dispatch_host_i32(env, "canvas", "draw_text", args, 11);
}

HOST_FN_1(canvas, get_image)
HOST_FN_2(canvas, new_font)
HOST_FN_1(canvas, system_font)
HOST_FN_2(canvas, load_font)
HOST_FN_2(canvas, new_image)
HOST_FN_1(canvas, get_image_data)

static float host_canvas_get_image_width(wasm_exec_env_t env, int32_t img) {
    int32_t args[1] = {img};
    return i32_to_f32(dispatch_host_i32(env, "canvas", "get_image_width", args, 1));
}

static float host_canvas_get_image_height(wasm_exec_env_t env, int32_t img) {
    int32_t args[1] = {img};
    return i32_to_f32(dispatch_host_i32(env, "canvas", "get_image_height", args, 1));
}

// js module
static int32_t host_js_context_create(wasm_exec_env_t env) {
    return dispatch_host_i32(env, "js", "context_create", nullptr, 0);
}
HOST_FN_3(js, context_eval)
HOST_FN_3(js, context_eval_async)
HOST_FN_3(js, context_get)

static int32_t host_js_webview_create(wasm_exec_env_t env) {
    return dispatch_host_i32(env, "js", "webview_create", nullptr, 0);
}
HOST_FN_3(js, webview_set_rule_list)
HOST_FN_2(js, webview_load)
HOST_FN_5(js, webview_load_html)
HOST_FN_1(js, webview_wait_for_load)
HOST_FN_3(js, webview_eval)
HOST_FN_3(js, webview_eval_async)
HOST_FN_5(js, webview_add_user_script)
HOST_FN_1(js, webview_get_cookies)

static int32_t host_js_webview_delete_cookie(
    wasm_exec_env_t env, int32_t wv, int32_t n_ptr, int32_t n_len,
    int32_t v_ptr, int32_t v_len, int32_t d_ptr, int32_t d_len
) {
    int32_t args[7] = {wv, n_ptr, n_len, v_ptr, v_len, d_ptr, d_len};
    return dispatch_host_i32(env, "js", "webview_delete_cookie", args, 7);
}

static NativeSymbol g_env_symbols[] = {
    {"abort", (void*)host_env_abort, "()", nullptr},
    {"print", (void*)host_env_print, "(ii)", nullptr},
    {"sleep", (void*)host_env_sleep, "(i)", nullptr},
    {"send_partial_result", (void*)host_env_send_partial_result, "(i)", nullptr},
};

static NativeSymbol g_std_symbols[] = {
    {"destroy", (void*)host_std_destroy, "(i)", nullptr},
    {"buffer_len", (void*)host_std_buffer_len, "(i)i", nullptr},
    {"read_buffer", (void*)host_std_read_buffer, "(iii)i", nullptr},
    {"current_date", (void*)host_std_current_date, "()F", nullptr},
    {"utc_offset", (void*)host_std_utc_offset, "()I", nullptr},
    {"parse_date", (void*)host_std_parse_date, "(iiiiiiii)F", nullptr},
};

static NativeSymbol g_net_symbols[] = {
    {"init", (void*)host_net_init, "(i)i", nullptr},
    {"send", (void*)host_net_send, "(i)i", nullptr},
    {"send_all", (void*)host_net_send_all, "(ii)i", nullptr},
    {"set_url", (void*)host_net_set_url, "(iii)i", nullptr},
    {"set_header", (void*)host_net_set_header, "(iiiii)i", nullptr},
    {"set_body", (void*)host_net_set_body, "(iii)i", nullptr},
    {"set_timeout", (void*)host_net_set_timeout, "(iF)i", nullptr},
    {"data_len", (void*)host_net_data_len, "(i)i", nullptr},
    {"read_data", (void*)host_net_read_data, "(iii)i", nullptr},
    {"get_image", (void*)host_net_get_image, "(i)i", nullptr},
    {"get_status_code", (void*)host_net_get_status_code, "(i)i", nullptr},
    {"get_header", (void*)host_net_get_header, "(iii)i", nullptr},
    {"get_url", (void*)host_net_get_url, "(i)i", nullptr},
    {"html", (void*)host_net_html, "(i)i", nullptr},
    {"set_rate_limit", (void*)host_net_set_rate_limit, "(iii)", nullptr},
};

static NativeSymbol g_html_symbols[] = {
    {"parse", (void*)host_html_parse, "(iiii)i", nullptr},
    {"parse_fragment", (void*)host_html_parse_fragment, "(iiii)i", nullptr},
    {"escape", (void*)host_html_escape, "(ii)i", nullptr},
    {"unescape", (void*)host_html_unescape, "(ii)i", nullptr},
    {"kind", (void*)host_html_kind, "(i)i", nullptr},
    {"child_nodes", (void*)host_html_child_nodes, "(i)i", nullptr},
    {"has_attr", (void*)host_html_has_attr, "(iii)i", nullptr},
    {"children", (void*)host_html_children, "(i)i", nullptr},
    {"base_uri", (void*)host_html_base_uri, "(i)i", nullptr},
    {"own_text", (void*)host_html_own_text, "(i)i", nullptr},
    {"data", (void*)host_html_data, "(i)i", nullptr},
    {"id", (void*)host_html_id, "(i)i", nullptr},
    {"tag_name", (void*)host_html_tag_name, "(i)i", nullptr},
    {"class_name", (void*)host_html_class_name, "(i)i", nullptr},
    {"has_class", (void*)host_html_has_class, "(iii)i", nullptr},
    {"first", (void*)host_html_first, "(i)i", nullptr},
    {"last", (void*)host_html_last, "(i)i", nullptr},
    {"get", (void*)host_html_get, "(ii)i", nullptr},
    {"size", (void*)host_html_size, "(i)i", nullptr},
    {"parent", (void*)host_html_parent, "(i)i", nullptr},
    {"siblings", (void*)host_html_siblings, "(i)i", nullptr},
    {"next", (void*)host_html_next, "(i)i", nullptr},
    {"previous", (void*)host_html_previous, "(i)i", nullptr},
    {"attr", (void*)host_html_attr, "(iii)i", nullptr},
    {"outer_html", (void*)host_html_outer_html, "(i)i", nullptr},
    {"select", (void*)host_html_select, "(iii)i", nullptr},
    {"select_first", (void*)host_html_select_first, "(iii)i", nullptr},
    {"text", (void*)host_html_text, "(i)i", nullptr},
    {"untrimmed_text", (void*)host_html_untrimmed_text, "(i)i", nullptr},
    {"html", (void*)host_html_html, "(i)i", nullptr},
};

static NativeSymbol g_defaults_symbols[] = {
    {"get", (void*)host_defaults_get, "(ii)i", nullptr},
    {"set", (void*)host_defaults_set, "(iiii)i", nullptr},
};

static NativeSymbol g_canvas_symbols[] = {
    {"new_context", (void*)host_canvas_new_context, "(ff)i", nullptr},
    {"set_transform", (void*)host_canvas_set_transform, "(ifffff)i", nullptr},
    {"copy_image", (void*)host_canvas_copy_image, "(iiffffffff)i", nullptr},
    {"draw_image", (void*)host_canvas_draw_image, "(iiffff)i", nullptr},
    {"fill", (void*)host_canvas_fill, "(iiffff)i", nullptr},
    {"stroke", (void*)host_canvas_stroke, "(iii)i", nullptr},
    {"draw_text", (void*)host_canvas_draw_text, "(iiifffiffff)i", nullptr},
    {"get_image", (void*)host_canvas_get_image, "(i)i", nullptr},
    {"new_font", (void*)host_canvas_new_font, "(ii)i", nullptr},
    {"system_font", (void*)host_canvas_system_font, "(i)i", nullptr},
    {"load_font", (void*)host_canvas_load_font, "(ii)i", nullptr},
    {"new_image", (void*)host_canvas_new_image, "(ii)i", nullptr},
    {"get_image_data", (void*)host_canvas_get_image_data, "(i)i", nullptr},
    {"get_image_width", (void*)host_canvas_get_image_width, "(i)f", nullptr},
    {"get_image_height", (void*)host_canvas_get_image_height, "(i)f", nullptr},
};

static NativeSymbol g_js_symbols[] = {
    {"context_create", (void*)host_js_context_create, "()i", nullptr},
    {"context_eval", (void*)host_js_context_eval, "(iii)i", nullptr},
    {"context_eval_async", (void*)host_js_context_eval_async, "(iii)i", nullptr},
    {"context_get", (void*)host_js_context_get, "(iii)i", nullptr},
    {"webview_create", (void*)host_js_webview_create, "()i", nullptr},
    {"webview_set_rule_list", (void*)host_js_webview_set_rule_list, "(iii)i", nullptr},
    {"webview_load", (void*)host_js_webview_load, "(ii)i", nullptr},
    {"webview_load_html", (void*)host_js_webview_load_html, "(iiiii)i", nullptr},
    {"webview_wait_for_load", (void*)host_js_webview_wait_for_load, "(i)i", nullptr},
    {"webview_eval", (void*)host_js_webview_eval, "(iii)i", nullptr},
    {"webview_eval_async", (void*)host_js_webview_eval_async, "(iii)i", nullptr},
    {"webview_add_user_script", (void*)host_js_webview_add_user_script, "(iiiii)i", nullptr},
    {"webview_get_cookies", (void*)host_js_webview_get_cookies, "(i)i", nullptr},
    {"webview_delete_cookie", (void*)host_js_webview_delete_cookie, "(iiiiiii)i", nullptr},
};

void register_all_aidoku_natives() {
    wasm_runtime_register_natives("env", g_env_symbols, sizeof(g_env_symbols) / sizeof(NativeSymbol));
    wasm_runtime_register_natives("std", g_std_symbols, sizeof(g_std_symbols) / sizeof(NativeSymbol));
    wasm_runtime_register_natives("net", g_net_symbols, sizeof(g_net_symbols) / sizeof(NativeSymbol));
    wasm_runtime_register_natives("html", g_html_symbols, sizeof(g_html_symbols) / sizeof(NativeSymbol));
    wasm_runtime_register_natives("defaults", g_defaults_symbols, sizeof(g_defaults_symbols) / sizeof(NativeSymbol));
    wasm_runtime_register_natives("canvas", g_canvas_symbols, sizeof(g_canvas_symbols) / sizeof(NativeSymbol));
    wasm_runtime_register_natives("js", g_js_symbols, sizeof(g_js_symbols) / sizeof(NativeSymbol));
}

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeInit(JNIEnv*, jobject) {
    if (g_runtime_initialized) return JNI_TRUE;

    RuntimeInitArgs init_args;
    std::memset(&init_args, 0, sizeof(RuntimeInitArgs));
    init_args.mem_alloc_type = Alloc_With_System_Allocator;

    if (!wasm_runtime_full_init(&init_args)) {
        LOGE("wasm_runtime_full_init failed");
        return JNI_FALSE;
    }

    register_all_aidoku_natives();
    g_runtime_initialized = true;
    LOGI("WAMR runtime initialized (Fast JIT / -O3 + Native Lexbor)");
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeDestroy(JNIEnv*, jobject) {
    if (!g_runtime_initialized) return;
    wasm_runtime_destroy();
    g_runtime_initialized = false;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeLoadModule(
    JNIEnv* env,
    jobject,
    jbyteArray wasm_bytes,
    jobject host_bridge
) {
    if (!g_runtime_initialized || !wasm_bytes || !host_bridge) return 0;
    ensure_bridge_methods_cached(env, host_bridge);

    jsize len = env->GetArrayLength(wasm_bytes);
    auto* handle = new WamrInstanceHandle();
    handle->wasm_buf_size = static_cast<uint32_t>(len);
    handle->wasm_buf = static_cast<uint8_t*>(std::malloc(len));
    if (!handle->wasm_buf) {
        delete handle;
        return 0;
    }
    env->GetByteArrayRegion(wasm_bytes, 0, len, reinterpret_cast<jbyte*>(handle->wasm_buf));

    char error_buf[256] = {0};
    handle->module = wasm_runtime_load(handle->wasm_buf, handle->wasm_buf_size, error_buf, sizeof(error_buf));
    if (!handle->module) {
        LOGE("wasm_runtime_load failed: %s", error_buf);
        std::free(handle->wasm_buf);
        delete handle;
        return 0;
    }

    handle->inst = wasm_runtime_instantiate(handle->module, 64 * 1024, 2 * 1024 * 1024, error_buf, sizeof(error_buf));
    if (!handle->inst) {
        LOGE("wasm_runtime_instantiate failed: %s", error_buf);
        wasm_runtime_unload(handle->module);
        std::free(handle->wasm_buf);
        delete handle;
        return 0;
    }

    handle->exec_env = wasm_runtime_create_exec_env(handle->inst, 64 * 1024);
    if (!handle->exec_env) {
        LOGE("wasm_runtime_create_exec_env failed");
        wasm_runtime_deinstantiate(handle->inst);
        wasm_runtime_unload(handle->module);
        std::free(handle->wasm_buf);
        delete handle;
        return 0;
    }

    handle->host_bridge_global = env->NewGlobalRef(host_bridge);
    wasm_runtime_set_user_data(handle->exec_env, handle);
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeUnloadModule(JNIEnv* env, jobject, jlong ptr) {
    auto* handle = reinterpret_cast<WamrInstanceHandle*>(ptr);
    if (!handle) return;

    if (handle->exec_env) wasm_runtime_destroy_exec_env(handle->exec_env);
    if (handle->inst) wasm_runtime_deinstantiate(handle->inst);
    if (handle->module) wasm_runtime_unload(handle->module);
    if (handle->host_bridge_global) env->DeleteGlobalRef(handle->host_bridge_global);
    if (handle->wasm_buf) std::free(handle->wasm_buf);
    delete handle;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeHasFunction(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jstring func_name
) {
    auto* handle = reinterpret_cast<WamrInstanceHandle*>(ptr);
    if (!handle || !func_name) return JNI_FALSE;
    const char* name = env->GetStringUTFChars(func_name, nullptr);
    wasm_function_inst_t func = wasm_runtime_lookup_function(handle->inst, name);
    env->ReleaseStringUTFChars(func_name, name);
    return func != nullptr ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeCallI32(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jstring func_name,
    jintArray args
) {
    auto* handle = reinterpret_cast<WamrInstanceHandle*>(ptr);
    if (!handle || !func_name) return -1;

    const char* name = env->GetStringUTFChars(func_name, nullptr);
    wasm_function_inst_t func = wasm_runtime_lookup_function(handle->inst, name);
    env->ReleaseStringUTFChars(func_name, name);
    if (!func) return -1;

    jsize argc = args ? env->GetArrayLength(args) : 0;
    std::vector<uint32_t> argv(static_cast<size_t>(argc > 0 ? argc : 1), 0);
    if (argc > 0 && args) {
        env->GetIntArrayRegion(args, 0, argc, reinterpret_cast<jint*>(argv.data()));
    }

    if (!wasm_runtime_call_wasm(handle->exec_env, func, static_cast<uint32_t>(argc), argv.data())) {
        const char* exc = wasm_runtime_get_exception(handle->inst);
        LOGE("WASM call failed: %s", exc ? exc : "unknown error");
        wasm_runtime_clear_exception(handle->inst);
        return -1;
    }

    return static_cast<jint>(argv[0]);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeCallVoid(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jstring func_name,
    jintArray args
) {
    auto* handle = reinterpret_cast<WamrInstanceHandle*>(ptr);
    if (!handle || !func_name) return;

    const char* name = env->GetStringUTFChars(func_name, nullptr);
    wasm_function_inst_t func = wasm_runtime_lookup_function(handle->inst, name);
    env->ReleaseStringUTFChars(func_name, name);
    if (!func) return;

    jsize argc = args ? env->GetArrayLength(args) : 0;
    std::vector<uint32_t> argv(static_cast<size_t>(argc), 0);
    if (argc > 0 && args) {
        env->GetIntArrayRegion(args, 0, argc, reinterpret_cast<jint*>(argv.data()));
    }

    if (!wasm_runtime_call_wasm(handle->exec_env, func, static_cast<uint32_t>(argc), argv.data())) {
        const char* exc = wasm_runtime_get_exception(handle->inst);
        LOGE("WASM void call failed: %s", exc ? exc : "unknown error");
        wasm_runtime_clear_exception(handle->inst);
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeReadMemory(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jint guest_ptr,
    jint len
) {
    auto* handle = reinterpret_cast<WamrInstanceHandle*>(ptr);
    if (!handle || len < 0) return nullptr;
    if (len == 0) return env->NewByteArray(0);

    uint32_t u_ptr = static_cast<uint32_t>(guest_ptr);
    uint32_t u_len = static_cast<uint32_t>(len);
    if (!wasm_runtime_validate_app_addr(handle->inst, u_ptr, u_len)) {
        return nullptr;
    }

    void* native_addr = wasm_runtime_addr_app_to_native(handle->inst, u_ptr);
    if (!native_addr) return nullptr;

    jbyteArray out = env->NewByteArray(len);
    env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte*>(native_addr));
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_aidokukit_runtime_WamrEngine_nativeWriteMemory(
    JNIEnv* env,
    jobject,
    jlong ptr,
    jint guest_ptr,
    jbyteArray data
) {
    auto* handle = reinterpret_cast<WamrInstanceHandle*>(ptr);
    if (!handle || !data) return JNI_FALSE;

    jsize len = env->GetArrayLength(data);
    if (len == 0) return JNI_TRUE;

    uint32_t u_ptr = static_cast<uint32_t>(guest_ptr);
    uint32_t u_len = static_cast<uint32_t>(len);
    if (!wasm_runtime_validate_app_addr(handle->inst, u_ptr, u_len)) {
        return JNI_FALSE;
    }

    void* native_addr = wasm_runtime_addr_app_to_native(handle->inst, u_ptr);
    if (!native_addr) return JNI_FALSE;

    env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte*>(native_addr));
    return JNI_TRUE;
}
