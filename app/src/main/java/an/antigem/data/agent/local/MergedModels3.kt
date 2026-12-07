package an.antigem.data.agent.local

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Merged from LocalAgentPreferences.kt
/**
 * How the Local agent (on-device models) chats. A null sampling value means "the model's own default" (from Google's
 * model list). The context size of each model is kept by the bridge (it is also OpenCode's), see LocalLlmBridgeClient.
 */
data class LocalChatSettings(
    /** What the model reads before every chat. Nothing else is added: no app context, no memory, no tools. */
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    /** Randomness, 0 (focused) … 2 (wild). */
    val temperature: Double? = null,
    /** Each word is picked from the K likeliest ones. */
    val topK: Int? = null,
    /** Each word is picked from the likeliest ones that together reach P. */
    val topP: Double? = null,
    /** Longest answer in tokens; 0 = until the context is full. */
    val maxOutput: Int = 2048,
    /** Let a model that can (Gemma 4) reason before it answers. */
    val thinking: Boolean = false,
    /** Summarize older messages by itself when the chat fills [compactAtPercent] of the context. */
    val autoCompact: Boolean = true,
    val compactAtPercent: Int = 80
) {
    companion object {
        const val DEFAULT_SYSTEM_PROMPT = "You are a helpful assistant running on the user's phone. Answer clearly and concisely."
    }
}

class LocalAgentPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("local_agent_prefs", Context.MODE_PRIVATE)

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    /** The model id for new chats (blank = the first downloaded one). */
    val model: StateFlow<String> = _model.asStateFlow()

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<LocalChatSettings> = _settings.asStateFlow()

    private fun read() = LocalChatSettings(
        systemPrompt = prefs.getString(KEY_SYSTEM, null) ?: LocalChatSettings.DEFAULT_SYSTEM_PROMPT,
        temperature = prefs.getFloat(KEY_TEMPERATURE, -1f).takeIf { it >= 0f }?.toDouble(),
        topK = prefs.getInt(KEY_TOP_K, -1).takeIf { it > 0 },
        topP = prefs.getFloat(KEY_TOP_P, -1f).takeIf { it > 0f }?.toDouble(),
        maxOutput = prefs.getInt(KEY_MAX_OUTPUT, 2048),
        thinking = prefs.getBoolean(KEY_THINKING, false),
        autoCompact = prefs.getBoolean(KEY_AUTO_COMPACT, true),
        compactAtPercent = prefs.getInt(KEY_COMPACT_AT, 80)
    )

    fun setModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _model.value = id
    }

    fun update(change: (LocalChatSettings) -> LocalChatSettings) {
        val s = change(_settings.value)
        prefs.edit()
            .putString(KEY_SYSTEM, s.systemPrompt)
            .putFloat(KEY_TEMPERATURE, s.temperature?.toFloat() ?: -1f)
            .putInt(KEY_TOP_K, s.topK ?: -1)
            .putFloat(KEY_TOP_P, s.topP?.toFloat() ?: -1f)
            .putInt(KEY_MAX_OUTPUT, s.maxOutput)
            .putBoolean(KEY_THINKING, s.thinking)
            .putBoolean(KEY_AUTO_COMPACT, s.autoCompact)
            .putInt(KEY_COMPACT_AT, s.compactAtPercent.coerceIn(50, 95))
            .apply()
        _settings.value = s.copy(compactAtPercent = s.compactAtPercent.coerceIn(50, 95))
    }

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_SYSTEM = "system_prompt"
        private const val KEY_TEMPERATURE = "temperature"
        private const val KEY_TOP_K = "top_k"
        private const val KEY_TOP_P = "top_p"
        private const val KEY_MAX_OUTPUT = "max_output"
        private const val KEY_THINKING = "thinking"
        private const val KEY_AUTO_COMPACT = "auto_compact"
        private const val KEY_COMPACT_AT = "compact_at"

        @Volatile private var instance: LocalAgentPreferences? = null

        /** One instance for the app (the chat backend and Settings share it). */
        fun get(context: Context): LocalAgentPreferences =
            instance ?: synchronized(this) { instance ?: LocalAgentPreferences(context).also { instance = it } }
    }
}

// Merged from LocalChatStore.kt
/** One message of a Local chat. [role]: "user", "assistant", or "summary" (a compaction: what replaced the older ones). */
@Serializable
data class LocalMessage(
    val id: String,
    val role: String,
    val content: String,
    val thought: String? = null,
    /** User: images sent with it (JPEG copies in the app's files, see [LocalChatStore.saveImage]). */
    val images: List<String> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    /** Assistant: tokens of the conversation after this answer, and how long it took. */
    val totalTokens: Int = 0,
    val outputTokens: Int = 0,
    val durationMs: Long = 0,
    /** Assistant: the model that wrote it; an answer that ended with an error says so. */
    val modelId: String? = null,
    val error: Boolean = false
)

/**
 * A Local chat as saved on the phone. The model sees [systemPrompt-from-settings] + the last "summary" message (if
 * any) + the user and assistant messages after it; everything before stays only for reading.
 */
@Serializable
data class LocalChat(
    val id: String,
    val title: String,
    val modelId: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val archived: Boolean = false,
    val messages: List<LocalMessage> = emptyList(),
    /** Tokens the model's conversation held after the last answer (0 = not known yet). */
    val lastTokens: Int = 0
) {
    /** Index of the last compaction summary, or -1. */
    val summaryIndex: Int get() = messages.indexOfLast { it.role == "summary" }

    /** What the model sees: the summary (if any) and the user / assistant messages after it, without failed answers. */
    fun visible(): Pair<String?, List<LocalMessage>> {
        val i = summaryIndex
        val summary = if (i >= 0) messages[i].content else null
        return summary to messages.drop(i + 1).filter { (it.role == "user" || it.role == "assistant") && !it.error }
    }
}

/** Local chats, one JSON file each in the app's private files (nothing leaves the phone). */
class LocalChatStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "local_chats").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun file(id: String) = File(dir, id.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".json")

    fun list(): List<LocalChat> = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { f -> runCatching { json.decodeFromString(LocalChat.serializer(), f.readText()) }.getOrNull() }
        .sortedByDescending { it.updatedAt }

    fun load(id: String): LocalChat? = file(id).takeIf { it.isFile }?.let { f ->
        runCatching { json.decodeFromString(LocalChat.serializer(), f.readText()) }.getOrNull()
    }

    fun save(chat: LocalChat) {
        val f = file(chat.id)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(json.encodeToString(LocalChat.serializer(), chat))
        tmp.renameTo(f)
    }

    fun delete(id: String) {
        load(id)?.messages?.flatMap { it.images }?.forEach { File(it).delete() }
        file(id).delete()
    }

    private val mediaDir = File(dir, "media").apply { mkdirs() }

    /** Keeps an image the user sent (shrunk to at most 1536 px, JPEG) and returns its path; null when it can't be read. */
    fun saveImage(bytes: ByteArray): String? {
        var bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val scale = 1536f / maxOf(bmp.width, bmp.height)
        if (scale < 1f) bmp = android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        val f = File(mediaDir, java.util.UUID.randomUUID().toString() + ".jpg")
        return runCatching {
            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            f.absolutePath
        }.getOrNull()
    }
}
