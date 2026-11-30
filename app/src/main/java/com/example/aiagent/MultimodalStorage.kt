package com.example.aiagent

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 多模态附件的独立存储层。
 *
 * 与 SessionManager 完全隔离，不影响现有的纯文本消息持久化。
 *
 * 文件结构：
 * ```
 * filesDir/multimodal/
 *   ├── {messageId}_attachments.json  ← 附件元数据
 *   └── cache/                        ← 图片缓存副本
 *       └── {hash}.jpg
 * ```
 */
class MultimodalStorage(context: Context) {

    private val appContext = context.applicationContext
    private val baseDir = File(appContext.filesDir, "multimodal").also { it.mkdirs() }

    /** 消息图片的持久化目录：与消息生命周期一致，不参与过期清理 */
    private val imagesDir = File(baseDir, "images").also { it.mkdirs() }

    /** 临时缓存目录：旧版本把用户图片也存在这里，现在仅用于清理历史遗留文件 */
    private val cacheDir = File(baseDir, "cache").also { it.mkdirs() }
    private val mutex = Mutex()

    /**
     * 保存消息的附件元数据。
     *
     * @param messageId 关联的消息 ID
     * @param attachments 附件列表
     */
    suspend fun saveAttachments(messageId: String, attachments: List<Attachment>) =
        withContext(Dispatchers.IO) {
            if (attachments.isEmpty()) return@withContext
            mutex.withLock {
                try {
                    val file = File(baseDir, "${messageId}_attachments.json")
                    val array = JSONArray()
                    attachments.forEach { att ->
                        array.put(JSONObject().apply {
                            put(KEY_URI, att.uri)
                            put(KEY_TYPE, att.type.name)
                            put(KEY_LOCAL_PATH, att.localPath ?: "")
                        })
                    }
                    file.writeText(array.toString())
                } catch (e: Exception) {
                    Log.e(TAG, "保存附件失败: $messageId", e)
                }
            }
        }

    /**
     * 加载消息的附件元数据。
     */
    suspend fun loadAttachments(messageId: String): List<Attachment> =
        withContext(Dispatchers.IO) {
            val file = File(baseDir, "${messageId}_attachments.json")
            if (!file.exists()) return@withContext emptyList()
            try {
                val json = file.readText()
                val array = JSONArray(json)
                List(array.length()) { i ->
                    val obj = array.getJSONObject(i)
                    Attachment(
                        uri = obj.getString(KEY_URI),
                        type = Attachment.Type.valueOf(obj.getString(KEY_TYPE)),
                        localPath = if (obj.has(KEY_LOCAL_PATH)) obj.getString(KEY_LOCAL_PATH).takeIf { it.isNotEmpty() } else null
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "加载附件失败: $messageId", e)
                emptyList()
            }
        }

    /**
     * 删除消息的附件（含图片文件）。
     */
    suspend fun deleteAttachments(messageId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                val file = File(baseDir, "${messageId}_attachments.json")
                if (file.exists()) {
                    // 先按元数据删除引用的图片，再删元数据本身
                    runCatching {
                        JSONArray(file.readText()).let { array ->
                            List(array.length()) { i -> array.getJSONObject(i) }
                                .mapNotNull { it.optString(KEY_LOCAL_PATH).takeIf { p -> p.isNotEmpty() } }
                                .forEach { path -> deleteLocalFile(path) }
                        }
                    }.onFailure { Log.w(TAG, "解析附件元数据失败: $messageId", it) }
                    file.delete()
                }
            } catch (e: Exception) {
                Log.e(TAG, "删除附件元数据失败: $messageId", e)
            }
        }
    }

    /** 只删除应用自己目录下的文件，避免误删外部路径 */
    private fun deleteLocalFile(path: String) {
        val f = File(path)
        if (f.exists() && f.absolutePath.startsWith(baseDir.absolutePath)) {
            if (f.delete()) Log.d(TAG, "已删除附件文件: ${f.name}")
        }
    }

    /**
     * 将 content:// URI 复制到本地持久目录，返回本地路径。
     *
     * 用户消息里的图片必须长期可用，因此写入 images/ 而不是 cache/；
     * 过期清理只针对历史遗留的 cache/ 目录。
     *
     * @param uriString content:// URI
     * @return 本地缓存文件路径，失败返回 null
     */
    suspend fun cacheFromUri(uriString: String): String? = withContext(Dispatchers.IO) {
        try {
            val uri = android.net.Uri.parse(uriString)
            val ext = when {
                uriString.endsWith(".png", true)  -> ".png"
                uriString.endsWith(".webp", true) -> ".webp"
                uriString.endsWith(".gif", true)  -> ".gif"
                else -> ".jpg"
            }
            val cacheFile = File(imagesDir, "${System.nanoTime()}$ext")

            val inputStream = appContext.contentResolver.openInputStream(uri)
            if (inputStream == null) {
                Log.e(TAG, "openInputStream 返回 null，无法读取 URI: $uriString")
                return@withContext null
            }
            inputStream.use { input ->
                FileOutputStream(cacheFile).use { output ->
                    input.copyTo(output)
                }
            }
            // 确认文件存在且不为空
            if (!cacheFile.exists() || cacheFile.length() == 0L) {
                Log.e(TAG, "缓存文件为空或不存在: ${cacheFile.absolutePath}")
                if (cacheFile.exists()) cacheFile.delete()
                return@withContext null
            }
            Log.i(TAG, "图片已缓存: ${cacheFile.absolutePath} (${cacheFile.length()} bytes)")
            cacheFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "缓存文件失败: $uriString", e)
            null
        }
    }

    /**
     * 清理旧版遗留的临时缓存（cache/ 目录中超过 24 小时的文件）。
     * 注意：images/ 是消息图片的持久化目录，不参与清理，否则历史消息会变成空白。
     * 在应用启动时调用，避免旧缓存无限增长。
     */
    suspend fun cleanExpiredCache(maxAgeMs: Long = 24 * 60 * 60 * 1000L) = withContext(Dispatchers.IO) {
        try {
            val now = System.currentTimeMillis()
            cacheDir.listFiles()?.forEach { file ->
                if (file.isFile && (now - file.lastModified()) > maxAgeMs) {
                    file.delete()
                    Log.d(TAG, "已清理过期缓存: ${file.name}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "清理缓存失败", e)
        }
    }

    /**
     * 获取缓存目录当前大小（字节）。
     */
    suspend fun getCacheSize(): Long = withContext(Dispatchers.IO) {
        cacheDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    companion object {
        private const val TAG = "MultimodalStorage"
        private const val KEY_URI = "uri"
        private const val KEY_TYPE = "type"
        private const val KEY_LOCAL_PATH = "localPath"
    }
}
