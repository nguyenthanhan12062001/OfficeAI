package an.antigem.data.agent

import an.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Merged from AgentPreferences.kt
/**
 * Which agents the app runs. Antigravity is on and Claude Code off until the user picks on first launch; at least
 * one always stays on. The bridge is started with the matching flags (see [bridgeFlags]).
 */
class AgentPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(read(prefs))
    val enabled: StateFlow<Set<AgentKind>> = _enabled.asStateFlow()

    private val _hasChosen = MutableStateFlow(prefs.getBoolean(KEY_CHOSEN, false))
    /** The first-launch agent choice was made. */
    val hasChosen: StateFlow<Boolean> = _hasChosen.asStateFlow()

    /** Saves the agent selection (ignored when empty). */
    fun setEnabled(agents: Set<AgentKind>) {
        if (agents.isEmpty()) return
        prefs.edit().apply {
            AgentKind.entries.forEach { putBoolean(key(it), it in agents) }
            putBoolean(KEY_CHOSEN, true)
        }.apply()
        _enabled.value = agents
        _hasChosen.value = true
    }

    companion object {
        private const val PREFS = "agent_prefs"
        private const val KEY_CHOSEN = "agents_chosen"

        private fun key(agent: AgentKind) = "enabled_" + agent.name.lowercase()

        private fun default(agent: AgentKind) = agent == AgentKind.AGY

        private fun read(prefs: android.content.SharedPreferences): Set<AgentKind> =
            AgentKind.entries.filter { prefs.getBoolean(key(it), default(it)) }.toSet().ifEmpty { setOf(AgentKind.AGY) }

        /** The first-launch agent choice was made, read synchronously (the server does not start before it). */
        fun hasChosenSync(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CHOSEN, false)

        /** Enabled agents, read synchronously (bridge launch). */
        fun enabledSync(context: Context): Set<AgentKind> =
            read(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

        /** Bridge flags that keep a disabled agent from running at all. */
        fun bridgeFlags(context: Context): String {
            val enabled = enabledSync(context)
            return buildString {
                if (AgentKind.AGY !in enabled) append(" --no-hub")
                if (AgentKind.CLAUDE !in enabled) append(" --no-claude")
                if (AgentKind.OPENCODE !in enabled) append(" --no-opencode")
                if (AgentKind.CODEX !in enabled) append(" --no-codex")
                if (AgentKind.DSH !in enabled) append(" --no-dsh")
            }
        }
    }
}

// Merged from HiddenChats.kt
/**
 * Agent chats that belong to Teams (docs/teams/06-notifications.md § Step 1). Every native chat a team member works in
 * is a [team] chat: the generic chat alerts, the completion buzz and the pet never react to it (Teams has its own
 * attention rules). Most of them are also kept out of the chat list; only the DMs the user opened with a member
 * ([listed]) stay in it.
 */
object HiddenChats {
    private val _team = MutableStateFlow<Set<String>>(emptySet())
    private val _hiddenFromList = MutableStateFlow<Set<String>>(emptySet())

    /** Every native chat id of a team member's session. */
    val team: StateFlow<Set<String>> = _team.asStateFlow()

    /** Team chats that are not shown in the chat list (all but the DMs the user opened). */
    val hiddenFromList: StateFlow<Set<String>> = _hiddenFromList.asStateFlow()

    fun isTeam(id: String?): Boolean = id != null && id in _team.value

    /**
     * A team chat the generic alerts, buzz and pet must ignore: every member-made one. DMs the user opened notify like
     * normal chats (one alert per chat, none while on screen: the DM rule of docs/teams/06-notifications.md).
     */
    fun isQuiet(id: String?): Boolean = id != null && id in quiet

    @Volatile
    private var quiet: Set<String> = emptySet()

    /**
     * Called by the Team core whenever its sessions change: [team] every member chat, [userDms] the DMs the user opened,
     * [showAllInList] Settings → Teams → "Show team chats in the chat list" (listing only; alerts stay quiet).
     */
    fun set(team: Set<String>, userDms: Set<String>, showAllInList: Boolean = false) {
        quiet = team - userDms
        _team.value = team
        _hiddenFromList.value = if (showAllInList) emptySet() else team - userDms
    }
}
