package an.antigem.data.homescreen

import an.antigem.R
import an.antigem.data.preferences.AuthPreferences
import an.antigem.data.run.RunPanel
import an.antigem.domain.model.AgentKind
import an.antigem.i18n.L
import an.antigem.ui.browser.BrowserSessionManager
import an.antigem.ui.chat.ChatViewModel
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// Merged from HomeAction.kt
/**
 * The things a home-screen shortcut or a button of the Quick actions widget can do. [color] is the icon's background,
 * [glyph] a white 24dp vector drawn on it.
 */
enum class HomeAction(
    val id: String,
    private val labelText: () -> String,
    private val descriptionText: () -> String,
    val color: Long,
    val glyph: Int,
    /** Only for this agent's chats (hidden while the agent is turned off). */
    val agent: AgentKind? = null
) {
    NEW_CHAT("new_chat", { L.homescreen.homeAction.newChat }, { L.homescreen.homeAction.aNewChatWithYourDefault }, 0xFF4F7DF3, R.drawable.ic_home_add_chat),
    NEW_AGY("new_agy", { L.homescreen.homeAction.agyChat }, { L.homescreen.homeAction.aNewAntigravityChat }, 0xFF3B82F6, R.drawable.ic_home_add_chat, AgentKind.AGY),
    NEW_CLAUDE("new_claude", { L.homescreen.homeAction.claudeChat }, { L.homescreen.homeAction.aNewClaudeCodeChat }, 0xFFD97757, R.drawable.ic_home_add_chat, AgentKind.CLAUDE),
    NEW_OPENCODE("new_opencode", { L.homescreen.homeAction.opencodeChat }, { L.homescreen.homeAction.aNewOpencodeChat }, 0xFF10B981, R.drawable.ic_home_add_chat, AgentKind.OPENCODE),
    NEW_CODEX("new_codex", { L.homescreen.homeAction.codexChat }, { L.homescreen.homeAction.aNewCodexChat }, 0xFF8B5CF6, R.drawable.ic_home_add_chat, AgentKind.CODEX),
    NEW_DSH("new_dsh", { L.homescreen.homeAction.dshChat }, { L.homescreen.homeAction.aNewDshChat }, 0xFF4D6BFE, R.drawable.ic_home_add_chat, AgentKind.DSH),
    TERMINAL("terminal", { L.homescreen.homeAction.terminal }, { L.homescreen.homeAction.theTerminalPage }, 0xFF334155, R.drawable.ic_home_terminal),
    TERMINAL_WINDOW("terminal_window", { "AntiTerm" }, { L.homescreen.homeAction.theTerminalInAWindowOf }, 0xFF1E293B, R.drawable.ic_home_window),
    BROWSER("browser", { L.homescreen.homeAction.browser }, { L.homescreen.homeAction.antigemsWebBrowser }, 0xFF0EA5E9, R.drawable.ic_home_browser),
    IDE("ide", { L.homescreen.homeAction.code }, { L.homescreen.homeAction.theCodeEditor }, 0xFF6366F1, R.drawable.ic_home_code),
    FILES("files", { L.homescreen.homeAction.files }, { L.homescreen.homeAction.theFileManager }, 0xFFF59E0B, R.drawable.ic_home_folder),
    NOTES("notes", { L.homescreen.homeAction.notes }, { L.homescreen.homeAction.yourNotes }, 0xFFEC4899, R.drawable.ic_home_notes),
    RUN("run", { L.homescreen.homeAction.run }, { L.homescreen.homeAction.commandsAndTheirLiveOutput }, 0xFF22C55E, R.drawable.ic_home_run),
    FLOATING_CHAT("float", { L.homescreen.homeAction.floatChat }, { L.homescreen.homeAction.theChatInAFloatingWindow }, 0xFF14B8A6, R.drawable.ic_home_float),
    VOICE_CALL("voice", { L.homescreen.homeAction.voiceCall }, { L.homescreen.homeAction.callAntigravityInTheLastChat }, 0xFF3E6FE0, R.drawable.ic_voice_call),
    JARVIS("jarvis", { "Jarvis" }, { L.homescreen.homeAction.talkToJarvis }, 0xFF0F172A, R.drawable.ic_jarvis_mic),
    MINI_APPS("miniapps", { L.homescreen.homeAction.miniApps }, { L.homescreen.homeAction.yourMiniApps }, 0xFFA855F7, R.drawable.ic_home_apps),
    SETTINGS("settings", { L.homescreen.homeAction.settings }, { L.homescreen.homeAction.antigemsSettings }, 0xFF64748B, R.drawable.ic_home_settings);
    val label: String get() = labelText()
    val description: String get() = descriptionText()

    val target: HomeLinks.Target get() = when (this) {
        NEW_CHAT -> HomeLinks.Target.NewChat(null)
        NEW_AGY, NEW_CLAUDE, NEW_OPENCODE, NEW_CODEX, NEW_DSH -> HomeLinks.Target.NewChat(agent)
        TERMINAL -> HomeLinks.Target.OpenPage(HomeLinks.Page.TERMINAL)
        TERMINAL_WINDOW -> HomeLinks.Target.TerminalWindow
        BROWSER -> HomeLinks.Target.OpenPage(HomeLinks.Page.BROWSER)
        IDE -> HomeLinks.Target.OpenPage(HomeLinks.Page.IDE)
        FILES -> HomeLinks.Target.OpenPage(HomeLinks.Page.FILES)
        NOTES -> HomeLinks.Target.OpenPage(HomeLinks.Page.NOTES)
        RUN -> HomeLinks.Target.OpenPage(HomeLinks.Page.RUN)
        FLOATING_CHAT -> HomeLinks.Target.FloatingChat
        VOICE_CALL -> HomeLinks.Target.VoiceCall
        JARVIS -> HomeLinks.Target.Jarvis
        MINI_APPS -> HomeLinks.Target.MiniApps
        SETTINGS -> HomeLinks.Target.Settings()
    }

    /** Shown for these enabled agents (the agent-specific new chats only while their agent is on). */
    fun availableFor(enabled: Collection<AgentKind>): Boolean = agent == null || agent in enabled

    companion object {
        fun byId(id: String): HomeAction? = entries.firstOrNull { it.id == id }

        /** The Quick actions widget's buttons until the user picks their own. */
        val DEFAULT_WIDGET = listOf(NEW_CHAT, TERMINAL, BROWSER, IDE, FILES)
    }
}

