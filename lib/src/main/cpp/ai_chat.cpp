#include <android/log.h>
#include <jni.h>
#include <iomanip>
#include <cmath>
#include <string>
#include <unistd.h>
#include <sampling.h>

#include <unordered_map>
#include <vector>
#include "logging.h"
#include "chat.h"
#include "common.h"
#include "llama.h"

template<class T>
static std::string join(const std::vector<T> &values, const std::string &delim) {
    std::ostringstream str;
    for (size_t i = 0; i < values.size(); i++) {
        str << values[i];
        if (i < values.size() - 1) { str << delim; }
    }
    return str.str();
}

/**
 * LLama resources: context, model, batch and sampler
 */
constexpr int   N_THREADS_MIN           = 1;
constexpr int   N_THREADS_MAX           = 2;
constexpr int   N_THREADS_HEADROOM      = 2;

constexpr int   DEFAULT_CONTEXT_SIZE    = 8192;
constexpr int   OVERFLOW_HEADROOM       = 4;
constexpr int   BATCH_SIZE              = 512;
constexpr float DEFAULT_SAMPLER_TEMP    = 0.3f;

// 同时隔离的最大会话数（KV Cache seq_id 上限，必须 <= LLAMA_MAX_SEQ=256）
// Kotlin 层的 MAX_SEQ 必须与此保持一致，seq_id 需落在 [0, N_MAX_SEQ)
constexpr int   N_MAX_SEQ               = 8;

// 可配置推理参数（通过 JNI 设置）
static int   g_config_context_size = DEFAULT_CONTEXT_SIZE;
static float g_config_temperature  = DEFAULT_SAMPLER_TEMP;
static int   g_config_n_threads    = 0; // 0 = 自动计算

// 当前模型的系统提示词：模型加载后由 Kotlin 层设置一次，换模型时随 unload 清空。
// 每个 seq 都需要自己的 system prompt prefill，因此会话重放时要据此重建。
static std::string g_system_prompt;

