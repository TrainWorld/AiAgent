# AIAgent 架构图

> 基于仓库源码绘制，使用 Mermaid 语法（GitHub 原生支持渲染）。
> 源码依据：PROJECT.md 与 app/、lib/ 模块实际实现。

---

## 1. 整体分层架构

```mermaid
graph TB
    subgraph UI["UI 层 · Jetpack Compose"]
        MA[MainActivity]
        C1[MessageBubble]
        C2[ModelListContent]
        C3[SessionDrawerContent]
        C4[StatusBanner]
    end

    subgraph VM["ViewModel 层"]
        VM[ChatViewModel<br/>StateFlow + Mutex]
    end

    subgraph BIZ["业务层"]
        SM[SessionManager<br/>多会话持久化]
        MM[ModelManager<br/>模型文件管理]
        MS[MultimodalStorage<br/>附件缓存]
    end

    subgraph ENGINE["引擎层 · lib 模块"]
        IC[InferenceEngineImpl]
        MC[MultimodalEngineImpl]
        AG[AgentEngine]
        GGUF[GgufMetadataReaderImpl]
    end

    subgraph NATIVE["Native 层 · C++"]
        CP1[ai_chat.cpp]
        CP2[multimodal.cpp]
        LLAMA[llama.cpp]
    end

    MA --> VM
    VM --> SM
    VM --> MM
    VM --> MS
    VM --> IC
    VM --> MC
    VM --> AG
    MM --> GGUF
    IC --> CP1
    MC --> CP2
    CP1 --> LLAMA
    CP2 --> LLAMA
```

---

## 2. 纯文本对话数据流

```mermaid
sequenceDiagram
    participant U as 用户
    participant UI as MainActivity
    participant VM as ChatViewModel
    participant E as InferenceEngine
    participant N as llama.cpp

    U->>UI: 输入并发送
    UI->>VM: sendMessage()
    VM->>VM: 添加用户消息 / 生成会话标题
    VM->>E: sendUserPrompt()
    E->>N: 推理
    loop 每个 token
        N-->>E: token
        E-->>VM: Flow<String>
        VM->>VM: _streamingAiContent 更新（不拷贝列表）
        VM-->>UI: derivedStateOf 合并显示
        UI->>UI: snapshotFlow → 自动滚动
    end
    VM->>VM: copy(content=final) 写回 _messages
```

---

## 3. 多模态对话数据流

```mermaid
sequenceDiagram
    participant U as 用户
    participant VM as ChatViewModel
    participant ST as MultimodalStorage
    participant ME as MultimodalEngine
    participant JNI as multimodal.cpp

    U->>VM: 图片 + 文本
    VM->>ST: cacheFromUri() 缓存图片
    ST-->>VM: 本地路径
    VM->>ST: saveAttachments() 持久化元数据
    VM->>ME: sendMultimodalPrompt(prompt, imagePaths)
    ME->>JNI: 图片编码 + 视觉 token
    JNI-->>ME: 流式 token
    ME-->>VM: Flow<String>
    VM-->>VM: 独立流式状态更新
```

---

## 4. 引擎状态机

```mermaid
stateDiagram-v2
    [*] --> Uninitialized
    Uninitialized --> Initializing: initialize()
    Initializing --> Initialized
    Initialized --> LoadingModel: loadModel()
    LoadingModel --> ModelReady
    ModelReady --> ProcessingSystemPrompt
    ModelReady --> ProcessingUserPrompt
    ProcessingSystemPrompt --> Generating
    ProcessingUserPrompt --> Generating
    Generating --> ModelReady: 生成完成
    Generating --> Generating: stopGeneration()
    ModelReady --> UnloadingModel: cleanUp()
    UnloadingModel --> Initialized
    Initialized --> Error: 异常
    LoadingModel --> Error: 异常
    Generating --> Error: 异常
    Error --> Initialized: cleanUp()
```

---

## 5. 模型加载与去重

```mermaid
flowchart TD
    A[用户选择 GGUF 文件] --> B[onModelPicked()]
    B --> C[ModelManager.importModel()]
    C --> D{同名同大小?}
    D -- 是 --> E[跳过拷贝<br/>返回现有文件]
    D -- 否 --> F[拷贝到 filesDir/models/]
    F --> G[SharedPreferences<br/>记录 current_model_name]
    G --> H[ChatViewModel.loadModelFile()]
    H --> I[InferenceEngine.loadModel()]
    I --> J[JNI → llama.cpp]
```

---

## 6. 会话切换与上下文隔离（seq_id 机制）

```mermaid
sequenceDiagram
    participant VM as ChatViewModel
    participant E as InferenceEngine
    participant N as llama.cpp Native

    Note over VM: 用户切换到会话 B
    VM->>E: stopGeneration()（若生成中）
    VM->>SM: 保存会话 A 消息
    VM->>E: switchSession(seq_id_B)
    E->>N: 切换活跃 seq_id（不卸载模型）
    N-->>E: KV Cache 已隔离
    E-->>VM: 就绪
    VM->>SM: 加载会话 B 消息
```

---

## 7. 推理参数动态生效链路

```mermaid
flowchart LR
    UI[BottomSheet<br/>Slider + FilterChip] --> VM[ChatViewModel<br/>InferenceParams]
    VM --> SP[(SharedPreferences<br/>ai_agent_inference_params)]
    VM --> JNI[JNI setInferenceParams]
    JNI --> CPP[C++ 全局变量]
    CPP --> SAMPLER[重建 sampler<br/>温度立即生效]
    VM --> MC[MultimodalEngine.setParams]
    MC --> CP2[multimodal.cpp]
```

---

## 8. 文件存储结构

```mermaid
graph TD
    FD[filesDir/] --> M[models/]
    FD --> S[sessions/]
    FD --> MM[multimodal/]

    M --> M1[model_a.gguf]
    M --> M2[mmproj/model_b.mmproj]

    S --> S1[sessions_index.json]
    S --> S2[uuid-1.json]
    S --> S3[uuid-2.json]

    MM --> MM1[messageId_attachments.json]
    MM --> MM2[cache/nanotime.jpg]
```

---

## 9. 并发与线程模型

```mermaid
graph LR
    MAIN[主线程<br/>Compose 渲染] --> DEFAULT[Dispatchers.Default<br/>ViewModel 业务]
    DEFAULT --> IO[Dispatchers.IO<br/>文件 IO / 模型加载]
    IO --> SERIAL[limitedParallelism 1<br/>引擎操作串行]
    MUTEX1[messagesMutex<br/>保护消息列表]
    MUTEX2[SessionManager.mutex<br/>保护索引写入]
    DEFAULT --> MUTEX1
    IO --> MUTEX2
```

---

## 10. GGUF 元数据解析

```mermaid
flowchart TD
    A[InputStream] --> B[校验 Magic + Version]
    B --> C[读取 KV 对<br/>类型安全解析]
    C --> D{general.architecture}
    D -- 存在 --> E[按架构名解析<br/>attention/rope/experts]
    D -- 缺失 --> F[默认 llama]
    E --> G[GgufMetadata<br/>强类型树]
    F --> G
    G --> H[全部 KV 保留在<br/>allMetadata]
```