// Merged from HomeLaunchers.kt
/**
 * Which apps may be handed a shortcut's signed link ([HomeLinks]): the phone's default home-screen app, and apps that
 * came with the phone (an OEM launcher, or its separate shortcut receiver). Any installed app can declare itself a home
 * app, so "has a home screen" alone doesn't count.
 *
 * Used where the link would otherwise leave Android's control: the launcher's "AntiGem script" picker (its result) and
 * pinning on Android 7 (a broadcast). The app sees every package (QUERY_ALL_PACKAGES), on every Android version.
 */
object HomeLaunchers {
    /** The default home app's package, or null when none is chosen yet (Android would ask). */
    fun defaultHome(context: Context): String? = runCatching {
        context.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
    }.getOrNull()?.takeIf { it != "android" }

    /** Came with the phone (also when updated since). */
    fun isPreinstalled(context: Context, pkg: String): Boolean = runCatching {
        val flags = context.packageManager.getApplicationInfo(pkg, 0).flags
        (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
    }.getOrDefault(false)

    /** [pkg] may receive a shortcut's link. */
    fun isTrusted(context: Context, pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (pkg == context.packageName) return true
        return pkg == defaultHome(context) || isPreinstalled(context, pkg)
    }
}

// Merged from HomePrefs.kt
/** Settings → Home screen: the app icon's menu and how the widgets look. */
object HomePrefs {
    /** Widget colors: the AntiGem theme's (its light and dark side follow the phone) or the wallpaper's (Material You). */
    const val COLORS_APP = "app"
    const val COLORS_WALLPAPER = "wallpaper"

