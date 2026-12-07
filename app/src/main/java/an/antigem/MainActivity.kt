package an.antigem

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import an.antigem.theme.GeminiTheme
import an.antigem.ui.chat.ChatScreen
import an.antigem.ui.browser.BrowserScreen
import an.antigem.ui.chat.ChatViewModel
import an.antigem.ui.chat.ChatViewModelHolder
import an.antigem.ui.ide.IdeScreen
import an.antigem.ui.components.pageSnapshotSource
import an.antigem.ui.components.hiddenWhileOffscreen
import an.antigem.i18n.L

enum class AppViewMode {
    CHAT,
    IDE,
    TERMINAL,
    BROWSER,
    NOTES,
    FILES,
    /** The Run screen: a folder's commands and their live output (runs keep going on other screens) */
    RUN,
    /** Private Space: passwords, API keys, 2FA and private notes, encrypted; composed only while shown */
    PRIVATE_SPACE,
    /** The Network Interceptor: capture apps' traffic, inspect, edit and resend (kept once opened, like Run) */
    NETWORK,
    /** Teams: AI members and their chats (docs/teams), kept once opened */
    TEAMS
} 

class MainActivity : ComponentActivity() {

    companion object {
        private var instanceRef: java.lang.ref.WeakReference<MainActivity>? = null

        val currentInstance: MainActivity?
            get() = instanceRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        fun showToast(message: String) {
            an.antigem.ui.components.AppToastHelper.showToast(message)
        }
    }

    private val chatViewModel: ChatViewModel by lazy { ChatViewModelHolder.get(application) }

    /** A two-finger tap anywhere opens/closes the page overview (only while the overview is in use, see setContent). */
    private val twoFingerTaps = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    @Volatile private var twoFingerTapEnabled = false
    private val twoFingerTapDetector by lazy {
        an.antigem.ui.components.TwoFingerTapDetector(android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat())
    }

