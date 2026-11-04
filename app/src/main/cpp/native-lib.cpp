#include <jni.h>
#include <string>
#include <vector>
#include <cstring>
#include <mutex>
#include <cstdarg>
#include <algorithm>
#include <android/log.h>
#include "llama.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "NativeAgent", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "NativeAgent", __VA_ARGS__)

static JavaVM* g_vm = nullptr;
static jclass g_llamaBridgeCls = nullptr;
static jmethodID g_logMethod = nullptr;

static void logToKotlin(const char* msg) {
    if (!g_vm || !g_llamaBridgeCls || !g_logMethod) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) == JNI_OK) attached = true;
        else return;
    }
    if (env) {
        jstring jmsg = env->NewStringUTF(msg);
        if (jmsg) env->CallStaticVoidMethod(g_llamaBridgeCls, g_logMethod, jmsg);
        if (jmsg) env->DeleteLocalRef(jmsg);
    }
    if (attached) g_vm->DetachCurrentThread();
}

static void logfToKotlin(JNIEnv* /*env*/, jobject /*loggerObj*/, const char* fmt, ...) {
    char buf[1024];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    __android_log_print(ANDROID_LOG_INFO, "NativeAgent", "%s", buf);
    logToKotlin(buf);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

static llama_model* model_llm = nullptr;
static llama_context* ctx_llm = nullptr;
static std::mutex llm_mutex;   // 複数コルーチンからの同時呼び出し防止

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_aiagent_NativeBridge_initLlm(JNIEnv* env, jobject obj, jstring model_path, jint n_ctx, jint n_threads) {
    std::lock_guard<std::mutex> lock(llm_mutex);

    const char* path = env->GetStringUTFChars(model_path, nullptr);
    LOGI("Attempting to load LLM model from: %s", path);

    llama_backend_init();

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;

    model_llm = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(model_path, path);

    if (!model_llm) {
        LOGE("Failed to load LLM model from file");
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = n_ctx > 0 ? n_ctx : 2048;
    cparams.n_threads = n_threads > 0 ? n_threads : 4;

    ctx_llm = llama_init_from_model(model_llm, cparams);
    if (!ctx_llm) {
        LOGE("Failed to create llama context from model!");
        llama_model_free(model_llm);
        model_llm = nullptr;
        return JNI_FALSE;
    }

    LOGI("Llama model and context initialized successfully!");
    return JNI_TRUE;
}

// JSONの閉じカッコ検出（文字列内の '}' を誤爆させないため depth 追跡）
static bool jsonCompletedBy(const std::string& piece, int& depth, bool& inStr, bool& esc, bool& started) {
    for (char c : piece) {
        if (inStr) {
            if (esc) esc = false;
            else if (c == '\\') esc = true;
            else if (c == '"') inStr = false;
        } else {
            if (c == '"') inStr = true;
            else if (c == '{') { started = true; depth++; }
            else if (c == '}' && started) {
                depth--;
                if (depth <= 0) return true;
            }
        }
    }
    return false;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_aiagent_NativeBridge_generateResponse(JNIEnv* env, jobject obj, jstring prompt) {
    std::lock_guard<std::mutex> lock(llm_mutex);

    if (!ctx_llm || !model_llm) {
        return env->NewStringUTF("{\"tool\": \"chat\", \"text\": \"ローカルLLM未初期化\"}");
    }

    const struct llama_vocab* vocab = llama_model_get_vocab(model_llm);
    if (!vocab) {
        return env->NewStringUTF("{\"tool\": \"chat\", \"text\": \"Vocab取得エラー\"}");
    }

    const char* raw_prompt = env->GetStringUTFChars(prompt, nullptr);
    std::string formatted_prompt;
    if (strstr(raw_prompt, "<|im_start|>") == nullptr) {
        formatted_prompt = "<|im_start|>user\n" + std::string(raw_prompt) + "<|im_end|>\n<|im_start|>assistant\n";
    } else {
        formatted_prompt = std::string(raw_prompt);
    }
    env->ReleaseStringUTFChars(prompt, raw_prompt);

    std::vector<llama_token> tokens(2048);
    int n_tokens = llama_tokenize(vocab, formatted_prompt.c_str(), formatted_prompt.length(),
                                  tokens.data(), tokens.size(), true, true);
    if (n_tokens < 0) {
        tokens.resize(-n_tokens);
        n_tokens = llama_tokenize(vocab, formatted_prompt.c_str(), formatted_prompt.length(),
                                  tokens.data(), tokens.size(), true, true);
    }
    if (n_tokens <= 0) {
        return env->NewStringUTF("{\"tool\": \"chat\", \"text\": \"トークン化エラー\"}");
    }

    std::string generated_text = "";
    llama_memory_clear(llama_get_memory(ctx_llm), true);

    llama_batch batch = llama_batch_get_one(tokens.data(), n_tokens);
    if (llama_decode(ctx_llm, batch) != 0) {
        return env->NewStringUTF("{\"tool\": \"chat\", \"text\": \"推論エラー\"}");
    }

    const int n_predict = 320;
    int json_depth = 0;
    bool in_str = false, esc = false, started = false;

    for (int i = 0; i < n_predict; i++) {
        const float* logits = llama_get_logits(ctx_llm);
        int n_vocab = llama_vocab_n_tokens(vocab);

        int max_idx = 0;
        float max_val = logits[0];
        for (int v = 1; v < n_vocab; v++) {
            if (logits[v] > max_val) { max_val = logits[v]; max_idx = v; }
        }

        llama_token new_token = max_idx;
        // ① EOG (eos / <|im_end|> 等) で停止
        if (llama_vocab_is_eog(vocab, new_token)) break;

        char buf[256];
        int n = llama_token_to_piece(vocab, new_token, buf, sizeof(buf), 0, true);
        if (n < 0) break;
        std::string piece(buf, n);
        generated_text += piece;

        // ② JSONの閉じカッコ完了で即時停止（無限ループ・待機時間ゼロ化）
        if (jsonCompletedBy(piece, json_depth, in_str, esc, started)) break;

        batch = llama_batch_get_one(&new_token, 1);
        if (llama_decode(ctx_llm, batch) != 0) break;
    }

    LOGI("Generated response length=%zu", generated_text.length());
    return env->NewStringUTF(generated_text.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_aiagent_NativeBridge_releaseResources(JNIEnv* env, jobject obj) {
    std::lock_guard<std::mutex> lock(llm_mutex);
    if (ctx_llm)    { llama_free(ctx_llm); ctx_llm = nullptr; }
    if (model_llm)  { llama_model_free(model_llm); model_llm = nullptr; }
    // llama_backend_free() は呼ばない（Laya側と共有のため）
}

// ===== Jev LlamaBridge JNI =====
struct JevLlamaHandle {
    llama_model* model;
    llama_context* ctx;
};

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeLoad(JNIEnv* env, jobject /*obj*/, jstring path, jint nCtx) {
    if (!g_llamaBridgeCls) {
        jclass local = env->FindClass("com/example/aiagent/laya/LlamaBridge");
        if (local) g_llamaBridgeCls = (jclass)env->NewGlobalRef(local);
        if (g_llamaBridgeCls) g_logMethod = env->GetStaticMethodID(g_llamaBridgeCls, "logFromNative", "(Ljava/lang/String;)V");
    }
    const char* p = env->GetStringUTFChars(path, nullptr);
    llama_backend_init();
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    llama_model* model = llama_model_load_from_file(p, mparams);
    env->ReleaseStringUTFChars(path, p);
    if (!model) return 0;
llama_context_params cparams = llama_context_default_params();
int ctx_size = nCtx > 0 ? nCtx : 1024;   // 512 → 1024
cparams.n_ctx = ctx_size;
cparams.n_batch = 128;                    // 64 → 128
cparams.n_ubatch = 128;                   // 64 → 128
cparams.n_threads = 4;           // 2 -> 4
cparams.n_threads_batch = 4;     // 2 -> 4
    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) { llama_model_free(model); return 0; }
    JevLlamaHandle* h = new JevLlamaHandle{model, ctx};
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeEval(JNIEnv* env, jobject /*obj*/, jlong handle, jstring prompt) {
    if (handle == 0) return nullptr;
    JevLlamaHandle* h = reinterpret_cast<JevLlamaHandle*>(handle);
    const char* raw = env->GetStringUTFChars(prompt, nullptr);
    std::string s(raw ? raw : "");
    env->ReleaseStringUTFChars(prompt, raw);
    const llama_vocab* vocab = llama_model_get_vocab(h->model);
    if (!vocab) return nullptr;
    std::vector<llama_token> tokens(s.size() + 16);
    int n = llama_tokenize(vocab, s.c_str(), (int)s.size(), tokens.data(), (int)tokens.size(), true, true);
    if (n < 0) {
        tokens.resize(-n);
        n = llama_tokenize(vocab, s.c_str(), (int)s.size(), tokens.data(), (int)tokens.size(), true, true);
    }
    if (n <= 0) return nullptr;
    tokens.resize(n);
    llama_memory_clear(llama_get_memory(h->ctx), true);
    llama_batch batch = llama_batch_get_one(tokens.data(), n);
    if (llama_decode(h->ctx, batch) != 0) return nullptr;
    const float* logits = llama_get_logits_ith(h->ctx, -1);
    if (!logits) logits = llama_get_logits(h->ctx);
    if (!logits) return nullptr;
    int n_vocab = llama_vocab_n_tokens(vocab);
    jfloatArray arr = env->NewFloatArray(n_vocab);
    if (!arr) return nullptr;
    std::vector<float> buf(logits, logits + n_vocab);
    env->SetFloatArrayRegion(arr, 0, n_vocab, buf.data());
    return arr;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeEvalBatch(JNIEnv* env, jobject /*obj*/, jlong handle, jobjectArray prompts) {
    if (handle == 0 || prompts == nullptr) return nullptr;
    JevLlamaHandle* h = reinterpret_cast<JevLlamaHandle*>(handle);
    jsize n = env->GetArrayLength(prompts);
    jclass floatArrayClass = env->FindClass("[F");
    jobjectArray out = env->NewObjectArray(n, floatArrayClass, nullptr);
    if (!out) return nullptr;

    for (jsize i = 0; i < n; i++) {
        jstring jprompt = (jstring)env->GetObjectArrayElement(prompts, i);
        const char* raw = jprompt ? env->GetStringUTFChars(jprompt, nullptr) : nullptr;
        std::string s(raw ? raw : "");
        if (jprompt && raw) env->ReleaseStringUTFChars(jprompt, raw);

        const llama_vocab* vocab = llama_model_get_vocab(h->model);
        jfloatArray arr = nullptr;
        if (vocab) {
            std::vector<llama_token> tokens(s.size() + 16);
            int nt = llama_tokenize(vocab, s.c_str(), (int)s.size(), tokens.data(), (int)tokens.size(), true, true);
            if (nt < 0) {
                tokens.resize(-nt);
                nt = llama_tokenize(vocab, s.c_str(), (int)s.size(), tokens.data(), (int)tokens.size(), true, true);
            }
            if (nt > 0) {
                tokens.resize(nt);
                llama_memory_clear(llama_get_memory(h->ctx), true);
                llama_batch batch = llama_batch_get_one(tokens.data(), nt);
                if (llama_decode(h->ctx, batch) == 0) {
                    const float* logits = llama_get_logits_ith(h->ctx, -1);
                    if (!logits) logits = llama_get_logits(h->ctx);
                    if (logits) {
                        int n_vocab = llama_vocab_n_tokens(vocab);
                        arr = env->NewFloatArray(n_vocab);
                        if (arr) {
                            std::vector<float> buf(logits, logits + n_vocab);
                            env->SetFloatArrayRegion(arr, 0, n_vocab, buf.data());
                        }
                    }
                }
            }
        }
        env->SetObjectArrayElement(out, i, arr);
    }
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeGenerate(
    JNIEnv* env, jobject, jlong handle, jstring prompt, jint maxTokens, jobject loggerObj) {

    __android_log_print(ANDROID_LOG_INFO, "NativeAgent", "nativeGenerate: START");
    logfToKotlin(env, loggerObj, "nativeGenerate: === START ===");

    if (handle == 0) { logfToKotlin(env, loggerObj, "handle=0"); return nullptr; }

    JevLlamaHandle* h = reinterpret_cast<JevLlamaHandle*>(handle);
    const char* raw = env->GetStringUTFChars(prompt, nullptr);
    std::string s(raw ? raw : "");
    env->ReleaseStringUTFChars(prompt, raw);

    __android_log_print(ANDROID_LOG_INFO, "NativeAgent", "prompt_len=%zu", s.size());
    logfToKotlin(env, loggerObj, "prompt_len=%zu", s.size());

    const llama_vocab* vocab = llama_model_get_vocab(h->model);
    if (!vocab) { logfToKotlin(env, loggerObj, "vocab=null"); return nullptr; }

    std::vector<llama_token> tokens(s.size() + 16);
    int n = llama_tokenize(vocab, s.c_str(), (int)s.size(), tokens.data(), (int)tokens.size(), true, true);
    if (n < 0) { tokens.resize(-n); n = llama_tokenize(vocab, s.c_str(), (int)s.size(), tokens.data(), (int)tokens.size(), true, true); }
    if (n <= 0) { logfToKotlin(env, loggerObj, "tokenize failed n=%d", n); return nullptr; }
    tokens.resize(n);

    logfToKotlin(env, loggerObj, "tokenized n=%d", n);

    int n_ctx = llama_n_ctx(h->ctx);
    if (n >= n_ctx) {
        n = n_ctx - 1;
        tokens.resize(n);
        logfToKotlin(env, loggerObj, "truncated to n=%d", n);
    }

    // ★ 安全なメモリクリア
    logfToKotlin(env, loggerObj, "memory_clear 前");
    auto* mem = llama_get_memory(h->ctx);
    if (mem != nullptr) {
        llama_memory_clear(mem, false);  // true → false に変更（メタデータのみ）
        logfToKotlin(env, loggerObj, "memory_clear 完了");
    } else {
        logfToKotlin(env, loggerObj, "memory_clear スキップ（mem=null）");
    }

    // ★ 分割デコード（128トークンずつ）
    const int BATCH_SIZE = 64;
    for (int i = 0; i < n; i += BATCH_SIZE) {
        int chunk = std::min(BATCH_SIZE, n - i);
        logfToKotlin(env, loggerObj, "decode chunk i=%d chunk=%d 開始", i, chunk);
        llama_batch batch = llama_batch_init(chunk, 0, 1);
        for (int j = 0; j < chunk; j++) {
            batch.token[j] = tokens[i + j];
            batch.pos[j] = i + j;
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (i + j == n - 1) ? 1 : 0;
        }
        batch.n_tokens = chunk;
        int ret = llama_decode(h->ctx, batch);
        llama_batch_free(batch);
        logfToKotlin(env, loggerObj, "decode chunk i=%d ret=%d 完了", i, ret);
        if (ret != 0) {
            logfToKotlin(env, loggerObj, "decode FAILED at chunk %d", i);
            return nullptr;
        }
    }
    logfToKotlin(env, loggerObj, "prompt decoded successfully");

    std::string result;
    llama_token current_token = 0;

    for (int i = 0; i < maxTokens; i++) {
        if (n + i >= n_ctx) { logfToKotlin(env, loggerObj, "ctx full at %d (n=%d, n_ctx=%d)", i, n, n_ctx); break; }
        const float* logits = llama_get_logits(h->ctx);
        if (!logits) {
            logits = llama_get_logits_ith(h->ctx, -1);
        }
        if (!logits) { LOGE("nativeGenerate: logits null"); break; }
        int nv = llama_vocab_n_tokens(vocab);
        int best = 0; float bv = logits[0];
        for (int v = 1; v < nv; v++) if (logits[v] > bv) { bv = logits[v]; best = v; }
        current_token = best;
        if (llama_vocab_is_eog(vocab, current_token)) {
            LOGI("nativeGenerate: EOG at %d", i);
            break;
        }
        char buf[256];
        int np = llama_token_to_piece(vocab, current_token, buf, sizeof(buf), 0, true);
        if (np < 0) break;
        result.append(buf, np);
        if (result.size() > 4096) { LOGI("nativeGenerate: result too long"); break; }
        llama_batch batch = llama_batch_init(1, 0, 1);
        batch.token[0] = current_token;
        batch.pos[0] = n + i;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = 1;
        batch.n_tokens = 1;
        if (llama_decode(h->ctx, batch) != 0) {
            llama_batch_free(batch);
            LOGE("nativeGenerate: decode step failed at %d", i);
            break;
        }
        llama_batch_free(batch);
    }
    LOGI("nativeGenerate: result_len=%zu", result.size());
    logToKotlin("nativeGenerate: === DONE ===");
    return env->NewStringUTF(result.c_str());
}
extern "C" JNIEXPORT jstring JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeChatTemplate(JNIEnv* env, jobject, jlong handle) {
    if (handle == 0) return nullptr;
    JevLlamaHandle* h = reinterpret_cast<JevLlamaHandle*>(handle);
    const char* tpl = llama_model_chat_template(h->model, nullptr);
    return tpl ? env->NewStringUTF(tpl) : nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeFree(JNIEnv* /*env*/, jobject /*obj*/, jlong handle) {
    if (handle == 0) return;
    JevLlamaHandle* h = reinterpret_cast<JevLlamaHandle*>(handle);
    if (h->ctx) llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    delete h;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_aiagent_laya_LlamaBridge_nativeNVocab(JNIEnv* /*env*/, jobject /*obj*/, jlong handle) {
    if (handle == 0) return 0;
    JevLlamaHandle* h = reinterpret_cast<JevLlamaHandle*>(handle);
    if (!h->model) return 0;
    const llama_vocab* vocab = llama_model_get_vocab(h->model);
    return vocab ? llama_vocab_n_tokens(vocab) : 0;
}