    private var sp: SharedPreferences? = null

    private val _recentInMenu = MutableStateFlow(true)
    /** The newest chats in the long-press menu of the AntiGem icon. */
    val recentInMenu: StateFlow<Boolean> = _recentInMenu.asStateFlow()

    private val _colors = MutableStateFlow(COLORS_APP)
    val colors: StateFlow<String> = _colors.asStateFlow()

    private val _opacity = MutableStateFlow(100)
    /** The widgets' background, 100 = solid; lower lets the wallpaper show through. */
    val opacity: StateFlow<Int> = _opacity.asStateFlow()

    private val _menuScripts = MutableStateFlow<Set<String>>(emptySet())
    /** Scripts in the long-press menu of the AntiGem icon: their shortcut ids ([HomeShortcuts.scriptShortcutId]). */
    val menuScripts: StateFlow<Set<String>> = _menuScripts.asStateFlow()

    private val _hideTitles = MutableStateFlow(false)
    /** Widgets show "Claude Code chat" instead of the chat's name, and no reply text (for a home screen others see). */
    val hideTitles: StateFlow<Boolean> = _hideTitles.asStateFlow()

    /** How Settings → Home screen lists the scripts: [SORT_NAME] (Termux:Widget's order), [SORT_DATE] or [SORT_SIZE]. */
    const val SORT_NAME = "name"
    const val SORT_DATE = "date"
    const val SORT_SIZE = "size"

    private val _scriptsSort = MutableStateFlow(SORT_NAME)
    val scriptsSort: StateFlow<String> = _scriptsSort.asStateFlow()

    private val _scriptsSortDesc = MutableStateFlow(false)
    /** Z to A, newest first, largest first. */
    val scriptsSortDesc: StateFlow<Boolean> = _scriptsSortDesc.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("home_screen", Context.MODE_PRIVATE)
        sp = p
        _recentInMenu.value = p.getBoolean("recent_in_menu", true)
        _colors.value = p.getString("colors", COLORS_APP) ?: COLORS_APP
        _opacity.value = p.getInt("opacity", 100).coerceIn(30, 100)
        _hideTitles.value = p.getBoolean("hide_titles", false)
        _menuScripts.value = p.getStringSet("menu_scripts", emptySet())?.toSet().orEmpty()
        _scriptsSort.value = p.getString("scripts_sort", SORT_NAME)?.takeIf { it in listOf(SORT_NAME, SORT_DATE, SORT_SIZE) } ?: SORT_NAME
        _scriptsSortDesc.value = p.getBoolean("scripts_sort_desc", false)
    }

    fun setScriptsSort(sort: String, desc: Boolean) {
        _scriptsSort.value = sort
        _scriptsSortDesc.value = desc
        sp?.edit()?.putString("scripts_sort", sort)?.putBoolean("scripts_sort_desc", desc)?.apply()
    }

    fun setMenuScripts(ids: Set<String>) {
        _menuScripts.value = ids
        sp?.edit()?.putStringSet("menu_scripts", ids.toSet())?.apply()
    }

    fun setRecentInMenu(on: Boolean) {
        _recentInMenu.value = on
        sp?.edit()?.putBoolean("recent_in_menu", on)?.apply()
    }

    fun setColors(value: String) {
        _colors.value = value
        sp?.edit()?.putString("colors", value)?.apply()
    }

    fun setOpacity(value: Int) {
        _opacity.value = value.coerceIn(30, 100)
        sp?.edit()?.putInt("opacity", _opacity.value)?.apply()
    }

    fun setHideTitles(on: Boolean) {
        _hideTitles.value = on
        sp?.edit()?.putBoolean("hide_titles", on)?.apply()
    }
}

// Merged from HomeRouter.kt
/** MainActivity's side of a home-screen link ([HomeLinks.ACTION_SHOW], forwarded by [HomeLaunchActivity]). */
object HomeRouter {