static llama_model                      * g_model;
static llama_context                    * g_context;
static common_batch                       g_batch;
static common_chat_templates_ptr          g_chat_templates;
static common_sampler                   * g_sampler;

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_init(JNIEnv *env, jobject /*unused*/, jstring nativeLibDir) {
    // Set llama log handler to Android
    llama_log_set(aichat_android_log_callback, nullptr);

    // Loading all CPU backend variants
    const auto *path_to_backend = env->GetStringUTFChars(nativeLibDir, 0);
    LOGi("Loading backends from %s", path_to_backend);
    ggml_backend_load_all_from_path(path_to_backend);
    env->ReleaseStringUTFChars(nativeLibDir, path_to_backend);

    // Initialize backends
    llama_backend_init();
    LOGi("Backend initiated; Log handler set.");
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_load(JNIEnv *env, jobject, jstring jmodel_path) {
    llama_model_params model_params = llama_model_default_params();

    const auto *model_path = env->GetStringUTFChars(jmodel_path, 0);
    LOGd("%s: Loading model from: \n%s\n", __func__, model_path);

    auto *model = llama_model_load_from_file(model_path, model_params);
    env->ReleaseStringUTFChars(jmodel_path, model_path);
    if (!model) {
        return 1;
    }
    g_model = model;
    return 0;
}

static llama_context *init_context(llama_model *model, const int n_ctx = 0) {
    if (!model) {
        LOGe("%s: model cannot be null", __func__);
        return nullptr;
    }

    const int effective_ctx = (n_ctx > 0) ? n_ctx : g_config_context_size;

    // Multi-threading setup
    int n_threads;
    if (g_config_n_threads > 0) {
        n_threads = g_config_n_threads;
    } else {
        n_threads = std::max(N_THREADS_MIN, std::min(N_THREADS_MAX,
                                                 (int) sysconf(_SC_NPROCESSORS_ONLN) -
                                                 N_THREADS_HEADROOM));
    }
    LOGi("%s: Using %d threads, context size %d", __func__, n_threads, effective_ctx);

    // Context parameters setup
    llama_context_params ctx_params = llama_context_default_params();
    const int trained_context_size = llama_model_n_ctx_train(model);
    if (n_ctx > trained_context_size) {
        LOGw("%s: Model was trained with only %d context size! Enforcing %d context size...",
             __func__, trained_context_size, n_ctx);
    }
    ctx_params.n_ctx = effective_ctx;
    ctx_params.n_batch = BATCH_SIZE;
    ctx_params.n_ubatch = BATCH_SIZE;
    ctx_params.n_threads = n_threads;
    ctx_params.n_threads_batch = n_threads;
    // 多会话 KV 隔离：允许 seq_id 落在 [0, N_MAX_SEQ)；
    // kv_unified=true 使各序列共享统一缓存池，避免非 unified 时 n_ctx 被 seq 数均分而大幅缩小每会话上下文。
    ctx_params.n_seq_max = N_MAX_SEQ;
    ctx_params.kv_unified = true;
    auto *context = llama_init_from_model(g_model, ctx_params);
    if (context == nullptr) {
        LOGe("%s: llama_new_context_with_model() returned null)", __func__);
    }
    return context;
}

static common_sampler *new_sampler(float temp) {
    common_params_sampling sparams;
    sparams.temp = temp;
    return common_sampler_init(g_model, sparams);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_setInferenceParams(
        JNIEnv *, jobject, jfloat temperature, jint contextSize, jint nThreads) {
    g_config_temperature = temperature;
    g_config_context_size = (contextSize > 0) ? contextSize : DEFAULT_CONTEXT_SIZE;
    g_config_n_threads = nThreads; // 0 = auto
    LOGi("Params updated: temp=%.2f, ctx=%d, threads=%d",
         g_config_temperature, g_config_context_size, g_config_n_threads);

    // Recreate sampler with new temperature if model is loaded
    if (g_model && g_sampler) {
        common_sampler_free(g_sampler);
        g_sampler = new_sampler(g_config_temperature);
        LOGi("Sampler recreated with temp=%.2f", g_config_temperature);
    }
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_prepare(JNIEnv * /*env*/, jobject /*unused*/) {
    auto *context = init_context(g_model);
    if (!context) { return 1; }
    g_context = context;
    g_batch = common_batch(context);
    g_chat_templates = common_chat_templates_init(g_model, "");
    g_sampler = new_sampler(g_config_temperature);
    return 0;
}

static std::string get_backend() {
    std::vector<std::string> backends;
    for (size_t i = 0; i < ggml_backend_reg_count(); i++) {
        auto *reg = ggml_backend_reg_get(i);
        std::string name = ggml_backend_reg_name(reg);
        if (name != "CPU") {
            backends.push_back(ggml_backend_reg_name(reg));
        }
    }
    return backends.empty() ? "CPU" : join(backends, ",");
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_systemInfo(JNIEnv *env, jobject /*unused*/) {
    return env->NewStringUTF(llama_print_system_info());
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_benchModel(JNIEnv *env, jobject /*unused*/, jint pp, jint tg,
                                                      jint pl, jint nr) {
    auto *context = init_context(g_model, pp);
    if (!context) {
        const auto *const err_msg = "Fail to init_context! Bench aborted.";
        LOGe(err_msg);
        return env->NewStringUTF(err_msg);
    }

    auto pp_avg = 0.0;
    auto tg_avg = 0.0;
    auto pp_std = 0.0;
    auto tg_std = 0.0;

    const uint32_t n_ctx = llama_n_ctx(context);
    LOGi("n_ctx = %d", n_ctx);

    int i, j;
    int nri;
    for (nri = 0; nri < nr; nri++) {
        LOGi("Benchmark prompt processing (pp = %d)", pp);

        common_batch batch(context);

        const int n_tokens = pp;
        for (i = 0; i < n_tokens; i++) {
            batch.add(0, i, 0, false);
        }

        batch.set_output(batch.size() - 1, true);
        llama_memory_clear(llama_get_memory(context), false);

        const auto t_pp_start = ggml_time_us();
        if (llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            LOGe("llama_decode() failed during prompt processing");
        }
        const auto t_pp_end = ggml_time_us();

        // bench text generation

        LOGi("Benchmark text generation (tg = %d)", tg);

        llama_memory_clear(llama_get_memory(context), false);
        const auto t_tg_start = ggml_time_us();
        for (i = 0; i < tg; i++) {
            batch.clear();
            for (j = 0; j < pl; j++) {
                batch.add(0, i, j, true);
            }

            if (llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
                LOGe("llama_decode() failed during text generation");
            }
        }
        const auto t_tg_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(context), false);

        const auto t_pp = double(t_pp_end - t_pp_start) / 1000000.0;
        const auto t_tg = double(t_tg_end - t_tg_start) / 1000000.0;

        const auto speed_pp = double(pp) / t_pp;
        const auto speed_tg = double(pl * tg) / t_tg;

        pp_avg += speed_pp;
        tg_avg += speed_tg;

        pp_std += speed_pp * speed_pp;
        tg_std += speed_tg * speed_tg;

        LOGi("pp %f t/s, tg %f t/s", speed_pp, speed_tg);
    }

    llama_free(context);

    pp_avg /= double(nr);
    tg_avg /= double(nr);

    if (nr > 1) {
        pp_std = sqrt(pp_std / double(nr - 1) - pp_avg * pp_avg * double(nr) / double(nr - 1));
        tg_std = sqrt(tg_std / double(nr - 1) - tg_avg * tg_avg * double(nr) / double(nr - 1));
    } else {
        pp_std = 0;
        tg_std = 0;
    }

    char model_desc[128];
    llama_model_desc(g_model, model_desc, sizeof(model_desc));

    const auto model_size = double(llama_model_size(g_model)) / 1024.0 / 1024.0 / 1024.0;
    const auto model_n_params = double(llama_model_n_params(g_model)) / 1e9;

    const auto backend = get_backend();
    std::stringstream result;
    result << std::setprecision(3);
    result << "| model | size | params | backend | test | t/s |\n";
    result << "| --- | --- | --- | --- | --- | --- |\n";
    result << "| " << model_desc << " | " << model_size << "GiB | " << model_n_params << "B | "
           << backend << " | pp " << pp << " | " << pp_avg << " ± " << pp_std << " |\n";
    result << "| " << model_desc << " | " << model_size << "GiB | " << model_n_params << "B | "
           << backend << " | tg " << tg << " | " << tg_avg << " ± " << tg_std << " |\n";
    return env->NewStringUTF(result.str().c_str());
}


/**
 * Completion loop's long-term states:
 * - chat management
 * - position tracking
 */
constexpr const char *ROLE_SYSTEM       = "system";
constexpr const char *ROLE_USER         = "user";
constexpr const char *ROLE_ASSISTANT    = "assistant";

// ──────────────────── Per-Sequence State ────────────────────

struct SeqState {
    llama_pos current_position = 0;
    llama_pos system_prompt_position = 0;
    std::vector<common_chat_msg> chat_msgs;
};

static llama_seq_id g_active_seq_id = 0;
static std::unordered_map<llama_seq_id, SeqState> g_seq_states;

static SeqState& get_seq_state() {
    return g_seq_states[g_active_seq_id];
}

static void reset_long_term_states(const bool clear_kv_cache = true) {
    auto& seq = get_seq_state();
    seq.chat_msgs.clear();
    seq.system_prompt_position = 0;
    seq.current_position = 0;

    if (clear_kv_cache && g_context) {
        llama_memory_seq_rm(llama_get_memory(g_context), g_active_seq_id, 0, -1);
    }
}

/**
 * TODO-hyin: implement sliding-window version as a better alternative
 *
 * Context shifting by discarding the older half of the tokens appended after system prompt:
 * - take the [system_prompt_position] first tokens from the original prompt
 * - take half of the last (system_prompt_position - system_prompt_position) tokens
 * - recompute the logits in batches
 */
static void shift_context() {
    auto& seq = get_seq_state();
    const int n_discard = (seq.current_position - seq.system_prompt_position) / 2;
    LOGi("%s: Discarding %d tokens (seq_id %d)", __func__, n_discard, g_active_seq_id);
    llama_memory_seq_rm(llama_get_memory(g_context), g_active_seq_id, seq.system_prompt_position, seq.system_prompt_position + n_discard);
    llama_memory_seq_add(llama_get_memory(g_context), g_active_seq_id, seq.system_prompt_position + n_discard, seq.current_position, -n_discard);
    seq.current_position -= n_discard;
    LOGi("%s: Context shifting done! Current position: %d", __func__, seq.current_position);
}

static std::string chat_add_and_format(const std::string &role, const std::string &content) {
    common_chat_msg new_msg;
    new_msg.role = role;
    new_msg.content = content;
    std::string formatted;
    auto& seq = get_seq_state();
    try {
        formatted = common_chat_format_single(
                g_chat_templates.get(), seq.chat_msgs, new_msg, role == ROLE_USER, /* use_jinja */ true);
    } catch (const std::exception & e) {
        LOGe("%s: Chat template formatting failed: %s", __func__, e.what());
        formatted = content; // fallback to raw content
    }
    seq.chat_msgs.push_back(new_msg);
    LOGi("%s: Formatted and added %s message: \n%s\n", __func__, role.c_str(), formatted.c_str());
    return formatted;
}

/**
 * Completion loop's short-term states:
 * - stop generation position
 * - token chars caching
 * - current assistant message being generated
 */
static llama_pos stop_generation_position;
static std::string cached_token_chars;
static std::ostringstream assistant_ss;

static void reset_short_term_states() {
    stop_generation_position = 0;
    cached_token_chars.clear();
    assistant_ss.str("");
    assistant_ss.clear();
}

/**
 * 结束一轮生成时把已产出的（可能不完整的）assistant 文本补进 chat_msgs。
 *
 * 模板历史与 KV 必须尽量同步：用户点“停止”或生成撞到长度/上下文上限时，
 * 之前只有遇到 EOG 才会写入 assistant 消息，导致下一轮 Jinja 渲染的对话结构
 * 与实际 KV 内容错位（表现为续聊答非所问）。
 *
 * @param include_empty EOG 正常结束时即便内容为空也补一条，保持 user/assistant 交替。
 */
static void finalize_assistant_message(bool include_empty = false) {
    auto& seq = get_seq_state();
    const std::string partial = assistant_ss.str();
    const bool last_is_user = !seq.chat_msgs.empty() && seq.chat_msgs.back().role == ROLE_USER;
    if (last_is_user && (!partial.empty() || include_empty)) {
        chat_add_and_format(ROLE_ASSISTANT, partial);
        LOGi("%s: finalized assistant message (%zu chars, seq_id %d)",
             __func__, partial.size(), g_active_seq_id);
    }
    assistant_ss.str("");
    assistant_ss.clear();
    cached_token_chars.clear();
}

static int decode_tokens_in_batches(
        llama_context *context,
        common_batch &batch,
        const llama_tokens &tokens,
        const llama_pos start_pos,
        const bool compute_last_logit = false) {
    // Process tokens in batches using the global batch
    LOGd("%s: Decode %d tokens starting at position %d", __func__, (int) tokens.size(), start_pos);
    for (int i = 0; i < (int) tokens.size(); i += BATCH_SIZE) {
        const int cur_batch_size = std::min((int) tokens.size() - i, BATCH_SIZE);
        batch.clear();
        LOGv("%s: Preparing a batch size of %d starting at: %d", __func__, cur_batch_size, i);

        // Shift context if current batch cannot fit into the context
        if (start_pos + i + cur_batch_size >= g_config_context_size - OVERFLOW_HEADROOM) {
            LOGw("%s: Current batch won't fit into context! Shifting...", __func__);
            shift_context();
        }

        // Add tokens to the batch with proper positions
        for (int j = 0; j < cur_batch_size; j++) {
            const llama_token token_id = tokens[i + j];
            const llama_pos position = start_pos + i + j;
            const bool want_logit = compute_last_logit && (i + j == tokens.size() - 1);
            batch.add(token_id, position, g_active_seq_id, want_logit);
        }

        // Decode this batch
        const int decode_result = llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch.get());
        if (decode_result) {
            LOGe("%s: llama_decode failed w/ %d", __func__, decode_result);
            return 1;
        }
    }
    return 0;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_processSystemPrompt(
        JNIEnv *env,
        jobject /*unused*/,
        jstring jsystem_prompt
) {
    // Reset long-term & short-term states
    reset_long_term_states();
    reset_short_term_states();

    // Obtain system prompt from JEnv
    const auto *system_prompt = env->GetStringUTFChars(jsystem_prompt, nullptr);
    LOGd("%s: System prompt received: \n%s", __func__, system_prompt);
    std::string formatted_system_prompt(system_prompt);
    g_system_prompt.assign(system_prompt);   // 记住原文，供其它 seq / 会话重放时重建

    // Format system prompt if applicable
    const bool has_chat_template = common_chat_templates_was_explicit(g_chat_templates.get());
    if (has_chat_template) {
        formatted_system_prompt = chat_add_and_format(ROLE_SYSTEM, system_prompt);
    }
    env->ReleaseStringUTFChars(jsystem_prompt, system_prompt);

    // Tokenize system prompt
    const auto system_tokens = common_tokenize(g_context, formatted_system_prompt,
                                               has_chat_template, has_chat_template);
    for (auto id: system_tokens) {
        LOGv("token: `%s`\t -> `%d`", common_token_to_piece(g_context, id).c_str(), id);
    }

    // Handle context overflow
    const int max_batch_size = g_config_context_size - OVERFLOW_HEADROOM;
    if ((int) system_tokens.size() > max_batch_size) {
        LOGe("%s: System prompt too long for context! %d tokens, max: %d",
             __func__, (int) system_tokens.size(), max_batch_size);
        return 1;
    }

    // Decode system tokens in batches
    auto& seq = get_seq_state();
    if (decode_tokens_in_batches(g_context, g_batch, system_tokens, seq.current_position)) {
        LOGe("%s: llama_decode() failed!", __func__);
        return 2;
    }

    // Update position
    seq.system_prompt_position = seq.current_position = (int) system_tokens.size();
    return 0;
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_processUserPrompt(
        JNIEnv *env,
        jobject /*unused*/,
        jstring juser_prompt,
        jint n_predict
) {
    // Reset short-term states
    reset_short_term_states();

    // Obtain and tokenize user prompt
    const auto *const user_prompt = env->GetStringUTFChars(juser_prompt, nullptr);
    LOGd("%s: User prompt received: \n%s", __func__, user_prompt);
    std::string formatted_user_prompt(user_prompt);

    // Format user prompt if applicable
    const bool has_chat_template = common_chat_templates_was_explicit(g_chat_templates.get());
    if (has_chat_template) {
        formatted_user_prompt = chat_add_and_format(ROLE_USER, user_prompt);
    }
    env->ReleaseStringUTFChars(juser_prompt, user_prompt);

    // Decode formatted user prompts
    auto user_tokens = common_tokenize(g_context, formatted_user_prompt, has_chat_template, has_chat_template);
    for (auto id: user_tokens) {
        LOGv("token: `%s`\t -> `%d`", common_token_to_piece(g_context, id).c_str(), id);
    }

    // Ensure user prompt doesn't exceed the context size by truncating if necessary.
    const int user_prompt_size = (int) user_tokens.size();
    const int max_batch_size = g_config_context_size - OVERFLOW_HEADROOM;
    if (user_prompt_size > max_batch_size) {
        const int skipped_tokens = user_prompt_size - max_batch_size;
        user_tokens.resize(max_batch_size);
        LOGw("%s: User prompt too long! Skipped %d tokens!", __func__, skipped_tokens);
    }

    // Decode user tokens in batches
    auto& seq = get_seq_state();
    if (decode_tokens_in_batches(g_context, g_batch, user_tokens, seq.current_position, true)) {
        LOGe("%s: llama_decode() failed!", __func__);
        return 2;
    }

    // Update position with the tokens actually decoded (truncation may have shrunk the list)
    const int decoded_prompt_tokens = (int) user_tokens.size();
    seq.current_position += decoded_prompt_tokens;
    // Predict budget is measured from the end of this turn's prompt; adding the prompt
    // length here as well would silently extend generation by one prompt per turn.
    stop_generation_position = seq.current_position + n_predict;
    return 0;
}

static bool is_valid_utf8(const char *string) {
    if (!string) { return true; }

    const auto *bytes = (const unsigned char *) string;
    int num;

    while (*bytes != 0x00) {
        if ((*bytes & 0x80) == 0x00) {
            // U+0000 to U+007F
            num = 1;
        } else if ((*bytes & 0xE0) == 0xC0) {
            // U+0080 to U+07FF
            num = 2;
        } else if ((*bytes & 0xF0) == 0xE0) {
            // U+0800 to U+FFFF
            num = 3;
        } else if ((*bytes & 0xF8) == 0xF0) {
            // U+10000 to U+10FFFF
            num = 4;
        } else {
            return false;
        }

        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) {
                return false;
            }
            bytes += 1;
        }
    }
    return true;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_generateNextToken(
        JNIEnv *env,
        jobject /*unused*/
) {
    // Infinite text generation via context shifting
    auto& seq = get_seq_state();
    if (seq.current_position >= g_config_context_size - OVERFLOW_HEADROOM) {
        LOGw("%s: Context full! Shifting...", __func__);
        shift_context();
    }

    // Stop if reaching the marked position
    if (seq.current_position >= stop_generation_position) {
        LOGw("%s: STOP: hitting stop position: %d", __func__, stop_generation_position);
        finalize_assistant_message();
        return nullptr;
    }

    // Sample next token
    const auto new_token_id = common_sampler_sample(g_sampler, g_context, -1);
    common_sampler_accept(g_sampler, new_token_id, true);

    // Populate the batch with new token, then decode
    g_batch.clear();
    g_batch.add(new_token_id, seq.current_position, g_active_seq_id, true);
    if (llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, g_batch.get()) != 0) {
        LOGe("%s: llama_decode() failed for generated token", __func__);
        finalize_assistant_message();
        return nullptr;
    }

    // Update position
    seq.current_position++;

    // Stop if next token is EOG
    if (llama_vocab_is_eog(llama_model_get_vocab(g_model), new_token_id)) {
        LOGd("id: %d,\tIS EOG!\nSTOP.", new_token_id);
        finalize_assistant_message(/* include_empty = */ true);
        return nullptr;
    }

    // If not EOG, convert to text
    auto new_token_chars = common_token_to_piece(g_context, new_token_id);
    cached_token_chars += new_token_chars;

    // Create and return a valid UTF-8 Java string
    jstring result = nullptr;
    if (is_valid_utf8(cached_token_chars.c_str())) {
        result = env->NewStringUTF(cached_token_chars.c_str());
        LOGv("id: %d,\tcached: `%s`,\tnew: `%s`", new_token_id, cached_token_chars.c_str(), new_token_chars.c_str());

        assistant_ss << cached_token_chars;
        cached_token_chars.clear();
    } else {
        LOGv("id: %d,\tappend to cache", new_token_id);
        result = env->NewStringUTF("");
    }
    return result;
}


extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_unload(JNIEnv * /*unused*/, jobject /*unused*/) {
    // Clear all per-seq states
    g_seq_states.clear();
    g_active_seq_id = 0;

    // Reset short-term states
    reset_short_term_states();

    // 系统提示词属于模型本身，换模型后必须重新设置
    g_system_prompt.clear();

    // Free up resources
    common_sampler_free(g_sampler);
    g_chat_templates.reset();
    g_batch = common_batch();
    llama_free(g_context);
    llama_model_free(g_model);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_nativeSwitchSeqId(
        JNIEnv *, jobject, jint newSeqId) {
    // 防御性钳制：越界 seq_id 会让 batch.add 触发 GGML_ABORT，绝不允许传入
    if (newSeqId < 0 || newSeqId >= N_MAX_SEQ) {
        LOGe("%s: invalid seq_id %d (valid range [0, %d)); falling back to 0", __func__, newSeqId, N_MAX_SEQ);
        newSeqId = 0;
    }
    g_active_seq_id = newSeqId;
    // Ensure SeqState entry exists for this seq
    get_seq_state();
    reset_short_term_states();
    LOGi("%s: Switched to seq_id %d", __func__, newSeqId);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_nativeRemoveSeqId(
        JNIEnv *, jobject, jint seqId) {
    if (g_context) {
        llama_memory_seq_rm(llama_get_memory(g_context), seqId, 0, -1);
    }
    g_seq_states.erase(seqId);
    LOGi("%s: Removed seq_id %d", __func__, seqId);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_nativeResetSeqId(
        JNIEnv *, jobject, jint seqId) {
    if (g_context) {
        llama_memory_seq_rm(llama_get_memory(g_context), seqId, 0, -1);
    }
    auto& seq = g_seq_states[seqId];
    seq.chat_msgs.clear();
    seq.system_prompt_position = 0;
    seq.current_position = 0;
    LOGi("%s: Reset seq_id %d", __func__, seqId);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_nativeReplayHistory(
        JNIEnv *env, jobject, jint seqId, jobjectArray jroles, jobjectArray jcontents) {
    if (!g_model || !g_context) {
        LOGe("%s: model/context not ready, skip replay", __func__);
        return;
    }
    // 防御性钳制 seq_id，越界会让 batch.add 触发 GGML_ABORT，与 nativeSwitchSeqId 一致
    if (seqId < 0 || seqId >= N_MAX_SEQ) {
        LOGe("%s: invalid seq_id %d (valid range [0, %d)); falling back to 0", __func__, seqId, N_MAX_SEQ);
        seqId = 0;
    }

    const jsize nRoles = env->GetArrayLength(jroles);
    const jsize nCont  = env->GetArrayLength(jcontents);
    const jsize n      = std::min(nRoles, nCont);

    // 先把字符串拷进本地 vector，避免长时间持有 JNI 字符指针
    std::vector<std::string> roles(n), contents(n);
    for (jsize i = 0; i < n; ++i) {
        auto jr = (jstring) env->GetObjectArrayElement(jroles, i);
        auto jc = (jstring) env->GetObjectArrayElement(jcontents, i);
        const char *sr = env->GetStringUTFChars(jr, nullptr);
        const char *sc = env->GetStringUTFChars(jc, nullptr);
        roles[i]    = sr;
        contents[i] = sc;
        env->ReleaseStringUTFChars(jr, sr);
        env->ReleaseStringUTFChars(jc, sc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
    }

    // 激活目标 seq 并清空其历史状态，准备重建
    g_active_seq_id = seqId;
    auto& seq = get_seq_state();
    reset_long_term_states();   // 清 chat_msgs + position + 该 seq 的 KV Cache
    reset_short_term_states();

    const bool has_chat_template = common_chat_templates_was_explicit(g_chat_templates.get());
    const llama_token eog = llama_vocab_eos(llama_model_get_vocab(g_model));
    const int max_batch_size = g_config_context_size - OVERFLOW_HEADROOM;

    // 先重建系统提示词：每个 seq 的 KV 是独立的，其它 seq 不能复用当前 seq 的 prefill。
    if (!g_system_prompt.empty()) {
        const std::string formatted_system =
                has_chat_template ? chat_add_and_format(ROLE_SYSTEM, g_system_prompt) : g_system_prompt;
        llama_tokens system_tokens =
                common_tokenize(g_context, formatted_system, has_chat_template, has_chat_template);
        if ((int) system_tokens.size() > max_batch_size) {
            system_tokens.resize(max_batch_size);
            LOGw("%s: system prompt too long, truncated to %d tokens", __func__, max_batch_size);
        }
        if (decode_tokens_in_batches(g_context, g_batch, system_tokens, seq.current_position, false)) {
            LOGe("%s: llama_decode() failed while replaying system prompt", __func__);
            return;
        }
        seq.system_prompt_position = seq.current_position = (int) system_tokens.size();
    }

    LOGi("%s: Replaying %d messages into seq_id %d", __func__, (int) n, seqId);
    for (jsize i = 0; i < n; ++i) {
        // 与正常轮次一致：经 chat_add_and_format 追加到 chat_msgs 并用 Jinja 渲染成文本片段
        const std::string formatted = chat_add_and_format(roles[i], contents[i]);

        // user 轮次像 processUserPrompt 那样带 BOS；assistant 轮次不带
        const bool add_bos = (roles[i] == ROLE_USER) && has_chat_template;
        llama_tokens tokens = common_tokenize(g_context, formatted, add_bos, has_chat_template);

        // assistant 轮次补回生成结束时消耗掉的那个 eog token，还原真实 KV 序列
        if (roles[i] == ROLE_ASSISTANT && eog != LLAMA_TOKEN_NULL) {
            tokens.push_back(eog);
        }

        if ((int) tokens.size() > max_batch_size) {
            const int skipped = (int) tokens.size() - max_batch_size;
            tokens.resize(max_batch_size);
            LOGw("%s: msg %d too long, skipped %d tokens", __func__, (int) i, skipped);
        }

        // 重放只需 prefill（compute_last_logit=false），不采样
        if (decode_tokens_in_batches(g_context, g_batch, tokens, seq.current_position, false)) {
            LOGe("%s: llama_decode() failed while replaying msg %d", __func__, (int) i);
            return;
        }
        seq.current_position += (int) tokens.size();
    }
    LOGi("%s: Replay done. seq_id %d current_position=%d, chat_msgs=%zu",
         __func__, seqId, seq.current_position, seq.chat_msgs.size());
}

/**
 * 用户中途停止生成时由 Kotlin 层调用：把已经产出的半截 assistant 内容补进模板历史。
 * 不改变 KV（KV 里已经有了这些 token），只保证 Jinja 侧结构不缺失。
 */
extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_nativeFinalizeGeneration(JNIEnv *, jobject /*unused*/) {
    if (!g_context) { return; }
    finalize_assistant_message();
}

extern "C"
JNIEXPORT void JNICALL
Java_com_arm_aichat_internal_InferenceEngineImpl_shutdown(JNIEnv *, jobject /*unused*/) {
    llama_backend_free();
}
