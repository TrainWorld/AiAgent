package com.example.aiagent

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.multimodal.MultimodalEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.core.content.edit

/**
 * 聊天界面的 ViewModel，持有所有业务状态与逻辑。
 *
 * - 消息列表、输入文本、引擎状态均通过 [StateFlow] 暴露给 Compose UI
 * - 模型管理由 [ModelManager] 负责
 * - 多会话管理、消息持久化由 [SessionManager] 负责
 */
class ChatViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ChatViewModel"
        private const val SESSION_TITLE_MAX_LENGTH = 20
        private const val PREFS_NAME = "ai_agent_inference_params"
        private const val KEY_TEMPERATURE = "temperature"
        private const val KEY_CONTEXT_SIZE = "context_size"
        private const val KEY_N_THREADS = "n_threads"
        // KV Cache seq_id 上限，必须与 C++ 层 ai_chat.cpp 的 N_MAX_SEQ 保持一致
        private const val MAX_SEQ = 8

        /** 模型加载后统一注入的系统提示词（每次加载都会重新设置） */
        private const val DEFAULT_SYSTEM_PROMPT =
            "你是一个运行在 Android 设备上的本地 AI 助手。请用简洁、准确、自然的中文回答；" +
                "涉及代码时使用 Markdown 代码块；不确定时直接说明，不要编造。"
    }

    /** 推理参数配置 */
    data class InferenceParams(
        val temperature: Float = 0.3f,
        val contextSize: Int = 8192,
        val nThreads: Int = 0, // 0 = 自动
    )

    // ──────────────────── 依赖 ────────────────────

    private val engine: InferenceEngine = AiChat.getInferenceEngine(application)
    private val modelManager = ModelManager(application)
    private val sessionManager = SessionManager(application)
    private val messagesMutex = Mutex() // 保护消息列表的并发访问

    // ──────────────────── KV Cache seq_id 映射 ────────────────────

    // sessionId -> seq_id，LinkedHashMap 保证插入顺序，便于 LRU 回收
    private val sessionSeqMap = object : LinkedHashMap<String, Int>() {
        override fun get(key: String): Int? {
            // 访问顺序刷到链表尾部，实现近 LRU
            val v = super.get(key)
            if (v != null) { remove(key); put(key, v) }
            return v
        }
    }

    // 已在原生层（chat_msgs + KV Cache）建立上下文的会话集合。
    // 冷启动 / 换模型后会被清空，某会话首次发消息时把磁盘历史重放进 KV Cache 再加入本集合。
    private val sessionsWithNativeContext = mutableSetOf<String>()

    /**
     * 确保会话的原生上下文（KV Cache）已就绪。
     * 若本进程内尚未为 [sessionId] 建立上下文，则把 [history]（本轮新消息追加之前的历史）
     * 重放进该会话 seq 的 KV Cache，使模型“记得”冷启动/换模型前的对话。
     */
    private suspend fun ensureNativeContext(sessionId: String, history: List<Message>) {
        if (sessionId in sessionsWithNativeContext) return
        // 过滤掉空内容（如被中断的空 assistant 占位）
        val valid = history.filter { it.content.isNotBlank() }
        val roles = valid.map { if (it.isUser) "user" else "assistant" }.toTypedArray()
        val contents = valid.map { it.content }.toTypedArray()
        val seqId = getOrCreateSeqId(sessionId)
        try {
            // 即使历史为空也要重放一次：native 侧会在重放时重建系统提示词，
            // 否则新会话的 seq 没有任何指令约束。
            engine.replayHistory(seqId, roles, contents)
            Log.i(TAG, "会话 $sessionId 已重放 ${valid.size} 条历史到 KV Cache")
        } catch (e: Exception) {
            Log.e(TAG, "历史重放失败，不标记上下文", e)
            return // 不标记，下次发消息重试
        }
        sessionsWithNativeContext.add(sessionId)
    }

    /**
     * 获取会话对应的 seq_id，分配范围严格限定在 [0, MAX_SEQ)。
     * 当活跃会话数超过 MAX_SEQ 时，回收最久未使用且非当前会话的槽位。
     */
    private fun getOrCreateSeqId(sessionId: String): Int {
        sessionSeqMap[sessionId]?.let { return it }

        val id = if (sessionSeqMap.size < MAX_SEQ) {
            // 取第一个未使用的 id
            (0 until MAX_SEQ).first { it !in sessionSeqMap.values }
        } else {
            // 需回收：选一个非当前会话、最久未使用的槽位（ LinkedHashMap 头部）
            val victim = sessionSeqMap.entries.firstOrNull { it.key != _currentSessionId.value }
            if (victim != null) {
                engine.removeSeqId(victim.value) // 释放其 KV Cache
                sessionSeqMap.remove(victim.key)
                sessionsWithNativeContext.remove(victim.key) // KV 已销毁，需重新重放
                victim.value
            } else {
                0 // 极端情况：全是当前会话，回退复用 0
            }
        }
        sessionSeqMap[sessionId] = id
        return id
    }

    // ──────────────────── 推理参数 ────────────────────

    private val prefs = getApplication<Application>()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _inferenceParams = MutableStateFlow(loadInferenceParams())
    val inferenceParams: StateFlow<InferenceParams> = _inferenceParams.asStateFlow()

    // ──────────────────── 多模态 ────────────────────

    private val multimodalEngine: MultimodalEngine = MultimodalEngine.create(application)
    private val multimodalStorage = MultimodalStorage(application)

    private val _pendingAttachments = MutableStateFlow<List<Attachment>>(emptyList())
    val pendingAttachments: StateFlow<List<Attachment>> = _pendingAttachments.asStateFlow()

    val multimodalEngineState: StateFlow<MultimodalEngine.State> = multimodalEngine.state

    val isMultimodalGenerating: StateFlow<Boolean> = multimodalEngineState.map { state ->
        state is MultimodalEngine.State.Generating ||
                state is MultimodalEngine.State.ProcessingPrompt
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 多模态模型文件选择状态
    private val _mmModelUri = MutableStateFlow<Uri?>(null)
    val mmModelUri: StateFlow<Uri?> = _mmModelUri.asStateFlow()

    private val _mmMmprojUri = MutableStateFlow<Uri?>(null)
    val mmMmprojUri: StateFlow<Uri?> = _mmMmprojUri.asStateFlow()

    val isMmLoading: StateFlow<Boolean> = multimodalEngineState.map { state ->
        state is MultimodalEngine.State.LoadingModel
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 文件解析阶段状态（大文件拷贝到缓存）
    private val _isMmResolving = MutableStateFlow(false)
    val isMmPreparing: StateFlow<Boolean> = _isMmResolving
        .combine(isMmLoading) { resolving, loading -> resolving || loading }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 多模态加载错误消息（Snackbar 显示）
    private val _mmLoadError = MutableStateFlow<String?>(null)
    val mmLoadError: StateFlow<String?> = _mmLoadError.asStateFlow()

    fun clearMmLoadError() { _mmLoadError.value = null }

    // ──────────────────── 状态 ────────────────────

    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    /** 流式生成中的 AI 回复内容（与 messages 分离，避免每 token 拷贝整个列表） */
    private val _streamingAiContent = MutableStateFlow("")
    val streamingAiContent: StateFlow<String> = _streamingAiContent.asStateFlow()

    /** 流式生成中的 AI 消息在 messages 列表中的索引，-1 表示无流式消息 */
    private val _streamingAiIndex = MutableStateFlow(-1)
    val streamingAiIndex: StateFlow<Int> = _streamingAiIndex.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    private val _sessions = MutableStateFlow<List<Session>>(emptyList())
    val sessions: StateFlow<List<Session>> = _sessions.asStateFlow()

    private val _currentSessionId = MutableStateFlow<String?>(null)
    val currentSessionId: StateFlow<String?> = _currentSessionId.asStateFlow()

    val engineState: StateFlow<InferenceEngine.State> = engine.state

    /** 模型导入/加载失败的错误信息（Snackbar 展示），避免"点了没反应" */
    private val _modelError = MutableStateFlow<String?>(null)
    val modelError: StateFlow<String?> = _modelError.asStateFlow()

    fun clearModelError() {
        _modelError.value = null
    }

    /** 引擎是否正在生成（含处理用户提示词阶段） */
    val isGenerating: StateFlow<Boolean> = engineState.map { state ->
        state is InferenceEngine.State.Generating ||
                state is InferenceEngine.State.ProcessingUserPrompt
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        viewModelScope.launch(Dispatchers.Default) {
            // 加载会话列表
            val loadedSessions = sessionManager.loadSessions()
            _sessions.value = loadedSessions

            // 恢复上次活跃的会话
            val savedSessionId = sessionManager.loadCurrentSessionId()
            val targetSession = if (savedSessionId != null && loadedSessions.any { it.id == savedSessionId }) {
                savedSessionId
            } else if (loadedSessions.isNotEmpty()) {
                loadedSessions.first().id
            } else {
                // 没有任何会话，创建一个默认的
                val newSession = sessionManager.createSession()
                _sessions.value = listOf(newSession)
                newSession.id
            }
            _currentSessionId.value = targetSession

            // 加载该会话的消息
            val history = sessionManager.loadMessages(targetSession)
            if (history.isNotEmpty()) {
                _messages.value = history
                Log.i(TAG, "已恢复会话 $targetSession 的 ${history.size} 条消息")
            }

            // 设置当前会话的 seq_id
            getOrCreateSeqId(targetSession)

            // 自动加载上次使用的模型
            autoLoadSavedModel()

            // 清理过期的多模态附件缓存
            multimodalStorage.cleanExpiredCache()

            // 应用推理参数到引擎
            applyInferenceParams()
        }
    }

    // ──────────────────── 推理参数管理 ────────────────────

    fun updateInferenceParams(params: InferenceParams) {
        _inferenceParams.value = params
        saveInferenceParams(params)
        applyInferenceParams()
    }

    private fun loadInferenceParams(): InferenceParams {
        return InferenceParams(
            temperature = prefs.getFloat(KEY_TEMPERATURE, 0.3f),
            contextSize = prefs.getInt(KEY_CONTEXT_SIZE, 8192),
            nThreads = prefs.getInt(KEY_N_THREADS, 0),
        )
    }

    private fun saveInferenceParams(params: InferenceParams) {
        prefs.edit {
            putFloat(KEY_TEMPERATURE, params.temperature)
                .putInt(KEY_CONTEXT_SIZE, params.contextSize)
                .putInt(KEY_N_THREADS, params.nThreads)
        }
    }

    private fun applyInferenceParams() {
        val p = _inferenceParams.value
        try {
            engine.setParams(p.temperature, p.contextSize, p.nThreads)
            multimodalEngine.setParams(p.temperature, p.contextSize, p.nThreads)
            Log.i(TAG, "推理参数已应用: temp=${p.temperature}, ctx=${p.contextSize}, threads=${p.nThreads}")
        } catch (e: Exception) {
            Log.e(TAG, "应用推理参数失败", e)
        }
    }

    // ──────────────────── 模型加载 ────────────────────

    private suspend fun autoLoadSavedModel() {
        val savedName = modelManager.getCurrentModelName() ?: return
        val models = modelManager.listModels()
        val saved = models.find { it.displayName == savedName } ?: return
        try {
            loadModelFile(saved.file)
        } catch (e: Exception) {
            Log.e(TAG, "自动加载模型失败: $savedName", e)
        }
    }

    /** 由 Activity 的 ActivityResultCallback 调用 */
    fun onModelPicked(uri: Uri) {
        // 导入是重 IO，先中止正在进行的生成，避免用户等待期间仍在吐 token
        engine.stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val displayName = resolveFileName(uri) ?: "model_${System.currentTimeMillis()}"
                val nameNoExt = displayName.removeSuffix(".gguf")
                val target = modelManager.importModel(getApplication(), uri, nameNoExt)
                loadModelFile(target)
            } catch (e: Exception) {
                Log.e(TAG, "导入模型失败", e)
                _modelError.value = "导入模型失败：${e.message ?: "未知错误"}"
            }
        }
    }

    fun selectModel(model: ModelManager.ModelInfo) {
        // 先停止生成：native 操作在同一线程串行，否则要等本轮 token 全部生成完才会切模型
        engine.stopGeneration()
        modelManager.setCurrentModelName(model.displayName)
        viewModelScope.launch { loadModelFile(model.file) }
    }

    fun deleteModel(model: ModelManager.ModelInfo) {
        modelManager.deleteModel(model)
    }

    fun listModels(): List<ModelManager.ModelInfo> = modelManager.listModels()

    fun getCurrentModelName(): String? = modelManager.getCurrentModelName()

    // ──────────────────── 会话管理 ────────────────────

    /** 创建新会话并自动切换 */
    fun createSession() {
        viewModelScope.launch(Dispatchers.Default) {
            val newSession = sessionManager.createSession()
            _sessions.value = sessionManager.loadSessions()
            switchSessionInternal(newSession.id)
        }
    }

    /** 切换到指定会话 */
    fun switchSession(id: String) {
        if (id == _currentSessionId.value) return
        viewModelScope.launch(Dispatchers.Default) {
            switchSessionInternal(id)
        }
    }

    /** 内部方法：保存当前 → 切换 → 加载 → 切换 seq_id */
    private suspend fun switchSessionInternal(id: String) {
        // 1. 停止当前生成
        engine.stopGeneration()
        multimodalEngine.stopGeneration()
        _streamingAiContent.value = ""
        _streamingAiIndex.value = -1

        // 2. 保存当前会话消息
        messagesMutex.withLock {
            _currentSessionId.value?.let { oldId ->
                sessionManager.saveMessages(oldId, _messages.value)
            }

            // 3. 切换到新会话
            _currentSessionId.value = id
            sessionManager.saveCurrentSessionId(id)
            _messages.value = sessionManager.loadMessages(id)
            _inputText.value = ""
        }
        Log.i(TAG, "已切换到会话 $id")

        // 4. 切换 seq_id（瞬时，无需卸载模型）
        val seqId = getOrCreateSeqId(id)
        engine.switchSeqId(seqId)

        // 5. 重置多模态引擎对话历史（会话隔离）
        multimodalEngine.resetConversation()
    }

    /** 删除会话；若删除的是当前会话，自动切到另一个 */
    fun deleteSession(id: String) {
        viewModelScope.launch(Dispatchers.Default) {
            // 释放该会话的 KV Cache
            sessionsWithNativeContext.remove(id)
            sessionSeqMap.remove(id)?.let { seqId ->
                engine.removeSeqId(seqId)
            }

            // 先取回该会话消息，用于随后清理附件（删完文件就取不到了）
            val messagesToClear = sessionManager.loadMessages(id)

            sessionManager.deleteSession(id)
            messagesToClear.forEach { multimodalStorage.deleteAttachments(it.id) }

            val remaining = sessionManager.loadSessions()
            _sessions.value = remaining

            if (id == _currentSessionId.value) {
                if (remaining.isNotEmpty()) {
                    switchSessionInternal(remaining.first().id)
                } else {
                    val newSession = sessionManager.createSession()
                    _sessions.value = listOf(newSession)
                    switchSessionInternal(newSession.id)
                }
            }
        }
    }

    // ──────────────────── 消息 ────────────────────

    /**
     * 把某次生成的结果写回它自己所属的会话。
     *
     * 生成期间用户可能切换会话或删除消息，列表索引已失效，所以这里用“会话 + 消息 ID”做归属校验：
     * 会话已切换时直接丢弃结果，绝不写入当前会话的内存列表，也不落盘。
     */
    private suspend fun applyAssistantResult(sessionId: String, messageId: String, content: String) {
        if (_currentSessionId.value != sessionId) {
            Log.w(TAG, "会话已切换，丢弃过期生成结果 (session=$sessionId, msg=$messageId)")
            return
        }
        messagesMutex.withLock {
            val cur = _messages.value.toMutableList()
            val idx = cur.indexOfFirst { it.id == messageId }
            if (idx < 0) {
                Log.w(TAG, "生成结果对应的消息已不存在，丢弃 (msg=$messageId)")
                return@withLock
            }
            cur[idx] = cur[idx].copy(content = content)
            _messages.value = cur
            sessionManager.saveMessages(sessionId, cur)
        }
    }

    /** 仅当流式状态仍属于本会话时才清理，避免清掉别人的流式状态 */
    private fun clearStreamingIfOwned(sessionId: String) {
        if (_currentSessionId.value == sessionId) {
            _streamingAiContent.value = ""
            _streamingAiIndex.value = -1
        }
    }

    fun sendMessage() {
        val content = _inputText.value
        if (content.isBlank()) return
        val state = engineState.value
        if (state !is InferenceEngine.State.ModelReady) {
            Log.w(TAG, "引擎未就绪，忽略发送 (state=$state)")
            return
        }
        _inputText.value = ""

        val sessionId = _currentSessionId.value ?: return

        viewModelScope.launch(Dispatchers.Default) {
            val userMsg = Message(content, isUser = true)
            val aiMsg = Message("", isUser = false)
            val historyBeforeTurn: List<Message>
            messagesMutex.withLock {
                val current = _messages.value
                historyBeforeTurn = current
                _messages.value = current + userMsg + aiMsg
            }
            val aiIndex = _messages.value.indexOfLast { it.id == aiMsg.id }

            // 启动流式状态
            _streamingAiIndex.value = aiIndex
            _streamingAiContent.value = ""

            // 首条用户消息 → 自动生成会话标题
            val userMsgCount = _messages.value.count { it.isUser }
            if (userMsgCount == 1) {
                val title = content.take(SESSION_TITLE_MAX_LENGTH).ifBlank { "新对话" }
                sessionManager.updateTitle(sessionId, title)
                _sessions.value = sessionManager.loadSessions()
            }

            // 保存用户消息
            sessionManager.saveMessages(sessionId, _messages.value)

            // 冷启动 / 换模型后首次发消息：先把磁盘历史重放进 KV Cache，再发本轮消息
            try {
                ensureNativeContext(sessionId, historyBeforeTurn)
            } catch (e: Exception) {
                Log.e(TAG, "重建原生上下文失败，将以空上下文继续", e)
            }

            try {
                engine.sendUserPrompt(content)
                    .collect { token ->
                        // 只更新流式状态，不拷贝消息列表
                        _streamingAiContent.value += token
                    }

                // 流式完成：按消息 ID 写回（会话已切换则自动丢弃）
                val finalContent = _streamingAiContent.value
                applyAssistantResult(sessionId, aiMsg.id, finalContent)
            } catch (e: Exception) {
                Log.e(TAG, "生成失败", e)
                val errorContent = _streamingAiContent.value.ifEmpty { "[生成错误]" }
                applyAssistantResult(sessionId, aiMsg.id, errorContent)
            } finally {
                clearStreamingIfOwned(sessionId)
            }
        }
    }

    /** 重命名会话 */
    fun renameSession(id: String, newTitle: String) {
        if (newTitle.isBlank()) return
        viewModelScope.launch(Dispatchers.Default) {
            sessionManager.updateTitle(id, newTitle)
            _sessions.value = sessionManager.loadSessions()
        }
    }

    fun stopGeneration() {
        engine.stopGeneration()
    }

    fun clearConversation() {
        val sessionId = _currentSessionId.value ?: return
        engine.stopGeneration()
        multimodalEngine.stopGeneration()
        _streamingAiContent.value = ""
        _streamingAiIndex.value = -1

        // 重置该会话的 KV Cache
        sessionsWithNativeContext.remove(sessionId)
        sessionSeqMap[sessionId]?.let { seqId ->
            engine.resetSeqId(seqId)
        }

        val clearedMessages = _messages.value
        viewModelScope.launch(Dispatchers.Default) {
            messagesMutex.withLock {
                _messages.value = emptyList()
                sessionManager.saveMessages(sessionId, emptyList())
            }
            // 清空对话时同步清理全部附件，避免孤儿文件
            clearedMessages.forEach { multimodalStorage.deleteAttachments(it.id) }
        }
    }

    fun updateInputText(text: String) {
        _inputText.value = text
    }

    /** 删除指定消息并持久化（同时清理该消息的附件） */
    fun deleteMessage(messageId: String) {
        val sessionId = _currentSessionId.value ?: return
        viewModelScope.launch(Dispatchers.Default) {
            messagesMutex.withLock {
                val cur = _messages.value.toMutableList()
                cur.removeAll { it.id == messageId }
                _messages.value = cur
                sessionManager.saveMessages(sessionId, cur)
            }
            // 附件元数据与图片文件不再有引用，一并删除，避免孤儿文件
            multimodalStorage.deleteAttachments(messageId)
        }
    }

    // ──────────────────── 多模态消息 ────────────────────

    fun addAttachment(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val path = multimodalStorage.cacheFromUri(uri.toString())
            if (path == null) {
                Log.e(TAG, "图片缓存失败，无法添加附件: $uri")
                return@launch
            }
            Log.i(TAG, "附件已缓存: $path (来源: $uri)")
            val att = Attachment(uri.toString(), Attachment.Type.IMAGE, path)
            _pendingAttachments.value += att
        }
    }

    fun removeAttachment(uri: String) {
        _pendingAttachments.value = _pendingAttachments.value.filter { it.uri != uri }
    }

    fun clearAttachments() {
        _pendingAttachments.value = emptyList()
    }

    fun sendMultimodalMessage() {
        val content = _inputText.value
        val attachments = _pendingAttachments.value
        if (content.isBlank() && attachments.isEmpty()) return

        val sessionId = _currentSessionId.value ?: return
        val state = multimodalEngineState.value
        val engineReady = state is MultimodalEngine.State.Ready

        if (!engineReady) {
            Log.w(TAG, "多模态引擎未就绪 (state=$state)，显示错误提示")
        }

        // 清空输入和附件
        _inputText.value = ""
        _pendingAttachments.value = emptyList()

        val imagePaths = attachments.mapNotNull { it.localPath }
        Log.i(TAG, "发送多模态消息: text='${content.take(30)}', 图片数=${imagePaths.size}, paths=$imagePaths")

        viewModelScope.launch(Dispatchers.Default) {
            // 始终添加用户消息和 AI 回复占位符
            val userMsg = Message(content, isUser = true)
            val aiMsg = Message("", isUser = false)
            messagesMutex.withLock {
                val current = _messages.value
                _messages.value = current + userMsg + aiMsg
            }
            val aiIndex = _messages.value.indexOfLast { it.id == aiMsg.id }

            // 保存附件元数据
            multimodalStorage.saveAttachments(userMsg.id, attachments)

            // 首条消息 → 自动生成标题
            val titleText = content.ifBlank { "[图片]" }
            val userMsgCount = _messages.value.count { it.isUser }
            if (userMsgCount == 1) {
                val title = titleText.take(SESSION_TITLE_MAX_LENGTH)
                sessionManager.updateTitle(sessionId, title)
                _sessions.value = sessionManager.loadSessions()
            }

            // 持久化用户消息
            sessionManager.saveMessages(sessionId, _messages.value)

            // 如果引擎未就绪，显示错误并返回
            if (!engineReady) {
                applyAssistantResult(
                    sessionId,
                    aiMsg.id,
                    "[多模态引擎未加载模型，请先在模型管理中加载多模态模型和 mmproj 文件]",
                )
                return@launch
            }

            try {
                // 允许纯图片消息（空文本 + 图片）
                val promptText = content.ifBlank { "Please describe this image." }

                // 启动流式状态
                _streamingAiIndex.value = aiIndex
                _streamingAiContent.value = ""

                multimodalEngine.sendMultimodalPrompt(promptText, imagePaths)
                    .collect { token ->
                        _streamingAiContent.value += token
                    }

                // 流式完成：按消息 ID 写回（会话已切换则自动丢弃）
                val finalContent = _streamingAiContent.value
                applyAssistantResult(sessionId, aiMsg.id, finalContent)
            } catch (e: Exception) {
                Log.e(TAG, "多模态生成失败", e)
                val errorContent = _streamingAiContent.value.ifEmpty { "[生成错误: ${e.message}]" }
                applyAssistantResult(sessionId, aiMsg.id, errorContent)
            } finally {
                clearStreamingIfOwned(sessionId)
            }
        }
    }

    /** 由 Activity 的 ActivityResultCallback 调用，选择多模态模型文件 */
    fun onMmModelPicked(uri: Uri) {
        _mmModelUri.value = uri
        Log.i(TAG, "已选择多模态模型: $uri")
    }

    /** 由 Activity 的 ActivityResultCallback 调用，选择 mmproj 文件 */
    fun onMmprojPicked(uri: Uri) {
        _mmMmprojUri.value = uri
        Log.i(TAG, "已选择 mmproj: $uri")
    }

    /**
     * 加载已选择的多模态模型。
     *
     * 模型与 mmproj 都先经由 [ModelManager] 导入应用私有目录（同名同大小复用），
     * 不再像旧实现那样每次把数 GB 文件复制进 24h 就会过期的缓存目录。
     */
    fun loadSelectedMmModel() {
        val modelUri = _mmModelUri.value ?: return
        val mmprojUri = _mmMmprojUri.value ?: return

        viewModelScope.launch(Dispatchers.IO) {
            _isMmResolving.value = true
            try {
                val modelFile = importModelFile(modelUri, subDir = null)
                if (modelFile == null) {
                    _mmLoadError.value = "无法导入模型文件，请重新选择"
                    return@launch
                }
                val mmprojFile = importModelFile(mmprojUri, subDir = "mmproj")
                if (mmprojFile == null) {
                    _mmLoadError.value = "无法导入 mmproj 文件，请重新选择"
                    return@launch
                }
                multimodalEngine.loadModel(modelFile.absolutePath, mmprojFile.absolutePath)
                Log.i(TAG, "多模态模型加载完成: ${modelFile.absolutePath} + ${mmprojFile.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "加载多模态模型失败", e)
                _mmLoadError.value = "加载失败: ${e.message ?: "未知错误"}"
            } finally {
                _isMmResolving.value = false
            }
        }
    }

    /** 把用户选择的 URI 导入 models/（可指定子目录），同名同大小已存在时直接复用 */
    private suspend fun importModelFile(uri: Uri, subDir: String?): java.io.File? =
        withContext(Dispatchers.IO) {
            try {
                val displayName = resolveFileName(uri) ?: "model_${System.currentTimeMillis()}.gguf"
                val nameNoExt = displayName.removeSuffix(".gguf")
                val targetName = if (subDir == null) nameNoExt else "$nameNoExt.mmproj"
                modelManager.importModel(getApplication(), uri, targetName, subDir)
            } catch (e: Exception) {
                Log.e(TAG, "导入模型文件失败: $uri", e)
                null
            }
        }

    fun stopMultimodalGeneration() {
        multimodalEngine.stopGeneration()
    }

    suspend fun getAttachmentsForMessage(messageId: String): List<Attachment> {
        return multimodalStorage.loadAttachments(messageId)
    }

    // ──────────────────── 内部方法 ────────────────────

    private suspend fun loadModelFile(file: java.io.File) {
        withContext(Dispatchers.IO) {
            try {
                engine.loadModel(file.absolutePath)
                modelManager.setCurrentModelName(file.nameWithoutExtension)
                // 模型（重）加载后原生 KV 全部失效，清空上下文标记并激活当前会话 seq
                sessionsWithNativeContext.clear()
                _currentSessionId.value?.let { sid -> engine.switchSeqId(getOrCreateSeqId(sid)) }
                // 每次加载都注入统一的系统提示词；失败时降级为"无系统提示词"，不影响对话
                try {
                    engine.setSystemPrompt(DEFAULT_SYSTEM_PROMPT)
                } catch (e: Exception) {
                    Log.w(TAG, "设置系统提示词失败，将以无系统提示词继续", e)
                }
                _modelError.value = null
            } catch (e: Exception) {
                Log.e(TAG, "加载模型失败: ${file.name}", e)
                _modelError.value = "加载模型失败：${e.message ?: file.name}"
            }
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        return getApplication<Application>().contentResolver.query(
            uri, null, null, null, null
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIdx >= 0 && cursor.moveToFirst()) cursor.getString(nameIdx) else null
        }
    }

    // ──────────────────── 生命周期 ────────────────────

    override fun onCleared() {
        super.onCleared()
        // 保存当前会话 ID
        _currentSessionId.value?.let { sessionManager.saveCurrentSessionId(it) }
        engine.cleanUp()
        engine.destroy()
        // 清理多模态引擎
        multimodalEngine.cleanUp()
        multimodalEngine.destroy()
    }
}
