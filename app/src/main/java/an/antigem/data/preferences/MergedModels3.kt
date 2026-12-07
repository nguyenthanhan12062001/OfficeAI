package an.antigem.data.preferences

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// Merged from PinnedChats.kt
/**
 * Chats pinned to the top of the chat list. App level: only the conversation ids are kept here (ids are unique across
 * agents), so pinning works the same for Antigravity, Claude Code, OpenCode, Codex and Jarvis chats without any agent
 * knowing about it.
 */
object PinnedChats {
    private const val KEY = "pinned_ids"
    private var sp: SharedPreferences? = null
    private val _ids = MutableStateFlow<Set<String>>(emptySet())
    val ids: StateFlow<Set<String>> = _ids

    /** Loads the saved pins once; safe to call again. */
    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("pinned_chats", Context.MODE_PRIVATE)
        sp = p
        _ids.value = p.getStringSet(KEY, emptySet())?.toSet() ?: emptySet()
    }

    fun isPinned(id: String): Boolean = id in _ids.value

    fun setPinned(id: String, pinned: Boolean) {
        if (id.isBlank()) return
        val next = if (pinned) _ids.value + id else _ids.value - id
        if (next == _ids.value) return
        _ids.value = next
        sp?.edit()?.putStringSet(KEY, next)?.apply()
    }
}

// Merged from ReplyCostSetting.kt
/**
 * Whether a reply's stats pill also shows what the reply cost (Settings → Appearance, under "Show message stats"; off
 * by default). The reply's details sheet shows the cost either way. App level and read straight by the pill (nothing to
 * hand down through the chat screen), like [PinnedChats].
 */
object ReplyCostSetting {
    private const val KEY = "show_reply_cost"
    private var sp: SharedPreferences? = null
    private val _show = MutableStateFlow(false)
    val show: StateFlow<Boolean> = _show

    /** Loads the saved choice once (the app's start-up prefs file, already read by then); safe to call again. */
    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("anti_gem_sync_prefs", Context.MODE_PRIVATE)
        sp = p
        _show.value = p.getBoolean(KEY, false)
    }

    fun set(show: Boolean) {
        if (show == _show.value) return
        _show.value = show
        sp?.edit()?.putBoolean(KEY, show)?.apply()
    }
}
