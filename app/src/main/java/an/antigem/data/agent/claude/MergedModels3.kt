package an.antigem.data.agent.claude

import an.antigem.domain.model.AgentKind
import an.antigem.domain.model.QuotaGroup
import an.antigem.domain.model.QuotaWindowUi
import an.antigem.domain.model.resolveQuotaGroup
import an.antigem.i18n.L
import android.content.Context
import androidx.compose.ui.graphics.Color
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString

// Merged from ClaudePreferences.kt
/** App-side Claude Code options (Claude's own options live in its settings.json, edited through the bridge). */
class ClaudePreferences(context: Context) {
    private val prefs = context.getSharedPreferences("claude_code_prefs", Context.MODE_PRIVATE)

    private val _voiceLanguage = MutableStateFlow(prefs.getString(KEY_VOICE_LANGUAGE, "en") ?: "en")
    val voiceLanguage: StateFlow<String> = _voiceLanguage.asStateFlow()

    private val _newChatAgent = MutableStateFlow(
        runCatching { AgentKind.valueOf(prefs.getString(KEY_NEW_CHAT_AGENT, AgentKind.AGY.name)!!) }.getOrDefault(AgentKind.AGY)
    )
    val newChatAgent: StateFlow<AgentKind> = _newChatAgent.asStateFlow()

    /** The CLI's last `initialize` info (models, commands), so the model list shows at once on the next launch. */
    fun cachedInfo(): ClaudeInitializeInfo? =
        prefs.getString(KEY_INFO_CACHE, null)?.let { runCatching { ClaudeJson.decodeFromString<ClaudeInitializeInfo>(it) }.getOrNull() }

    fun saveInfo(info: ClaudeInitializeInfo) {
        prefs.edit().putString(KEY_INFO_CACHE, ClaudeJson.encodeToString(info)).apply()
    }

    /** Permission mode new chats start in, as the bridge last reported it (Auto unless set in settings.json). */
    fun cachedDefaultMode(): String = prefs.getString(KEY_DEFAULT_MODE, null) ?: "auto"

    fun saveDefaultMode(mode: String) {
        prefs.edit().putString(KEY_DEFAULT_MODE, mode).apply()
    }

    fun setVoiceLanguage(language: String) {
        prefs.edit().putString(KEY_VOICE_LANGUAGE, language).apply()
        _voiceLanguage.value = language
    }

    fun setNewChatAgent(agent: AgentKind) {
        prefs.edit().putString(KEY_NEW_CHAT_AGENT, agent.name).apply()
        _newChatAgent.value = agent
    }

    /** The provider chip last picked in the model picker ("all", "claude" or "@provider"); null = never picked. */
    fun pickerProvider(): String? = prefs.getString(KEY_PICKER_PROVIDER, null)

    fun setPickerProvider(key: String) {
        prefs.edit().putString(KEY_PICKER_PROVIDER, key).apply()
    }

    private companion object {
        const val KEY_DEFAULT_MODE = "default_permission_mode"
        const val KEY_VOICE_LANGUAGE = "voice_language"
        const val KEY_NEW_CHAT_AGENT = "new_chat_agent"
        const val KEY_INFO_CACHE = "initialize_info_cache"
        const val KEY_PICKER_PROVIDER = "picker_provider"
    }
}

// Merged from ClaudeQuotaGroups.kt
/**
 * Claude's plan limits as quota groups. The 5-hour limit and the weekly limit cover every model ("All models"); a
 * model with its own weekly share (Fable on Max: at most half of the weekly limit) gets its own group, which counts
 * against the 5-hour limit, its own share and the all-models weekly limit.
 */
object ClaudeQuotaGroups {
    const val ALL = "all"

    /** A model's own weekly limit: name ("Fable"), share used (0..1), reset time. */
    data class ScopedLimit(val name: String, val used: Double, val resetsAt: String?)

    /** The per-model weekly limits: `limits[]` rows of kind weekly_scoped, else `model_scoped[]`, else the older fields. */
    fun scopedLimits(rl: ClaudeRateLimits?): List<ScopedLimit> {
        if (rl == null) return emptyList()
        val fromLimits = rl.limits.mapNotNull { e ->
            val name = e.scope?.model?.display_name?.takeIf { it.isNotBlank() }
            if (e.kind == "weekly_scoped" && name != null) ScopedLimit(name, e.percent / 100.0, e.resets_at) else null
        }
        val fromModelScoped = rl.model_scoped.mapNotNull { s ->
            val name = s.display_name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ScopedLimit(name, (s.utilization ?: 0.0) / 100.0, s.resets_at)
        }
        val legacy = listOfNotNull(
            rl.seven_day_opus?.let { ScopedLimit("Opus", (it.utilization ?: 0.0) / 100.0, it.resets_at) },
            rl.seven_day_sonnet?.let { ScopedLimit("Sonnet", (it.utilization ?: 0.0) / 100.0, it.resets_at) }
        )
        val merged = LinkedHashMap<String, ScopedLimit>()
        (fromLimits + fromModelScoped + legacy).forEach { merged.putIfAbsent(it.name.lowercase(Locale.ROOT), it) }
        return merged.values.toList()
    }

