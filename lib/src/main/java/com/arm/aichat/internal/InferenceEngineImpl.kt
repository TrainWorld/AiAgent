package com.arm.aichat.internal

import android.content.Context
import android.util.Log
import com.arm.aichat.InferenceEngine
import com.arm.aichat.UnsupportedArchitectureException
import com.arm.aichat.internal.InferenceEngineImpl.Companion.getInstance
import dalvik.annotation.optimization.FastNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * JNI wrapper for the llama.cpp library providing Android-friendly access to large language models.
 *
 * This class implements a singleton pattern for managing the lifecycle of a single LLM instance.
 * All operations are executed on a dedicated single-threaded dispatcher to ensure thread safety
 * with the underlying C++ native code.
 *
 * The typical usage flow is:
 * 1. Get instance via [getInstance]
 * 2. Load a model with [loadModel]
 * 3. Send prompts with [sendUserPrompt]
 * 4. Generate responses as token streams
 * 5. Perform [cleanUp] when done with a model
 * 6. Properly [destroy] when completely done
 *
 * State transitions are managed automatically and validated at each operation.
 *
 * @see ai_chat.cpp for the native implementation details
 */
internal class InferenceEngineImpl private constructor(
    private val nativeLibDir: String
) : InferenceEngine {

    companion object {
        private val TAG = InferenceEngineImpl::class.java.simpleName

        @Volatile
        private var instance: InferenceEngine? = null

        /**
         * Create or obtain [InferenceEngineImpl]'s single instance.
         *
         * @param Context for obtaining native library directory
         * @throws IllegalArgumentException if native library path is invalid
         * @throws UnsatisfiedLinkError if library failed to load
         */
        internal fun getInstance(context: Context) =
            instance ?: synchronized(this) {
                val nativeLibDir = context.applicationInfo.nativeLibraryDir
                require(nativeLibDir.isNotBlank()) { "Expected a valid native library path!" }

                try {
                    Log.i(TAG, "正在创建 InferenceEngineImpl 实例...")
                    InferenceEngineImpl(nativeLibDir).also { instance = it }
                } catch (e: UnsatisfiedLinkError) {
                    Log.e(TAG, "从 $nativeLibDir 加载本地库失败", e)
                    throw e
                }
            }
    }

    /**
     * JNI methods
     * @see ai_chat.cpp
     */
    @FastNative
    private external fun init(nativeLibDir: String)

    @FastNative
    private external fun load(modelPath: String): Int

    @FastNative
    private external fun prepare(): Int

    @FastNative
    private external fun systemInfo(): String

    @FastNative
    private external fun benchModel(pp: Int, tg: Int, pl: Int, nr: Int): String

    @FastNative
    private external fun processSystemPrompt(systemPrompt: String): Int

    @FastNative
    private external fun processUserPrompt(userPrompt: String, predictLength: Int): Int

    @FastNative
    private external fun generateNextToken(): String?

    @FastNative
    private external fun unload()

    @FastNative
    private external fun shutdown()

    @FastNative
    private external fun setInferenceParams(temperature: Float, contextSize: Int, nThreads: Int)

    @FastNative
    private external fun nativeSwitchSeqId(seqId: Int)

    @FastNative
    private external fun nativeRemoveSeqId(seqId: Int)

    @FastNative
    private external fun nativeResetSeqId(seqId: Int)

    @FastNative
    private external fun nativeReplayHistory(seqId: Int, roles: Array<String>, contents: Array<String>)

    /** 生成被中止时，把已产出的半截 assistant 内容补进 native 侧的模板历史 */
    @FastNative
    private external fun nativeFinalizeGeneration()

    private val _state =
        MutableStateFlow<InferenceEngine.State>(InferenceEngine.State.Uninitialized)
    override val state: StateFlow<InferenceEngine.State> = _state.asStateFlow()

    private var _readyForSystemPrompt = false
    @Volatile
    private var _cancelGeneration = false

    /**
     * Single-threaded coroutine dispatcher & scope for LLama asynchronous operations
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val llamaDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val llamaScope = CoroutineScope(llamaDispatcher + SupervisorJob())

    init {
        llamaScope.launch {
            try {
                check(_state.value is InferenceEngine.State.Uninitialized) {
                    "Cannot load native library in ${_state.value.javaClass.simpleName}!"
                }
                _state.value = InferenceEngine.State.Initializing
                Log.i(TAG, "正在加载本地库...")
                System.loadLibrary("ai-chat")
                init(nativeLibDir)
                _state.value = InferenceEngine.State.Initialized
                Log.i(TAG, "本地库加载完成！系统信息：\n${systemInfo()}")

            } catch (e: Exception) {
                Log.e(TAG, "加载本地库失败", e)
                throw e
            }
        }
    }

    /**
     * Load the LLM
     */
    override suspend fun loadModel(pathToModel: String) =
        withContext(llamaDispatcher) {
            // 若已有模型在运行，先卸载
            if (_state.value is InferenceEngine.State.ModelReady ||
                _state.value is InferenceEngine.State.Error) {
                Log.i(TAG, "加载新模型前卸载旧模型")
                _cancelGeneration = true
                _readyForSystemPrompt = false
                _state.value = InferenceEngine.State.UnloadingModel
                unload()
                _state.value = InferenceEngine.State.Initialized
            }
            check(_state.value is InferenceEngine.State.Initialized) {
                "Cannot load model in ${_state.value.javaClass.simpleName}!"
            }

            try {
                Log.i(TAG, "检查模型文件访问权限...\n$pathToModel")
                File(pathToModel).let {
                    require(it.exists()) { "File not found" }
                    require(it.isFile) { "Not a valid file" }
                    require(it.canRead()) { "Cannot read file" }
                }

                Log.i(TAG, "正在加载模型...\n$pathToModel")
                _readyForSystemPrompt = false
                _state.value = InferenceEngine.State.LoadingModel
                load(pathToModel).let {
                    // TODO-han.yin: find a better way to pass other error codes
                    if (it != 0) throw UnsupportedArchitectureException()
                }
                prepare().let {
                    if (it != 0) throw IOException("Failed to prepare resources")
                }
                Log.i(TAG, "模型加载完成！")
                _readyForSystemPrompt = true

                _cancelGeneration = false
                _state.value = InferenceEngine.State.ModelReady
            } catch (e: Exception) {
                Log.e(TAG, (e.message ?: "加载模型失败") + "\n" + pathToModel, e)
                _state.value = InferenceEngine.State.Error(e)
                throw e
            }
        }

    /**
     * Process the plain text system prompt
     *
     * TODO-han.yin: return error code if system prompt not correct processed?
     */
    override suspend fun setSystemPrompt(prompt: String) =
        withContext(llamaDispatcher) {
            require(prompt.isNotBlank()) { "Cannot process empty system prompt!" }
            check(_readyForSystemPrompt) { "System prompt must be set ** RIGHT AFTER ** model loaded!" }
            check(_state.value is InferenceEngine.State.ModelReady) {
                "Cannot process system prompt in ${_state.value.javaClass.simpleName}!"
            }

            Log.i(TAG, "正在发送系统提示词...")
            _readyForSystemPrompt = false
            _state.value = InferenceEngine.State.ProcessingSystemPrompt
            processSystemPrompt(prompt).let { result ->
                if (result != 0) {
                    RuntimeException("Failed to process system prompt: $result").also {
                        _state.value = InferenceEngine.State.Error(it)
                        throw it
                    }
                }
            }
            Log.i(TAG, "系统提示词处理完成！等待用户提示词...")
            _state.value = InferenceEngine.State.ModelReady
        }

    /**
     * Send plain text user prompt to LLM, which starts generating tokens in a [Flow]
     */
    override fun sendUserPrompt(
        message: String,
        predictLength: Int,
    ): Flow<String> = flow {
        require(message.isNotEmpty()) { "User prompt discarded due to being empty!" }
        check(_state.value is InferenceEngine.State.ModelReady) {
            "User prompt discarded due to: ${_state.value.javaClass.simpleName}"
        }

        try {
            Log.i(TAG, "正在发送用户提示词...")
            _readyForSystemPrompt = false
            _state.value = InferenceEngine.State.ProcessingUserPrompt

            processUserPrompt(message, predictLength).let { result ->
                if (result != 0) {
                    Log.e(TAG, "处理用户提示词失败: $result")
                    return@flow
                }
            }

            Log.i(TAG, "用户提示词处理完成，开始生成回复...")
            _cancelGeneration = false
            _state.value = InferenceEngine.State.Generating
            while (!_cancelGeneration) {
                generateNextToken()?.let { utf8token ->
                    if (utf8token.isNotEmpty()) emit(utf8token)
                } ?: break
            }
            if (_cancelGeneration) {
                Log.i(TAG, "生成已中止，补全模板历史")
                nativeFinalizeGeneration()
            } else {
                Log.i(TAG, "生成完成，等待用户提示词...")
            }
            _state.value = InferenceEngine.State.ModelReady
        } catch (e: CancellationException) {
            Log.i(TAG, "生成流程已取消")
            if (_state.value is InferenceEngine.State.Generating) {
                // 协程被取消时不会有“循环自然结束”的机会，这里补一次，避免历史与 KV 脱节
                nativeFinalizeGeneration()
            }
            _state.value = InferenceEngine.State.ModelReady
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "生成过程中出错", e)
            _state.value = InferenceEngine.State.Error(e)
            throw e
        }
    }.flowOn(llamaDispatcher)

    /**
     * Benchmark the model
     */
    override suspend fun bench(pp: Int, tg: Int, pl: Int, nr: Int): String =
        withContext(llamaDispatcher) {
            check(_state.value is InferenceEngine.State.ModelReady) {
                "Benchmark request discarded due to: $state"
            }
            Log.i(TAG, "开始基准测试 (pp: $pp, tg: $tg, pl: $pl, nr: $nr)")
            _readyForSystemPrompt = false   // Just to be safe
            _state.value = InferenceEngine.State.Benchmarking
            benchModel(pp, tg, pl, nr).also {
                _state.value = InferenceEngine.State.ModelReady
            }
        }

    /**
     * Unloads the model and frees resources, or reset error states
     */
    override fun cleanUp() {
        _cancelGeneration = true
        runBlocking(llamaDispatcher) {
            when (val state = _state.value) {
                is InferenceEngine.State.ModelReady -> {
                    Log.i(TAG, "正在卸载模型并释放资源...")
                    _readyForSystemPrompt = false
                    _state.value = InferenceEngine.State.UnloadingModel

                    unload()

                    _state.value = InferenceEngine.State.Initialized
                    Log.i(TAG, "模型已卸载！")
                    Unit
                }

                is InferenceEngine.State.Error -> {
                    Log.i(TAG, "正在重置错误状态...")
                    _state.value = InferenceEngine.State.Initialized
                    Log.i(TAG, "状态已重置！")
                    Unit
                }

                is InferenceEngine.State.Uninitialized,
                is InferenceEngine.State.Initialized -> {
                    // 从未加载过模型（例如首次启动就退出）时无需卸载，直接返回。
                    Log.i(TAG, "cleanUp: 当前为 ${state.javaClass.simpleName}，无需卸载")
                    Unit
                }

                else -> {
                    // 瞬态（加载/生成中等）由 destroy() 统一回收，这里不强行改状态。
                    Log.w(TAG, "cleanUp: 当前为 ${state.javaClass.simpleName}，跳过卸载，交由 destroy 处理")
                    Unit
                }
            }
        }
    }

    /**
     * Stop the current text generation. The generation loop will exit on the next
     * iteration of [generateNextToken], and the state will return to [InferenceEngine.State.ModelReady].
     */
    override fun stopGeneration() {
        Log.i(TAG, "收到停止生成请求")
        _cancelGeneration = true
    }

    /**
     * Cancel all ongoing coroutines and free GGML backends
     */
    override fun destroy() {
        _cancelGeneration = true
        runBlocking(llamaDispatcher) {
            _readyForSystemPrompt = false
            when(_state.value) {
                is InferenceEngine.State.Uninitialized -> {}
                is InferenceEngine.State.Initialized -> shutdown()
                else -> { unload(); shutdown() }
            }
        }
        llamaScope.cancel()
    }

    override fun setParams(temperature: Float, contextSize: Int, nThreads: Int) {
        setInferenceParams(temperature, contextSize, nThreads)
    }

    override fun switchSeqId(seqId: Int) {
        Log.d(TAG, "switchSeqId: $seqId")
        llamaScope.launch(llamaDispatcher) {
            nativeSwitchSeqId(seqId)
        }
    }

    override fun removeSeqId(seqId: Int) {
        Log.d(TAG, "removeSeqId: $seqId")
        llamaScope.launch(llamaDispatcher) {
            nativeRemoveSeqId(seqId)
        }
    }

    override fun resetSeqId(seqId: Int) {
        Log.d(TAG, "resetSeqId: $seqId")
        llamaScope.launch(llamaDispatcher) {
            nativeResetSeqId(seqId)
        }
    }

    override suspend fun replayHistory(seqId: Int, roles: Array<String>, contents: Array<String>) {
        // 允许空历史：此时 native 侧仍会重建系统提示词，保证新会话也受统一指令约束
        if (roles.size != contents.size) {
            Log.w(TAG, "replayHistory: roles/contents 长度不一致，跳过")
            return
        }
        Log.d(TAG, "replayHistory: seqId=$seqId, ${roles.size} 条")
        withContext(llamaDispatcher) {
            nativeReplayHistory(seqId, roles, contents)
        }
    }
}