    /** Shows the link in [intent] if it has one. Each intent is handled once (not again when the screen is recreated). */
    fun handle(activity: ComponentActivity, vm: ChatViewModel, intent: Intent?) {
        if (intent?.action != HomeLinks.ACTION_SHOW) return
        val target = HomeLinks.parse(intent.data)
        val trusted = HomeLinks.isTrusted(activity, intent)
        intent.action = Intent.ACTION_MAIN
        intent.data = null
        intent.removeExtra(an.antigem.data.security.AppIntentKey.EXTRA_SIG)
        intent.removeExtra(HomeLinks.EXTRA_KEY)
        target ?: return
        when (target) {
            is HomeLinks.Target.Chat -> openChat(activity, vm, target.agent, target.id)
            is HomeLinks.Target.Reply -> openChat(activity, vm, target.agent, target.id)
            is HomeLinks.Target.NewChat -> {
                vm.requestViewMode("CHAT")
                vm.startNewChatFromOutside(target.agent)
            }
            is HomeLinks.Target.OpenPage -> when (target.page) {
                HomeLinks.Page.TERMINAL -> openTerminal(activity, vm)
                else -> vm.requestViewMode(target.page.viewMode)
            }
            is HomeLinks.Target.Web -> {
                // only the app's own web shortcuts, and only web pages (no intent:, javascript:, file: ...): the
                // in-app browser shares the app's cookies and agents read its pages
                val scheme = runCatching { android.net.Uri.parse(target.url).scheme?.lowercase() }.getOrNull()
                if (trusted && (scheme == "http" || scheme == "https")) {
                    runCatching { BrowserSessionManager.instance.openUrl(target.url, newTab = true) }
                    vm.requestViewMode("BROWSER")
                }
            }
            is HomeLinks.Target.Script -> {
                if (!trusted) return
                if (target.background) HomeScripts.runInBackground(activity, target) else HomeScripts.runInTerminal(activity, vm, target)
            }
            HomeLinks.Target.TeamNeeds -> {
                an.antigem.ui.teams.TeamsNav.openNeeds()
                vm.requestViewMode("TEAMS")
            }
            is HomeLinks.Target.TeamChat -> {
                an.antigem.ui.teams.TeamsNav.openChat(target.id)
                vm.requestViewMode("TEAMS")
            }
            is HomeLinks.Target.RunEntry -> {
                RunPanel.show(target.id)
                vm.requestViewMode("RUN")
            }
            is HomeLinks.Target.Settings -> {
                vm.requestViewMode("CHAT")
                vm.requestSettingsSection(target.section ?: "MAIN")
            }
            // these open without the app (HomeLaunchActivity); reaching here means the app was asked to show itself
            HomeLinks.Target.FloatingChat -> vm.requestViewMode("CHAT")
            HomeLinks.Target.TerminalWindow, HomeLinks.Target.VoiceCall, HomeLinks.Target.Jarvis, HomeLinks.Target.MiniApps -> Unit
        }
    }

    private fun openChat(activity: ComponentActivity, vm: ChatViewModel, agent: an.antigem.domain.model.AgentKind, id: String) {
        vm.requestViewMode("CHAT")
        vm.openChatFromOutside(id, agent)
        HomeSnapshot.markSeen(id)
        HomeShortcuts.reportUsed(activity, id)
    }

    /** The terminal page, the way the page switcher opens it (the local terminal set up first). */
    private fun openTerminal(activity: ComponentActivity, vm: ChatViewModel) {
        activity.lifecycleScope.launch {
            val installed = vm.isLocalToolsInstalled.first()
            val ready = vm.useSshTerminal.first() || AuthPreferences.currentRemoteMode || (installed && vm.isLocalToolsEnabled.first())
            when {
                ready -> vm.requestViewMode("TERMINAL")
                installed -> {
                    vm.setLocalToolsEnabled(true)
                    vm.requestViewMode("TERMINAL")
                }
                else -> {
                    vm.requestViewMode("CHAT")
                    Toast.makeText(activity, L.homescreen.homeRouter.setUpTheTerminalFirstOpen, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