    /**
     * The groups for the plan, or none when there are no plan limits (API billing, not loaded yet).
     * [live] (the chat stream's windows, fresher than the cached usage call) wins for the 5h / 7d numbers.
     */
    fun groups(usage: ClaudeUsageInfo?, live: Map<String, ClaudeUnifiedWindow>): List<QuotaGroup> {
        val rl = usage?.rate_limits
        val five = live["five_hour"]?.let { QuotaWindowUi("5h", left(it.utilization), it.resetsAt?.let(::isoUtc)) }
            ?: rl?.five_hour?.let { QuotaWindowUi("5h", left((it.utilization ?: 0.0) / 100.0), it.resets_at) }
        val week = live["seven_day"]?.let { QuotaWindowUi("7d", left(it.utilization), it.resetsAt?.let(::isoUtc)) }
            ?: rl?.seven_day?.let { QuotaWindowUi("7d", left((it.utilization ?: 0.0) / 100.0), it.resets_at) }
        val scoped = scopedLimits(rl)
        if (five == null && week == null && scoped.isEmpty()) return emptyList()
        return listOf(QuotaGroup(ALL, L.agent.claudeQuotaGroups.allModels, five, listOfNotNull(week))) + scoped.map { s ->
            QuotaGroup(
                id = groupId(s.name),
                title = s.name,
                fiveHour = five,
                // its own share first (shown in the header), then the all-models limit it also counts against
                weekly = listOfNotNull(QuotaWindowUi("7d", left(s.used), s.resetsAt), week?.copy(label = "7d all"))
            )
        }
    }

    fun groupId(name: String) = "model:" + name.lowercase(Locale.ROOT)

    /** The group of model [value] ("fable", "claude-fable-5", "opus"…): the user's choice, else by name. */
    fun groupOf(value: String, displayName: String?, groups: List<QuotaGroup>, overrides: Map<String, String>): QuotaGroup? =
        resolveQuotaGroup(groups, value, overrides) { autoGroup(value, displayName, groups) }

    fun autoGroup(value: String, displayName: String?, groups: List<QuotaGroup>): QuotaGroup? {
        val name = "$value ${displayName.orEmpty()}".lowercase(Locale.ROOT)
        return groups.firstOrNull { it.id != ALL && name.contains(it.title.lowercase(Locale.ROOT)) }
            ?: groups.firstOrNull { it.id == ALL }
    }

    private fun left(used: Double) = (1.0 - used).toFloat().coerceIn(0f, 1f)

    private fun isoUtc(epochSeconds: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date(epochSeconds * 1000))
}

// Merged from ClaudeStatus.kt
/**
 * Claude Code health as the UI shows it (status dot, accounts, empty chat). Colors follow AGY's [SystemStatus]
 * palette so both agents read the same way: grey offline, blue checking, purple signed out, green ready, red error.
 */
enum class ClaudeStatus(
    private val labelText: () -> String,
    val colorHex: Long
) {
    /** First status check still running. */
    CHECKING({ L.agent.claudeStatus.checking }, 0xFF3B82F6),

    /** The bridge did not answer. */
    BRIDGE_OFFLINE({ L.agent.claudeStatus.bridgeOffline }, 0xFF9CA3AF),

    /** The running bridge cannot serve Claude (an older binary, or started with Claude turned off): restart it. */
    BRIDGE_OUTDATED({ L.agent.claudeStatus.restartNeeded }, 0xFFF97316),

    /** No `claude` binary on the device. */
    NOT_INSTALLED({ L.agent.claudeStatus.claudeCodeNotFound }, 0xFFF97316),

    /** Installed but not signed in. */
    SIGNED_OUT({ L.agent.claudeStatus.signInRequired }, 0xFFA855F7),

    /** OAuth sign-in in progress. */
    SIGNING_IN({ L.agent.claudeStatus.signingIn }, 0xFF06B6D4),

    READY({ L.agent.claudeStatus.ready }, 0xFF22C55E),

    /** The bridge answered but the check failed (e.g. `claude auth status` crashed). */
    ERROR({ L.agent.claudeStatus.error }, 0xFFEF4444);
    val label: String get() = labelText()

    val dotColor: Color
        get() = Color(colorHex)

    /** Messages can go out; the CLI itself reports anything the status check could not see. */
    val canSend: Boolean
        get() = this == READY || this == CHECKING || this == ERROR

    /** Something on the device has to change first (bridge, install), so sending would only fail. */
    val isBlocking: Boolean
        get() = this == BRIDGE_OFFLINE || this == BRIDGE_OUTDATED || this == NOT_INSTALLED
}