    // The first finger of a two-finger tap was lifted: the page got a cancel, the rest of this touch is kept from it
    private var twoFingerTapSwallowing = false

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) twoFingerTapSwallowing = false
        val tap = twoFingerTapDetector.onTouch(ev)
        if (twoFingerTapSwallowing) {
            if (tap) twoFingerTaps.tryEmit(Unit)
            val action = ev.actionMasked
            if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                twoFingerTapSwallowing = false
            }
            return true
        }
        // The first lift of a two-finger tap: the page gets a cancel instead, before any lift reaches it. Each finger
        // can be on a different button or card, and the one under the first lifted finger would take it as its tap.
        // Off in Settings; TalkBack owns multi-finger gestures (both checked only here, not on every touch).
        if (ev.actionMasked == android.view.MotionEvent.ACTION_POINTER_UP && twoFingerTapDetector.isTapCandidate(ev) &&
            twoFingerTapEnabled && chatViewModel.authPreferences.getPageOverviewTwoFingerTapSync() &&
            (getSystemService(ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)
                ?.isTouchExplorationEnabled != true
        ) {
            val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            twoFingerTapSwallowing = true
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** The app text size this activity started with (Settings → Appearance → App text size), and the saved one then. */
    private var appFontScale = 1f
    private var appFontScaleSaved = 1f

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        appFontScaleSaved = an.antigem.theme.AppFontScale.read(newBase)
        appFontScale = an.antigem.theme.AppFontScale.applyTo(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        instanceRef = java.lang.ref.WeakReference(this)
        an.antigem.data.jarvis.JarvisPreferences.init(this)
        // new user (the first-launch setup shows) or not: read before the first frame
        an.antigem.ui.onboarding.FirstSetup.init(this)
        an.antigem.data.context.GlobalContext.init(this)
        an.antigem.data.memory.AgentMemory.init(this)
        an.antigem.data.egm.EgmManager.init(this)
        an.antigem.data.remote.inspector.NetworkInspectorManager.isEnabled =
            chatViewModel.authPreferences.getNetworkInspectorEnabledSync()
        an.antigem.data.remote.inspector.NetworkInspectorManager.isFloatingBubbleEnabled =
            chatViewModel.authPreferences.getFloatingNetworkInspectorEnabledSync()

        try {
            android.webkit.WebView.enableSlowWholeDocumentDraw()
        } catch (_: Exception) {
        }
        // web data in a spare folder because an old AntiGem process is stuck closing: says so once
        an.antigem.ui.browser.WebViewDataDir.noticeIfSpare(this)

        if (an.antigem.ui.components.PermissionUtils.hasNotificationPermission(this)) {
            an.antigem.data.service.AntiGemService.start(this, fromForeground = true)
            an.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(this)
        }
        an.antigem.data.daemon.IdeDaemonManager.init(this)
        an.antigem.ui.browser.BrowserSessionManager.instance.init(this)
        an.antigem.data.local.LocalTerminalBridge.instance.init(this)
        an.antigem.data.notes.NotesRepository.init(this)
        an.antigem.data.files.ExplorerPrefs.init(this)
        // temporary video / attachment / share copies left from earlier runs
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { an.antigem.data.files.CacheJanitor.trimAll(applicationContext, force = true) }
        resetTerminalLauncherOnce()
        an.antigem.data.preferences.TerminalLauncherManager.restoreTerminalActivity(this)
        // the Network Interceptor's on/off switch (its page, MCP presets and switcher item follow it)
        an.antigem.data.netcap.NetcapFeature.init(this)
        an.antigem.data.remote.AndroidLocalBridgeServer.instance.start(this)
        an.antigem.data.jarvis.JarvisController.attach(application, chatViewModel)
        an.antigem.data.teams.TeamCore.attach(application, chatViewModel)
        // Jarvis over other apps (Settings → Jarvis → Screen & look → Float over other apps)
        an.antigem.ui.jarvis.JarvisFloating.attach(this)
        // the pet over other apps (Settings → Pets → Outside AntiGem)
        an.antigem.ui.components.pet.PetFloating.attach(this, chatViewModel)
        an.antigem.data.agent.ChatCompletionMonitor.start(application, chatViewModel)
        // notifications and the in-app banner when a chat needs you or finishes (Settings → Agents)
        an.antigem.data.attention.AgentNotifier.start(application, chatViewModel)
        an.antigem.data.memory.MemorySync.start(chatViewModel)
        handleIncomingFileIntent(intent)
        handleJarvisIntent(intent)
        handleVoiceCallIntent(intent)
        // the capture notification's tap: the Network page (also on a cold start, through the first page shown)
        if (an.antigem.ui.netcap.NetFloating.handleIntent(intent)) chatViewModel.requestViewMode("NETWORK")
        // Home-screen shortcuts and widgets: the chat / page / script they asked for (not again when recreated); the
        // chat list they show is kept up to date from here on
        if (savedInstanceState == null) an.antigem.data.homescreen.HomeRouter.handle(this, chatViewModel, intent)
        an.antigem.data.homescreen.HomeSnapshot.start(application, chatViewModel)
        // links are signed one by one now: shortcuts and widgets made before get their signature once
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { an.antigem.data.homescreen.HomeLinks.resignOnce(applicationContext) }
        an.antigem.ui.homescreen.HomeWidgets.publishPreviews(this)
        an.antigem.ui.homescreen.HomeWidgets.redrawOncePerVersion(this)
        // Voice call tile / shortcut: the floating call window stays away while this screen is up; the long-press menu
        // of the app icon gets "Voice call"
        lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    an.antigem.data.voice.VoiceCallLauncher.setAppVisible(true)
                    an.antigem.data.attention.AttentionHub.setAppVisible(true)
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    an.antigem.data.voice.VoiceCallLauncher.setAppVisible(false)
                    an.antigem.data.attention.AttentionHub.setAppVisible(false)
                }
                else -> Unit
            }
        })
        an.antigem.data.voice.AgyVoicePreferences.init(this)
        an.antigem.data.voice.VoiceCallLauncher.publishShortcut(this)
        an.antigem.ui.voice.AgyVoiceBubble.attach(this)

        // Back that no screen handles (the chat root) puts the app in the background instead of closing it, on every
        // Android version. Registered before setContent, so every screen's own BackHandler still runs first.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })

        // Android 7-8 focus the first focusable view on their own (when the window opens and every time focus is
        // cleared). Inside Compose that is the first text field on screen, e.g. the Browser's address bar, whose search
        // panel and keyboard then open by themselves and come back after every Back. The plain content frame takes that
        // focus instead, so nothing is focused until the user taps, as on Android 9+.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) {
            findViewById<android.view.View>(android.R.id.content).isFocusableInTouchMode = true
        }

        setContent {
            val initialThemeMode = remember { chatViewModel.authPreferences.getThemeModeSync() }
            val themeMode by chatViewModel.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = an.antigem.theme.isSystemInDarkThemeRobust()
            val useDarkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }
            // the startup splash follows the app's own light / dark mode
            LaunchedEffect(themeMode) { an.antigem.theme.ThemeManager.syncSystemNightMode(themeMode) }

            val requestedMode by chatViewModel.requestedViewMode.collectAsState()
            val initialViewMode = remember {
                when (chatViewModel.requestedViewMode.value) {
                    "IDE" -> AppViewMode.IDE
                    "TERMINAL" -> AppViewMode.TERMINAL
                    "BROWSER" -> AppViewMode.BROWSER
                    "NOTES" -> AppViewMode.NOTES
                    "FILES" -> AppViewMode.FILES
                    "RUN" -> AppViewMode.RUN
                    "TEAMS" -> AppViewMode.TEAMS
                    "NETWORK" -> if (an.antigem.data.netcap.NetcapFeature.isActive(this@MainActivity)) AppViewMode.NETWORK else AppViewMode.CHAT
                    else -> AppViewMode.CHAT
                }
            }
            // The page overview: a card per page, opened from the switcher's pill or the overview pill
            var showPageOverview by remember { mutableStateOf(false) }
            // Every page change goes through here. While the overview can be opened, the page being left is pictured for
            // its card (not while the overview covers it: it pictured that page when it opened)
            var currentViewMode by remember {
                an.antigem.ui.components.PageChangeState(initialViewMode) { left ->
                    if (!showPageOverview && chatViewModel.authPreferences.isPageOverviewInUseSync()) {
                        an.antigem.ui.components.PageSnapshots.capture(this@MainActivity, left)
                    }
                }
            }
            var previousViewMode by remember { mutableStateOf(AppViewMode.CHAT) }

            LaunchedEffect(requestedMode) {
                requestedMode?.let { mode ->
                    when (mode) {
                        "IDE" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.IDE
                        }

                        "CHAT" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.CHAT
                        }

                        "TERMINAL" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.TERMINAL
                        }

                        "BROWSER" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.BROWSER
                        }

                        "NOTES" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.NOTES
                        }

                        "FILES" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.FILES
                        }

                        "RUN" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.RUN
                        }

                        "TEAMS" -> {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.TEAMS
                        }

                        "NETWORK" -> if (an.antigem.data.netcap.NetcapFeature.isActive(this@MainActivity)) {
                            previousViewMode = currentViewMode
                            currentViewMode = AppViewMode.NETWORK
                        }
                    }
                    chatViewModel.consumeRequestedViewMode()
                }
            }

            val floatingSwitcherOrientation by chatViewModel.floatingSwitcherOrientation.collectAsState()
            val savedSwitcherItems by chatViewModel.floatingSwitcherItems.collectAsState()
            // the Network page shows in the switcher and the page overview only while the Network Interceptor is on
            // (Settings → Network Interceptor) and its engine is on the phone
            val networkActive by an.antigem.data.netcap.NetcapFeature.active.collectAsState()
            val floatingSwitcherItems = remember(savedSwitcherItems, networkActive) {
                if (networkActive) savedSwitcherItems else savedSwitcherItems.filter { it != "network" }
            }
            LaunchedEffect(networkActive) {
                // just turned on (and downloaded): the page joins the switcher once (the user can take it out again)
                if (networkActive && an.antigem.data.netcap.NetcapFeature.takeAddToSwitcher(this@MainActivity)) {
                    val cur = chatViewModel.authPreferences.getFloatingSwitcherItemsSync()
                    if ("network" !in cur) chatViewModel.setFloatingSwitcherItems(cur + "network")
                }
            }
            val floatingSwitcherAutoCollapseSec by chatViewModel.floatingSwitcherAutoCollapseSec.collectAsState()
            val floatingSwitcherPosX by chatViewModel.floatingSwitcherPosX.collectAsState()
            val floatingSwitcherPosY by chatViewModel.floatingSwitcherPosY.collectAsState()
            val floatingSwitcherHandleIcon by chatViewModel.floatingSwitcherHandleIcon.collectAsState()
            val switcherPrefs = chatViewModel.authPreferences
            // The page overview opens from a tap on the switcher's pill ("SWITCHER"), from its own pill ("OWN_PILL"), or is off
            val pageOverviewMode by switcherPrefs.pageOverviewMode
                .collectAsState(initial = switcherPrefs.getPageOverviewModeSync())
            val pageOverviewKeepScroll by switcherPrefs.pageOverviewKeepScroll
                .collectAsState(initial = switcherPrefs.getPageOverviewKeepScrollSync())
            // off: the pills only keep above the keyboard, not above the chat's input box (Settings → Appearance)
            val switcherKeepAboveInput by switcherPrefs.floatingSwitcherKeepAboveInput
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherKeepAboveInputSync())
            // locked: dragging either pill moves nothing (the open switcher's lock button or Settings → Appearance)
            val switcherLocked by switcherPrefs.floatingSwitcherLocked
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherLockedSync())
            val switcherTapOpensOverview = pageOverviewMode == "SWITCHER"
            val overviewPillEnabled = pageOverviewMode == "OWN_PILL"
            val floatingSwitcherScale by switcherPrefs.floatingSwitcherScale
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherScaleSync())
            val overviewPillScale by switcherPrefs.overviewPillScale
                .collectAsState(initial = switcherPrefs.getOverviewPillScaleSync())
            val overviewPillPosX by switcherPrefs.overviewPillPosX
                .collectAsState(initial = switcherPrefs.getOverviewPillPositionSync().first)
            val overviewPillPosY by switcherPrefs.overviewPillPosY
                .collectAsState(initial = switcherPrefs.getOverviewPillPositionSync().second)
            val pageOverviewLayout by switcherPrefs.pageOverviewLayout
                .collectAsState(initial = switcherPrefs.getPageOverviewLayoutSync())
            // the page overview can be opened (from the switcher's tap or the overview pill): record the pages for it
            val pageOverviewInUse = switcherTapOpensOverview || overviewPillEnabled
            // Where the chat's bottom input area starts (root px); read only inside the switcher, so updates don't
            // recompose this whole screen.
            val chatBottomAreaTop = remember { mutableStateOf<Float?>(null) }
            val isFloatingDiagnosticsEnabled by chatViewModel.isFloatingDiagnosticsEnabled.collectAsState()
            val isNetworkInspectorEnabled by chatViewModel.isNetworkInspectorEnabled.collectAsState()
            val isFloatingNetworkInspectorEnabled by chatViewModel.isFloatingNetworkInspectorEnabled.collectAsState()
            var showNetworkInspectorDialog by remember { mutableStateOf(false) }

            var pendingUpdateInfo by remember { mutableStateOf<an.antigem.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { an.antigem.data.updater.AppUpdateManager(this@MainActivity) }

            var appUpdateCheckDone by remember { mutableStateOf(false) }
            // beta updates turned off by themselves with this stable version: told once, after the app's update dialog
            var showBetaOffNotice by remember { mutableStateOf(an.antigem.data.updater.BetaUpdates.offNoticeDue(this@MainActivity)) }
            // the settings file was found damaged and rebuilt (AuthPreferences.rebuildSettings): told once, after the update notices
            val settingsResetNotice by an.antigem.data.preferences.AuthPreferences.settingsResetNotice.collectAsState()

            LaunchedEffect(Unit) {
                updateManager.checkForUpdates().onSuccess { info ->
                    pendingUpdateInfo = info
                }
                appUpdateCheckDone = true
            }

            // The app in a community language: its update is looked for in the background each time the app comes to the
            // foreground (at most every 30 minutes), and offered through the start-up queue below (one dialog at a time)
            androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_START) {
                an.antigem.i18n.LanguageUpdateCheck.start(this@MainActivity)
            }
            val languageUpdateOffer = an.antigem.i18n.LanguageUpdateCheck.offer
            // the first-launch setup is done (or was never needed): until then it is the only thing on screen
            val setupDone by an.antigem.ui.onboarding.FirstSetup.done.collectAsState()

            LaunchedEffect(isFloatingDiagnosticsEnabled) {
                if (isFloatingDiagnosticsEnabled) {
                    an.antigem.data.remote.core.AntiGemLiveDiagnostics.start()
                } else {
                    an.antigem.data.remote.core.AntiGemLiveDiagnostics.stop()
                }
            }

            // Jarvis (voice mode) needs to know which screen the user is on
            LaunchedEffect(currentViewMode) {
                an.antigem.data.jarvis.JarvisController.screen.value = currentViewMode.name.lowercase()
            }

            // Any page change (a pill's icon panel, a notification, a screen's own button) closes the page overview
            LaunchedEffect(currentViewMode) { showPageOverview = false }
            // A two-finger tap opens the overview only while it is in use (Settings: the switcher pill or its own pill)
            SideEffect { twoFingerTapEnabled = switcherTapOpensOverview || overviewPillEnabled }
            // Overview turned off in Settings: free its page pictures
            LaunchedEffect(switcherTapOpensOverview, overviewPillEnabled) {
                if (!switcherTapOpensOverview && !overviewPillEnabled) {
                    an.antigem.ui.components.PageSnapshots.shots.clear()
                    showPageOverview = false
                }
            }

            val context = androidx.compose.ui.platform.LocalContext.current
            val view = androidx.compose.ui.platform.LocalView.current
            // the terminal's bar icons: white on a dark terminal, dark on a light one (the light themes with a wallpaper)
            val terminalIsLight = an.antigem.theme.AppColors.terminalIsLight
            DisposableEffect(currentViewMode, useDarkTheme, terminalIsLight) {
                val window = (context as? android.app.Activity)?.window
                if (window != null && !view.isInEditMode) {
                    val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, view)
                    if (currentViewMode == AppViewMode.TERMINAL) {
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        window.navigationBarColor = android.graphics.Color.TRANSPARENT
                        insetsController.isAppearanceLightStatusBars = terminalIsLight
                        insetsController.isAppearanceLightNavigationBars = terminalIsLight
                    } else {
                        val bgArgb =
                            if (useDarkTheme) an.antigem.theme.ClaudeDarkBg.toArgb() else an.antigem.theme.ClaudeCream.toArgb()
                        // Transparent like Theme.kt: screens draw their own background behind it, and the
                        // sidebar + scrim can extend over it.
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        window.navigationBarColor = bgArgb
                        insetsController.isAppearanceLightStatusBars = !useDarkTheme
                        insetsController.isAppearanceLightNavigationBars = !useDarkTheme
                    }
                }
                onDispose {}
            }

            var showPermissionsDialog by remember {
                mutableStateOf(!an.antigem.ui.components.PermissionUtils.hasNotificationPermission(context))
            }

            var isInstalledState by remember {
                mutableStateOf(
                    an.antigem.data.local.LocalEnvironmentManager.isInstalled(
                        context
                    )
                )
            }
            var hasSkippedInstaller by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

            // After the first setup, the install screen again only for someone who has nothing installed and didn't pick
            // something else in the setup (skip, a server, a PC). Remote mode runs everything on the server: nothing to
            // install on the phone.
            val showFullScreenInstaller = setupDone && !isInstalledState && !hasSkippedInstaller &&
                !an.antigem.data.preferences.AuthPreferences.currentRemoteMode && an.antigem.ui.onboarding.FirstSetup.linux == null
            // the welcome page's "newer version" card opened the update dialog
            var setupUpdateOpen by remember { mutableStateOf(false) }

            // chat messages divide the app text size out again (Settings → Appearance; see AppFontScale)
            androidx.compose.runtime.CompositionLocalProvider(an.antigem.theme.LocalAppFontScale provides appFontScale) {
            GeminiTheme(darkTheme = useDarkTheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // The first setup, then the app: when the setup's last button is pressed it shrinks away as the app
                    // grows in (a single screen, nothing on top of it)
                    androidx.compose.animation.AnimatedContent(
                        targetState = setupDone,
                        transitionSpec = {
                            (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(420, delayMillis = 140)) +
                                androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(520, delayMillis = 100, easing = an.antigem.ui.onboarding.EnterEasing), initialScale = 1.06f)) togetherWith
                                (androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(260)) +
                                    androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(300, easing = an.antigem.ui.onboarding.ExitEasing), targetScale = 0.92f))
                        },
                        label = "setupToApp"
                    ) { appReady ->
                    if (!appReady) {
                        an.antigem.ui.onboarding.OnboardingHost(
                            viewModel = chatViewModel,
                            updateInfo = pendingUpdateInfo,
                            onOpenUpdate = { setupUpdateOpen = true },
                            onFinished = { linux ->
                                // what the setup did: notifications allowed, Linux installed (or another choice made)
                                showPermissionsDialog = !an.antigem.ui.components.PermissionUtils.hasNotificationPermission(context)
                                isInstalledState = an.antigem.data.local.LocalEnvironmentManager.isInstalled(context)
                                hasSkippedInstaller = true
                                when (linux) {
                                    an.antigem.ui.onboarding.FirstSetup.Linux.SERVER -> chatViewModel.requestSettingsSection("SERVERS")
                                    an.antigem.ui.onboarding.FirstSetup.Linux.PC -> chatViewModel.requestSettingsSection("CONNECT_PC")
                                    else -> Unit
                                }
                            }
                        )
                        // a newer app version during the setup: from the welcome page's card, or at once when it is critical
                        pendingUpdateInfo?.takeIf { setupUpdateOpen || it.isCritical }?.let { updateInfo ->
                            an.antigem.ui.updater.AppUpdateDialog(
                                updateInfo = updateInfo,
                                onDismiss = {
                                    setupUpdateOpen = false
                                    pendingUpdateInfo = null
                                }
                            )
                        }
                    } else if (showPermissionsDialog) {
                        an.antigem.ui.components.AppPermissionsDialog(
                            onDismissOrCompleted = {
                                showPermissionsDialog = false
                                an.antigem.data.service.AntiGemService.start(context, fromForeground = true)
                                an.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(context)
                            }
                        )
                    } else if (showFullScreenInstaller) {
                        an.antigem.ui.onboarding.LinuxInstallScreen(
                            authPreferences = chatViewModel.authPreferences,
                            onFinished = { linux ->
                                isInstalledState = an.antigem.data.local.LocalEnvironmentManager.isInstalled(context)
                                hasSkippedInstaller = true
                                an.antigem.ui.onboarding.FirstSetup.setLinux(linux)
                                when (linux) {
                                    an.antigem.ui.onboarding.FirstSetup.Linux.SERVER -> chatViewModel.requestSettingsSection("SERVERS")
                                    an.antigem.ui.onboarding.FirstSetup.Linux.PC -> chatViewModel.requestSettingsSection("CONNECT_PC")
                                    else -> Unit
                                }
                                // installed now: the server starts (the agents were chosen before)
                                if (isInstalledState && an.antigem.data.local.LocalServerManager.hasServerScript(context) &&
                                    an.antigem.data.agent.AgentPreferences.hasChosenSync(context)
                                ) {
                                    an.antigem.data.local.LocalServerManager.startServer(context, forceRestart = false)
                                }
                            },
                            // Back: not now (asked again at the next start)
                            onLater = { hasSkippedInstaller = true }
                        )
                    } else {
                        BackHandler(enabled = currentViewMode != AppViewMode.CHAT && currentViewMode != AppViewMode.BROWSER) {
                            currentViewMode =
                                if (previousViewMode != currentViewMode && previousViewMode != AppViewMode.BROWSER) previousViewMode else AppViewMode.CHAT
                        }

                        val terminalSessions by an.antigem.data.local.LocalTerminalManager.sessions.collectAsState()
                        var hasEverOpenedTerminal by remember { mutableStateOf(false) }
                        if (currentViewMode == AppViewMode.TERMINAL) {
                            hasEverOpenedTerminal = true
                        }

                        val focusCoordinator = remember { an.antigem.ui.components.AppFocusCoordinator() }
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        val imeInsets = androidx.compose.foundation.layout.WindowInsets.ime

                        var previousModeForFocus by remember { mutableStateOf(currentViewMode) }

                        LaunchedEffect(currentViewMode) {
                            if (previousModeForFocus != currentViewMode) {
                                val isKeyboardOpen = imeInsets.getBottom(density) > 0
                                focusCoordinator.onScreenLeaving(previousModeForFocus, isKeyboardOpen)
                                focusCoordinator.onScreenEntering(currentViewMode, isKeyboardOpen)
                                previousModeForFocus = currentViewMode
                            }
                        }

                        // TalkBack only: without it the native views stay as they are (no extra work when the overview opens)
                        val talkBackOn = an.antigem.ui.components.rememberTalkBackOn()
                        CompositionLocalProvider(
                            an.antigem.ui.components.LocalAppFocusCoordinator provides focusCoordinator,
                            // the page overview covers the pages: their native views (terminal, editor, WebView) leave TalkBack too
                            an.antigem.ui.components.LocalCoveredForTalkBack provides (showPageOverview && talkBackOn)
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                // Persistent Chat Screen (Never destroyed on toggle)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.CHAT
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else -20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.CHAT, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.CHAT && !showPageOverview)
                                ) {
                                    ChatScreen(
                                        viewModel = chatViewModel,
                                        onNavigateToIde = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.IDE
                                        },
                                        onNavigateToTerminal = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        },
                                        onNavigateToBrowser = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.BROWSER
                                        },
                                        onNavigateToNotes = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.NOTES
                                        },
                                        onNavigateToFiles = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.FILES
                                        },
                                        onBottomAreaTopChanged = { chatBottomAreaTop.value = it }
                                    )
                                }

                                // Persistent IDE Screen (Retains open tabs, daemon connection & state)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.IDE
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.IDE, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.IDE && !showPageOverview)
                                ) {
                                    IdeScreen(
                                        viewModel = chatViewModel,
                                        isVisible = currentViewMode == AppViewMode.IDE,
                                        onNavigateToChat = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.CHAT
                                        },
                                        onExecuteRunCommand = { cmd ->
                                            // Connect with terminal / chat execution
                                        },
                                        onNavigateToTerminal = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        },
                                        onNavigateToBrowser = {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.BROWSER
                                        }
                                    )
                                }

                                // Persistent Terminal Screen (Retains terminal tmux sessions & state)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.TERMINAL
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.TERMINAL, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.TERMINAL && !showPageOverview)
                                ) {
                                    if (currentViewMode == AppViewMode.TERMINAL || (hasEverOpenedTerminal && terminalSessions.isNotEmpty())) {
                                        an.antigem.ui.components.LocalTerminalContent(
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.TERMINAL) AppViewMode.CHAT else previousViewMode
                                            },
                                            isVisible = currentViewMode == AppViewMode.TERMINAL,
                                            // the drawer's gear: Settings lives on the chat screen
                                            onOpenSettings = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.CHAT
                                                chatViewModel.requestSettingsSection("TERMINAL")
                                            }
                                        )
                                    }
                                }

                                // Persistent Web Preview Browser Screen (Retains open tabs, WebViews, state & navigation)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.BROWSER
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.BROWSER, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.BROWSER && !showPageOverview)
                                ) {
                                    BrowserScreen(
                                        isVisible = currentViewMode == AppViewMode.BROWSER,
                                        onClose = {
                                            currentViewMode =
                                                if (previousViewMode == AppViewMode.BROWSER) AppViewMode.CHAT else previousViewMode
                                        }
                                    )
                                }

                                // Persistent Notes Screen (Notes & to-do lists; open note and scroll survive switching away)
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.NOTES
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.NOTES, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.NOTES && !showPageOverview)
                                ) {
                                    an.antigem.ui.notes.NotesScreen(
                                        isVisible = currentViewMode == AppViewMode.NOTES,
                                        onClose = {
                                            currentViewMode =
                                                if (previousViewMode == AppViewMode.NOTES) AppViewMode.CHAT else previousViewMode
                                        }
                                    )
                                }

                                // Persistent Files Screen (file explorer: folder, history and clipboard survive switching away)
                                var hasEverOpenedFiles by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.FILES) hasEverOpenedFiles = true
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.FILES
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.FILES, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.FILES && !showPageOverview)
                                ) {
                                    if (hasEverOpenedFiles) {
                                        an.antigem.ui.files.FileExplorer(
                                            stateKey = "screen",
                                            // server / PC: a "This phone" tab too, to copy and move files between them
                                            allowPhoneTab = true,
                                            isVisible = currentViewMode == AppViewMode.FILES,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.FILES) AppViewMode.CHAT else previousViewMode
                                            },
                                            onOpenedInIde = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            },
                                            onOpenFolderInIde = { folder ->
                                                an.antigem.data.files.IdeFileLauncher.openFolderAsProject(folder)
                                                chatViewModel.onProjectChanged(folder)
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            },
                                            onProjectCreated = { proj ->
                                                an.antigem.data.daemon.IdeDaemonManager.setActiveProject(proj)
                                                chatViewModel.onProjectChanged(proj.path)
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            }
                                        )
                                    }
                                }

                                // Persistent Run Screen (a folder's commands and their live output; runs keep going on other screens)
                                var hasEverOpenedRun by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.RUN) hasEverOpenedRun = true
                                LaunchedEffect(currentViewMode) {
                                    an.antigem.data.run.RunPanel.setVisible(currentViewMode == AppViewMode.RUN)
                                }
                                // the chat header's Run icon, the IDE's "Open Run panel" and the bubble ask for it
                                LaunchedEffect(Unit) {
                                    an.antigem.data.run.RunPanel.openRequests.collect {
                                        if (currentViewMode != AppViewMode.RUN) {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.RUN
                                        }
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.RUN
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.RUN, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.RUN && !showPageOverview)
                                ) {
                                    if (hasEverOpenedRun) {
                                        an.antigem.ui.run.RunScreen(
                                            isVisible = currentViewMode == AppViewMode.RUN,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.RUN) AppViewMode.CHAT else previousViewMode
                                            },
                                            onSendToChat = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.CHAT
                                            }
                                        )
                                    }
                                }

                                // Network Interceptor page: composed once opened, then kept (the list, filters and scroll stay); the
                                // capture bubble and the capture notification open it
                                var hasEverOpenedNetwork by remember { mutableStateOf(false) }
                                // switched off: the page goes away (back to the chat if it was showing)
                                LaunchedEffect(networkActive) {
                                    if (!networkActive) {
                                        if (currentViewMode == AppViewMode.NETWORK) {
                                            currentViewMode = if (previousViewMode == AppViewMode.NETWORK) AppViewMode.CHAT else previousViewMode
                                        }
                                        hasEverOpenedNetwork = false
                                    }
                                }
                                if (currentViewMode == AppViewMode.NETWORK && networkActive) hasEverOpenedNetwork = true
                                val networkPageWanted by an.antigem.ui.netcap.NetFloating.pageWanted.collectAsState()
                                LaunchedEffect(networkPageWanted) {
                                    if (networkPageWanted) {
                                        if (currentViewMode != AppViewMode.NETWORK && networkActive) {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.NETWORK
                                        }
                                        an.antigem.ui.netcap.NetFloating.pageShown()
                                    }
                                }
                                val networkScope = rememberCoroutineScope()
                                val openNetworkFileInIde: (String) -> Unit = { path ->
                                    networkScope.launch {
                                        val f = java.io.File(path)
                                        val textual = f.extension.lowercase() in setOf("json", "txt", "html", "xml", "js", "css", "http", "md", "csv", "svg")
                                        when (val r = an.antigem.data.files.IdeFileLauncher.openLocal(path, f.name, f.length(), textual)) {
                                            is an.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.IDE
                                            }
                                            is an.antigem.data.files.IdeFileLauncher.Outcome.Failed -> showToast(r.message)
                                            is an.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> showToast(an.antigem.i18n.L.netcap.ui.notTextFile)
                                        }
                                    }
                                }
                                val askAiFromNetwork: (String) -> Unit = { text ->
                                    an.antigem.data.run.RunPanel.chatHandoff.value = text
                                    previousViewMode = currentViewMode
                                    currentViewMode = AppViewMode.CHAT
                                }
                                // Settings lives on the chat screen: show the chat first (else it opens behind this page)
                                val openNetworkSettings: (Boolean) -> Unit = { cert ->
                                    if (cert) an.antigem.ui.netcap.NetSettingsJump.toCert()
                                    previousViewMode = currentViewMode
                                    currentViewMode = AppViewMode.CHAT
                                    chatViewModel.requestSettingsSection("NETWORK_INTERCEPTOR")
                                }
                                // the separate Interceptor window asks for the IDE, the chat or Settings here
                                val handoff by an.antigem.ui.netcap.NetHandoff.req.collectAsState()
                                LaunchedEffect(handoff) {
                                    when (val h = handoff ?: return@LaunchedEffect) {
                                        is an.antigem.ui.netcap.NetHandoff.Req.Ide -> openNetworkFileInIde(h.path)
                                        is an.antigem.ui.netcap.NetHandoff.Req.AskAi -> askAiFromNetwork(h.text)
                                        is an.antigem.ui.netcap.NetHandoff.Req.Settings -> openNetworkSettings(h.cert)
                                    }
                                    an.antigem.ui.netcap.NetHandoff.consume()
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.NETWORK
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .pageSnapshotSource(AppViewMode.NETWORK, pageOverviewInUse)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.NETWORK && !showPageOverview)
                                ) {
                                    if (hasEverOpenedNetwork) {
                                        an.antigem.ui.netcap.NetworkScreen(
                                            isVisible = currentViewMode == AppViewMode.NETWORK,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.NETWORK) AppViewMode.CHAT else previousViewMode
                                            },
                                            onOpenInIde = openNetworkFileInIde,
                                            onAskAi = askAiFromNetwork,
                                            onOpenSettings = openNetworkSettings,
                                            onMinimize = { explicit ->
                                                an.antigem.ui.netcap.NetFloating.minimize(this@MainActivity, an.antigem.ui.netcap.NetHostKind.MAIN, explicit)
                                            }
                                        )
                                    }
                                }

                                // Teams (docs/teams): composed once opened, then kept; a member strip or the pet can ask for it
                                var hasEverOpenedTeams by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.TEAMS) hasEverOpenedTeams = true
                                val teamsWanted by an.antigem.ui.teams.TeamsNav.pageWanted.collectAsState()
                                LaunchedEffect(teamsWanted) {
                                    if (teamsWanted) {
                                        if (currentViewMode != AppViewMode.TEAMS) {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TEAMS
                                        }
                                        an.antigem.ui.teams.TeamsNav.pageShown()
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val isVisible = currentViewMode == AppViewMode.TEAMS
                                            alpha = if (isVisible) 1f else 0f
                                            translationX = if (isVisible) 0f else 20000f
                                        }
                                        .pageSnapshotSource(AppViewMode.TEAMS, pageOverviewInUse)
                                        .hiddenWhileOffscreen(currentViewMode == AppViewMode.TEAMS && !showPageOverview)
                                ) {
                                    if (hasEverOpenedTeams) {
                                        an.antigem.ui.teams.TeamsScreen(
                                            vm = chatViewModel,
                                            isVisible = currentViewMode == AppViewMode.TEAMS,
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.TEAMS) AppViewMode.CHAT else previousViewMode
                                            },
                                            onShowChat = {
                                                previousViewMode = currentViewMode
                                                currentViewMode = AppViewMode.CHAT
                                            }
                                        )
                                    }
                                }

                                // Private Space (passwords, keys, private notes): composed only while it is the page shown, so nothing of
                                // it exists off screen, and never pictured for the page overview (PageSnapshots skips it)
                                if (currentViewMode == AppViewMode.PRIVATE_SPACE) {
                                    // under the page overview: out of TalkBack's and the keyboard's reach
                                    Box(modifier = Modifier.fillMaxSize().hiddenWhileOffscreen(!showPageOverview)) {
                                        an.antigem.ui.privatespace.PrivateSpaceScreen(
                                            onClose = {
                                                currentViewMode =
                                                    if (previousViewMode == AppViewMode.PRIVATE_SPACE) AppViewMode.CHAT else previousViewMode
                                            }
                                        )
                                    }
                                }

                                // Floating App Switcher Across Whole App (always on; renders on top of Chat, IDE, Terminal, Browser)
                                // Its Terminal needs a shell: SSH, server mode, or the local Linux tools (turned on here when
                                // installed but off); without any, it offers to install the Linux tools instead.
                                val switcherUseSsh by chatViewModel.useSshTerminal.collectAsState(initial = false)
                                val switcherToolsInstalled by chatViewModel.isLocalToolsInstalled.collectAsState(initial = false)
                                val switcherToolsEnabled by chatViewModel.isLocalToolsEnabled.collectAsState(initial = false)
                                var showSwitcherToolsInstall by remember { mutableStateOf(false) }
                                val openTerminalFromSwitcher: () -> Unit = {
                                    val ready = switcherUseSsh ||
                                        an.antigem.data.preferences.AuthPreferences.currentRemoteMode ||
                                        (switcherToolsInstalled && switcherToolsEnabled)
                                    when {
                                        ready -> {
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        }
                                        switcherToolsInstalled -> {
                                            chatViewModel.setLocalToolsEnabled(true)
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        }
                                        else -> showSwitcherToolsInstall = true
                                    }
                                }
                                // Double-tap "back" target: the screen shown just before the current one, however we
                                // got here (switcher, close buttons, other in-app navigation). Tracked separately from
                                // previousViewMode because the close handlers don't update that.
                                var switcherBackTarget by remember { mutableStateOf<AppViewMode?>(null) }
                                var switcherLastSeenMode by remember { mutableStateOf(currentViewMode) }
                                LaunchedEffect(currentViewMode) {
                                    if (currentViewMode != switcherLastSeenMode) {
                                        switcherBackTarget = switcherLastSeenMode
                                        switcherLastSeenMode = currentViewMode
                                    }
                                }
                                // Double-tap on a pill: back to the page shown before (closing the overview if a tap opened it)
                                val switcherNavigateBack: () -> Unit = {
                                    val target = switcherBackTarget
                                    when {
                                        target == null || target == currentViewMode -> Unit
                                        target == AppViewMode.TERMINAL -> openTerminalFromSwitcher()
                                        else -> {
                                            previousViewMode = currentViewMode
                                            currentViewMode = target
                                        }
                                    }
                                    // after the page change, so the overview on screen isn't pictured as the page that was left
                                    showPageOverview = false
                                }
                                // A pill tap (overview mode): open the overview, picturing the shown page first; again closes it
                                val togglePageOverview: () -> Unit = {
                                    if (showPageOverview) {
                                        showPageOverview = false
                                    } else {
                                        an.antigem.ui.components.PageSnapshots.capture(this@MainActivity, currentViewMode)
                                        showPageOverview = true
                                    }
                                }
                                // A two-finger tap anywhere (see dispatchTouchEvent): same as a tap on the pill
                                val currentTogglePageOverview by rememberUpdatedState(togglePageOverview)
                                LaunchedEffect(Unit) { twoFingerTaps.collect { currentTogglePageOverview() } }
                                val openPageFromOverview: (String) -> Unit = { id ->
                                    val mode = when (id) {
                                        "chat" -> AppViewMode.CHAT
                                        "ide" -> AppViewMode.IDE
                                        "browser" -> AppViewMode.BROWSER
                                        "notes" -> AppViewMode.NOTES
                                        "files" -> AppViewMode.FILES
                                        "run" -> AppViewMode.RUN
                                        "private" -> AppViewMode.PRIVATE_SPACE
                                        "network" -> AppViewMode.NETWORK
                                        "teams" -> AppViewMode.TEAMS
                                        else -> null
                                    }
                                    when {
                                        id == "terminal" -> openTerminalFromSwitcher()
                                        mode != null && mode != currentViewMode -> {
                                            previousViewMode = currentViewMode
                                            currentViewMode = mode
                                        }
                                    }
                                    showPageOverview = false // after the page change (see switcherNavigateBack)
                                }
                                val pageOverviewScope = rememberCoroutineScope()
                                an.antigem.ui.components.PageOverview(
                                    visible = showPageOverview,
                                    currentViewMode = currentViewMode,
                                    items = floatingSwitcherItems,
                                    layout = pageOverviewLayout,
                                    chatWorking = chatViewModel.isStreaming,
                                    chatConversation = chatViewModel.currentConversation,
                                    onOpenPage = openPageFromOverview,
                                    onLayoutChange = { layout ->
                                        pageOverviewScope.launch { switcherPrefs.savePageOverviewLayout(layout) }
                                    },
                                    // a tile held and dragged to a new place: the switcher's order (its panel and Settings follow)
                                    onReorder = { order -> chatViewModel.setFloatingSwitcherItems(order) },
                                    onDismiss = { showPageOverview = false },
                                    keepScroll = pageOverviewKeepScroll
                                )
                                an.antigem.ui.components.FloatingSwitcherWidget(
                                    currentViewMode = currentViewMode,
                                    orientation = floatingSwitcherOrientation,
                                    items = floatingSwitcherItems,
                                    autoCollapseTimeoutSec = floatingSwitcherAutoCollapseSec,
                                    savedPosXRatio = floatingSwitcherPosX,
                                    savedPosYRatio = floatingSwitcherPosY,
                                    handleIcon = floatingSwitcherHandleIcon,
                                    scale = floatingSwitcherScale,
                                    tapOpensOverview = switcherTapOpensOverview,
                                    onOpenOverview = togglePageOverview,
                                    positionLocked = switcherLocked,
                                    onPositionLockedChange = { locked ->
                                        lifecycleScope.launch { switcherPrefs.saveFloatingSwitcherLocked(locked) }
                                    },
                                    // the chat stays composed (moved off-screen) under other screens: use it only when shown
                                    bottomAreaTopPx = {
                                        if (currentViewMode == AppViewMode.CHAT && switcherKeepAboveInput) chatBottomAreaTop.value else null
                                    },
                                    onNavigateToChat = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.CHAT
                                    },
                                    onNavigateToIde = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.IDE
                                    },
                                    onNavigateToBrowser = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.BROWSER
                                    },
                                    onNavigateToTerminal = openTerminalFromSwitcher,
                                    onNavigateToNotes = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.NOTES
                                    },
                                    onNavigateToFiles = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.FILES
                                    },
                                    onNavigateToRun = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.RUN
                                    },
                                    onNavigateToPrivateSpace = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.PRIVATE_SPACE
                                    },
                                    onNavigateToNetwork = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.NETWORK
                                    },
                                    onNavigateToTeams = {
                                        previousViewMode = currentViewMode
                                        currentViewMode = AppViewMode.TEAMS
                                    },
                                    onNavigateBack = switcherNavigateBack,
                                    onPositionSaved = { x, y ->
                                        chatViewModel.saveFloatingSwitcherPosition(x, y)
                                    },
                                    onOrientationChange = { chatViewModel.setFloatingSwitcherOrientation(it) }
                                )
                                // The overview pill: a second pill that only opens the page overview (Settings → Appearance)
                                if (overviewPillEnabled) {
                                    val overviewPillScope = rememberCoroutineScope()
                                    an.antigem.ui.components.FloatingSwitcherWidget(
                                        currentViewMode = currentViewMode,
                                        orientation = floatingSwitcherOrientation,
                                        items = floatingSwitcherItems,
                                        autoCollapseTimeoutSec = 0,
                                        savedPosXRatio = overviewPillPosX,
                                        savedPosYRatio = overviewPillPosY,
                                        handleIconOverride = an.antigem.ui.components.PageOverviewPillIcon,
                                        scale = overviewPillScale,
                                        tapOpensOverview = true,
                                        onOpenOverview = togglePageOverview,
                                        positionLocked = switcherLocked,
                                        bottomAreaTopPx = {
                                            if (currentViewMode == AppViewMode.CHAT && switcherKeepAboveInput) chatBottomAreaTop.value else null
                                        },
                                        // it never opens the icon panel
                                        onNavigateToChat = {},
                                        onNavigateToIde = {},
                                        onNavigateToBrowser = {},
                                        onNavigateToTerminal = {},
                                        onNavigateBack = switcherNavigateBack,
                                        onPositionSaved = { x, y ->
                                            overviewPillScope.launch { switcherPrefs.saveOverviewPillPosition(x, y) }
                                        }
                                    )
                                }
                                if (showSwitcherToolsInstall) {
                                    an.antigem.ui.settings.LocalToolsInstallDialog(
                                        authPreferences = chatViewModel.authPreferences,
                                        onOpenTerminal = {
                                            showSwitcherToolsInstall = false
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.TERMINAL
                                        },
                                        onDismiss = { showSwitcherToolsInstall = false }
                                    )
                                }

                                // Commands running: the screen stays on, and on other screens a bubble shows them (tap → Run)
                                an.antigem.ui.run.RunBubbleHost(isRunScreen = currentViewMode == AppViewMode.RUN)

                                // the built-in video player, full screen (from chat videos, tapped paths and Files)
                                an.antigem.ui.components.FullscreenVideoHost()

                                // Files shared or opened from other apps: ask what to do (open in the editor, save to a folder)
                                val incomingFiles by an.antigem.data.files.IncomingShare.pending.collectAsState()
                                val shareScope = rememberCoroutineScope()
                                incomingFiles?.let { items ->
                                    an.antigem.ui.files.IncomingShareDialog(
                                        items = items,
                                        onOpenInEditor = { item -> openIncomingInEditor(item) },
                                        onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
                                        onOpenSavedInIde = { path, name, size ->
                                            shareScope.launch {
                                                when (val r = an.antigem.data.files.IdeFileLauncher.open(path, name, size)) {
                                                    is an.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                                                        previousViewMode = currentViewMode
                                                        currentViewMode = AppViewMode.IDE
                                                    }
                                                    is an.antigem.data.files.IdeFileLauncher.Outcome.Failed ->
                                                        an.antigem.ui.components.AppToastHelper.showToast(r.message, an.antigem.ui.components.ChatToastType.ERROR)
                                                    is an.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                                                        an.antigem.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                                                        previousViewMode = currentViewMode
                                                        currentViewMode = AppViewMode.FILES
                                                    }
                                                }
                                            }
                                        },
                                        onShowInFiles = { folder ->
                                            an.antigem.data.files.ExplorerNav.open("screen", folder)
                                            previousViewMode = currentViewMode
                                            currentViewMode = AppViewMode.FILES
                                        },
                                        onDismiss = { an.antigem.data.files.IncomingShare.clear() }
                                    )
                                }

                                // Floating Video Player Overlay for active background/in-app playback controls
                                an.antigem.ui.components.FloatingVideoPlayerOverlay()

                                // Jarvis: voice orb (only when Jarvis is turned on in Settings)
                                an.antigem.ui.jarvis.JarvisOverlay()

                                // questions only the user may answer (Jarvis' looser approval modes, the AI reply language…)
                                an.antigem.ui.components.UserConfirmHost()
                                // "Add to home screen" anywhere: the icon dialog first (Settings, chats, browser, mini apps)
                                an.antigem.ui.homescreen.ShortcutIconHost(fallback = true)

                                // Real-time floating live diagnostics overlay (JVM Threads, OkHttp queues, connections, lag)
                                if (isFloatingDiagnosticsEnabled) {
                                    an.antigem.ui.components.FloatingDiagnosticsOverlay(
                                        onDismiss = {
                                            chatViewModel.setFloatingDiagnosticsEnabled(false)
                                        }
                                    )
                                }

                                // Floating Network Inspector Bubble (In-app draggable bubble across all screens)
                                if (isNetworkInspectorEnabled && isFloatingNetworkInspectorEnabled) {
                                    an.antigem.ui.components.FloatingNetworkInspectorBubble(
                                        onClick = { showNetworkInspectorDialog = true }
                                    )
                                }

                                // The floating pet (Gemmy and friends: drag/fling, tap, double-tap, long-press menu; reacts to the
                                // agent working). Shown after its one-time intro was answered and while on in Settings → Pets.
                                an.antigem.ui.components.PetOverlay(
                                    prefs = chatViewModel.authPreferences,
                                    agentWorking = chatViewModel.isCurrentChatActivelyRunning,
                                    onOpenSettings = {
                                        chatViewModel.requestViewMode("CHAT")
                                        chatViewModel.requestSettingsSection("PETS")
                                    }
                                )

                                // another chat needs you or has finished: a small banner at the top
                                an.antigem.ui.attention.AttentionBanner()

                                // Global Network Inspector Dialog
                                if (showNetworkInspectorDialog) {
                                    an.antigem.ui.components.NetworkInspectorDialog(
                                        onDismiss = { showNetworkInspectorDialog = false }
                                    )
                                }

                                // The start-up notices, one at a time, a moment apart, never over another dialog (and never during
                                // the first setup, which is on screen instead): the app's update, beta updates turned off, the
                                // settings file rebuilt, the community language's update, then the ones for people who used the
                                // app before the setup existed: the security review and the Terminal icon. When none is open or
                                // waiting the app is "quiet" (StartupGate): the agy update question and the menu tip wait for that.
                                val noticeScope = rememberCoroutineScope()
                                val prefsForNotices = chatViewModel.authPreferences
                                val securityReviewDone by prefsForNotices.hasCompletedSecurityReview.collectAsState(initial = true)
                                val launcherQuestionDone by prefsForNotices.hasSeenTerminalLauncherOnboarding.collectAsState(initial = true)
                                val gemmyIntroDone by prefsForNotices.hasSeenGemmyIntro.collectAsState(initial = true)
                                // "Meet Gemmy" isn't asked after the setup any more (new users pick it on the setup's "Make it
                                // yours" page). Someone from before who never answered it never saw Gemmy: it is marked as
                                // answered with Gemmy off, so Settings → Pets' switch works for them (the pet needs both).
                                LaunchedEffect(setupDone, gemmyIntroDone) {
                                    if (setupDone && !gemmyIntroDone) {
                                        prefsForNotices.setGemmyEnabled(false)
                                        prefsForNotices.setHasSeenGemmyIntro(true)
                                    }
                                }
                                // answered now (their saved flag follows a moment later)
                                var answeredNotices by remember { mutableStateOf(emptySet<String>()) }
                                val otherDialogOpen = showNetworkInspectorDialog || showSwitcherToolsInstall || incomingFiles != null
                                val dueNotice: String? = when {
                                    !appUpdateCheckDone -> null
                                    pendingUpdateInfo != null -> "update"
                                    showBetaOffNotice -> "beta_off"
                                    settingsResetNotice -> "settings_reset"
                                    languageUpdateOffer != null -> "language"
                                    !securityReviewDone && "security" !in answeredNotices -> "security"
                                    !launcherQuestionDone && "terminal_icon" !in answeredNotices -> "terminal_icon"
                                    else -> null
                                }
                                var shownNotice by remember { mutableStateOf<String?>(null) }
                                LaunchedEffect(dueNotice, otherDialogOpen) {
                                    if (dueNotice == null || otherDialogOpen) {
                                        shownNotice = null
                                        return@LaunchedEffect
                                    }
                                    if (shownNotice != dueNotice) {
                                        // a calm moment first (and after the one before closed: not the same dialog coming back)
                                        shownNotice = null
                                        kotlinx.coroutines.delay(if (dueNotice == "update") 300 else 700)
                                        shownNotice = dueNotice
                                    }
                                }
                                SideEffect {
                                    an.antigem.ui.onboarding.StartupGate.set(appUpdateCheckDone && dueNotice == null && shownNotice == null && !otherDialogOpen)
                                }
                                when (shownNotice) {
                                    "update" -> pendingUpdateInfo?.let { updateInfo ->
                                        an.antigem.ui.updater.AppUpdateDialog(
                                            updateInfo = updateInfo,
                                            onDismiss = { pendingUpdateInfo = null }
                                        )
                                    }
                                    // beta updates turned off by this stable version (once)
                                    "beta_off" -> an.antigem.ui.updater.BetaOffNoticeDialog(onDismiss = {
                                        an.antigem.data.updater.BetaUpdates.offNoticeShown(this@MainActivity)
                                        showBetaOffNotice = false
                                    })
                                    // the settings file was damaged and rebuilt (once)
                                    "settings_reset" -> an.antigem.ui.components.SettingsResetNoticeDialog(onDismiss = {
                                        prefsForNotices.dismissSettingsResetNotice()
                                    })
                                    // a newer version of the community language on screen
                                    "language" -> languageUpdateOffer?.let { offer ->
                                        an.antigem.ui.updater.LanguageUpdateDialog(
                                            offer = offer,
                                            onNotNow = { an.antigem.i18n.LanguageUpdateCheck.notNow(this@MainActivity) },
                                            onDone = { an.antigem.i18n.LanguageUpdateCheck.clear() }
                                        )
                                    }
                                    "security" -> an.antigem.ui.onboarding.SecurityReviewDialog(
                                        onComplete = {
                                            answeredNotices = answeredNotices + "security"
                                            noticeScope.launch { prefsForNotices.setHasCompletedSecurityReview(true) }
                                        }
                                    )
                                    // the separate Terminal icon became opt-in: asked again once, "hidden" preselected
                                    "terminal_icon" -> an.antigem.ui.onboarding.TerminalLauncherOnboardingDialog(
                                        initialEnabled = remember { an.antigem.data.preferences.TerminalLauncherManager.isLauncherEnabled(this@MainActivity) },
                                        initialStyle = remember { an.antigem.data.preferences.TerminalLauncherManager.getLauncherStyle(this@MainActivity) },
                                        onConfirm = { enabled, style ->
                                            answeredNotices = answeredNotices + "terminal_icon"
                                            noticeScope.launch {
                                                prefsForNotices.setTerminalLauncherEnabled(enabled)
                                                prefsForNotices.setTerminalLauncherStyle(style)
                                                prefsForNotices.setHasSeenTerminalLauncherOnboarding(true)
                                                an.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(this@MainActivity, enabled, style)
                                            }
                                        },
                                        onDismiss = {
                                            answeredNotices = answeredNotices + "terminal_icon"
                                            noticeScope.launch { prefsForNotices.setHasSeenTerminalLauncherOnboarding(true) }
                                        }
                                    )
                                    else -> Unit
                                }
                            }
                        }
                    }
                    }
                }
            }
            }
        }
        // Guards Android's copy/paste bar bug (crash in LocalFloatingToolbarPopup), see SafeActionModeLayout
        an.antigem.ui.components.SafeActionModeLayout.wrapContent(this)
    }


    // A view the app does not own (e.g. one the system puts in the window) can leave state that
    // cannot be read back on recreate; drop the old view state instead of crashing. Compose
    // rememberSaveable state is restored separately (SavedStateRegistry), so it is not lost.
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        try {
            super.onRestoreInstanceState(savedInstanceState)
        } catch (e: RuntimeException) {
            android.util.Log.w("MainActivity", "Skipped restoring view state", e)
        }
    }

    override fun onResume() {
        super.onResume()
        instanceRef = java.lang.ref.WeakReference(this)
        // the app text size was changed in the floating chat's Settings: start again with it
        if (an.antigem.theme.AppFontScale.read(this) != appFontScaleSaved) {
            recreate()
            return
        }
        if (an.antigem.ui.components.PermissionUtils.hasNotificationPermission(this)) {
            an.antigem.data.service.AntiGemService.start(this, fromForeground = true)
            an.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(this)
        }
        // the chroot's DNS: a network switch the callback missed while AntiGem was in the background (no root call when unchanged)
        val chroot = an.antigem.data.local.chroot.ChrootManager
        if (chroot.isActiveNow()) chroot.scope.launch { chroot.refreshDns(applicationContext) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingFileIntent(intent)
        handleJarvisIntent(intent)
        handleVoiceCallIntent(intent)
        // the capture notification's tap: the Network page (also on a cold start, through the first page shown)
        if (an.antigem.ui.netcap.NetFloating.handleIntent(intent)) chatViewModel.requestViewMode("NETWORK")
        an.antigem.data.homescreen.HomeRouter.handle(this, chatViewModel, intent)
    }

    /**
     * One time after the update that made the separate terminal icon opt-in: if the icon is on (most users only got it by
     * confirming the old first-launch dialog, which had it preselected), switch it off and show that dialog again with
     * "hidden" preselected, so people who really use it can turn it back on with one tap.
     */
    private fun resetTerminalLauncherOnce() {
        val prefs = chatViewModel.authPreferences
        if (!prefs.takeTerminalLauncherResetSync()) return
        val launcher = an.antigem.data.preferences.TerminalLauncherManager
        if (!launcher.isLauncherEnabled(this)) return
        launcher.applyLauncherSetting(this, enabled = false, style = launcher.getLauncherStyle(this))
        lifecycleScope.launch {
            prefs.setTerminalLauncherEnabled(false)
            prefs.setHasSeenTerminalLauncherOnboarding(false)
        }
    }

    /**
     * The Jarvis Quick Settings tile opened the app: start listening once the window is in front. Only for an intent
     * the app signed: this screen is exported, and another app must not switch the microphone on.
     */
    private fun handleJarvisIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(an.antigem.data.jarvis.JarvisTileService.EXTRA_TALK, false) != true) return
        intent.removeExtra(an.antigem.data.jarvis.JarvisTileService.EXTRA_TALK)
        if (!an.antigem.data.security.AppIntentKey.isTrusted(this, intent, an.antigem.data.security.AppIntentKey.JARVIS_TALK)) return
        window.decorView.postDelayed({
            if (an.antigem.data.jarvis.JarvisController.isAttached) an.antigem.data.jarvis.JarvisController.startListening()
        }, 700)
    }

    /** The Voice call tile or shortcut opened the app: the chat screen starts the call once the server is up (signed only). */
    private fun handleVoiceCallIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(an.antigem.data.voice.VoiceCallLauncher.EXTRA_START_CALL, false) != true) return
        intent.removeExtra(an.antigem.data.voice.VoiceCallLauncher.EXTRA_START_CALL)
        if (!an.antigem.data.security.AppIntentKey.isTrusted(this, intent, an.antigem.data.security.AppIntentKey.VOICE_CALL)) return
        an.antigem.data.voice.VoiceCallLauncher.requestStart()
    }

    /**
     * Files opened with or shared to AntiGem. Shared conversations (.antigem) import directly; everything else (one file,
     * many files, or plain text / code) asks first: open in the code editor, preview, or save to a folder.
     */
    private fun handleIncomingFileIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val share = an.antigem.data.files.IncomingShare
        // links (OAuth callbacks, web pages) are not files
        val fileUris = share.urisOf(intent).filter { it.scheme == "content" || it.scheme == "file" }
        // another app can't make AntiGem open AntiGem's own private files (logins, keys, settings) for it
        val uris = fileUris.filter { an.antigem.data.files.IncomingUriGuard.allowed(this, intent, it) }
        if (uris.size < fileUris.size) an.antigem.data.files.IncomingUriGuard.toastRefused(this)
        if (fileUris.isNotEmpty() && uris.isEmpty()) return
        if (uris.isEmpty()) {
            if (action == Intent.ACTION_SEND) {
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (!text.isNullOrBlank()) share.offer(listOf(share.textItem(text, intent.getStringExtra(Intent.EXTRA_SUBJECT))))
            }
            return
        }
        val items = uris.map { share.describe(this, it, intent.type) }
        if (items.size == 1) {
            val item = items.first()
            val lower = item.name.lowercase()
            if (lower.endsWith(".antigem")) {
                chatViewModel.loadSharedConversationFromUri(this, item.uri!!, item.name)
                return
            }
            // a mini app package opened with / shared to "AntiGem" instead of "Mini app installer": install it
            if (lower.endsWith(".agapp") || intent.type == an.antigem.data.miniapps.MiniAppSigning.MIME) {
                val install = Intent(this, an.antigem.ui.miniapps.MiniAppInstallActivity::class.java).setAction(Intent.ACTION_VIEW)
                    .setDataAndType(item.uri, an.antigem.data.miniapps.MiniAppSigning.MIME).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // a private uri got here only from AntiGem itself (checked above): the installer may open it too
                if (an.antigem.data.files.IncomingUriGuard.isAntiGemPrivate(this, item.uri!!)) an.antigem.data.files.IncomingUriGuard.signOwn(this, install)
                startActivity(install)
                return
            }
            // exported trajectories can arrive without the .antigem name: peek at the header
            val kind = item.kind
            if (kind == an.antigem.data.files.FileKind.DATA || kind == an.antigem.data.files.FileKind.TEXT ||
                kind == an.antigem.data.files.FileKind.BINARY
            ) {
                val header = try {
                    contentResolver.openInputStream(item.uri!!)?.bufferedReader(Charsets.UTF_8)?.use {
                        val chars = CharArray(150)
                        val read = it.read(chars, 0, 150)
                        if (read > 0) String(chars, 0, read) else ""
                    } ?: ""
                } catch (_: Exception) {
                    ""
                }
                if (header.contains("\"antigem_trajectory\"")) {
                    chatViewModel.loadSharedConversationFromUri(this, item.uri!!, item.name)
                    return
                }
            }
        }
        share.offer(items)
    }

    /** "Open in code editor" from the share dialog. */
    private fun openIncomingInEditor(item: an.antigem.data.files.IncomingItem) {
        val uri = item.uri
        when {
            item.text != null -> {
                an.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(
                    path = "shared-text:${System.currentTimeMillis()}/${item.name}",
                    name = item.name,
                    content = item.text,
                    isExternal = true
                )
                chatViewModel.requestViewMode("IDE")
            }
            // the IDE's image viewer reads a file path: keep a private copy for it
            item.kind == an.antigem.data.files.FileKind.IMAGE && uri != null -> lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
                    val dest = java.io.File(dir, item.name)
                    contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        an.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(dest.absolutePath, item.name, "")
                        chatViewModel.requestViewMode("IDE")
                    }
                } catch (e: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        an.antigem.ui.components.AppToastHelper.showToast(L.app.mainActivity.couldNotOpenName(item.name), an.antigem.ui.components.ChatToastType.ERROR)
                    }
                }
            }
            uri != null -> chatViewModel.openFileInIdeDirectly(this, uri)
        }
    }
}
