package an.antigem.ui.miniapps

import an.antigem.data.miniapps.MiniApp
import an.antigem.data.miniapps.MiniAppError
import an.antigem.data.miniapps.MiniAppNotify
import an.antigem.data.miniapps.MiniAppPermissions
import an.antigem.data.miniapps.MiniAppRuntime
import an.antigem.data.miniapps.MiniApps
import an.antigem.data.preferences.AuthPreferences
import an.antigem.i18n.L
import an.antigem.theme.ThemeManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

// Merged from MiniAppHost.kt
/** What a page (MiniAppPage) needs from whatever shows it: an activity on screen, or nothing (a background task). */
interface MiniAppHost {
    val context: Context
    val isDark: Boolean
    val backgroundColor: Int
    val isPushed: Boolean
    /** On screen right now (resumed). */
    val isForeground: Boolean
    fun onPageVisible(p: MiniAppPage)
    fun onRendererGone(p: MiniAppPage)
    fun onManifestChanged(newApp: MiniApp)
    fun toast(text: String, long: Boolean)
    suspend fun showDialog(d: NativeDialog): Any?
    suspend fun requestPermission(app: MiniApp, name: String): MiniAppPermissions.State
    suspend fun androidPermissions(perms: Array<String>): Boolean
    suspend fun pickFiles(accept: String, multiple: Boolean): List<Uri>
    /** A photo (or a video) taken with the camera app for <input type=file capture>, or null when cancelled. */
    suspend fun capture(video: Boolean): Uri?
    suspend fun pickDate(value: String, title: String): String?
    suspend fun pickTime(value: String): String?
    /** A folder on this phone, chosen in AntiGem's file explorer (real path), or null when cancelled. */
    suspend fun pickFolder(title: String): java.io.File?
    fun setStatusBar(color: String)
    fun push(path: String)
    fun closePage()
    fun closeApp()
    fun showConsole()
    fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback)
    fun hideFullscreen()
    fun startActivity(intent: Intent)
}

/** A background task has no screen: anything that needs the user fails with NotSupportedError. */
class BackgroundTaskHost(override val context: Context, private val onCrash: () -> Unit) : MiniAppHost {
    override val isDark: Boolean = runCatching {
        when (AuthPreferences(context).getThemeModeSync()) {
            "DARK" -> true
            "LIGHT" -> false
            else -> (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    }.getOrDefault(false)
    override val backgroundColor: Int = (ThemeManager.resolvedColors(ThemeManager.themeFor(isDark))["background"] ?: 0xFF000000).toInt()
    override val isPushed = false
    override val isForeground = false

    private fun noUi(what: String): Nothing = throw MiniAppError("NotSupportedError", "$what is not available in a background task")

    override fun onPageVisible(p: MiniAppPage) {}
    override fun onRendererGone(p: MiniAppPage) = onCrash()
    override fun onManifestChanged(newApp: MiniApp) {}
    override fun toast(text: String, long: Boolean) {}
    override suspend fun showDialog(d: NativeDialog): Any? = noUi(L.miniapps.miniAppHost.aDialog)
    override suspend fun requestPermission(app: MiniApp, name: String) = MiniAppPermissions.state(context, app, name)
    override suspend fun androidPermissions(perms: Array<String>) = false
    override suspend fun pickFiles(accept: String, multiple: Boolean): List<Uri> = noUi(L.miniapps.miniAppHost.pickingFiles)
    override suspend fun capture(video: Boolean): Uri? = noUi(L.miniapps.miniAppHost.theCamera)
    override suspend fun pickDate(value: String, title: String): String? = noUi(L.miniapps.miniAppHost.aDatePicker)
    override suspend fun pickTime(value: String): String? = noUi(L.miniapps.miniAppHost.aTimePicker)
    override suspend fun pickFolder(title: String): java.io.File? = noUi(L.miniapps.miniAppHost.pickingAFolder)
    override fun setStatusBar(color: String) {}
    override fun push(path: String) = noUi(L.miniapps.miniAppHost.openingAPage)
    override fun closePage() {}
    override fun closeApp() {}
    override fun showConsole() {}
    override fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) = callback.onCustomViewHidden()
    override fun hideFullscreen() {}
    override fun startActivity(intent: Intent) = noUi(L.miniapps.miniAppHost.openingAnotherApp)
}

// Merged from MiniAppInstallActivity.kt
/**
 * AntiGem's mini app installer, the way Android's package installer is for .apk files: tapping an .agapp in
 * WhatsApp, Telegram, Gmail, Files, a browser's downloads or AntiGem's own file explorer (or sharing one to
 * "Mini app") opens this over the app it came from: install / update screen, then Open / Done.
 */
class MiniAppInstallActivity : ComponentActivity() {
    private var source by mutableStateOf<InstallSource?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = sourceOf(intent)
        if (source == null) { finish(); return }
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        setContent {
            MaterialTheme(colorScheme = ThemeManager.schemeOf(ThemeManager.themeFor(dark))) {
                source?.let { s -> key(s) { PackageInstaller(s) { finish() } } }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        sourceOf(intent)?.let { source = it }
    }

    private fun sourceOf(i: Intent?): InstallSource? {
        @Suppress("DEPRECATION")
        val uri: Uri? = when (i?.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> i.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (uri == null || (uri.scheme != "content" && uri.scheme != "file")) return null
        // another app can't point the installer at AntiGem's own private files (file:// or AntiGem's own providers)
        if (!an.antigem.data.files.IncomingUriGuard.allowed(this, i, uri)) {
            an.antigem.data.files.IncomingUriGuard.toastRefused(this)
            return null
        }
        return InstallSource.FromUri(uri)
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}

// Merged from MiniAppLaunchActivity.kt
/**
 * Invisible entry point for home-screen shortcuts and notification taps / buttons. It brings the mini app forward
 * the way Recents does (same page, pushed pages kept) or starts it, hands over the notification event, and goes.
 */
class MiniAppLaunchActivity : Activity() {
    companion object {
        fun intent(context: Context, appId: String): Intent = Intent(context, MiniAppLaunchActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("antigem-miniapp://app/" + Uri.encode(appId)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // antigem-miniapp://app/<id>[/<path>][?query]: a deep link (also how shortcuts open apps)
        val link = intent.data?.takeIf { it.scheme == "antigem-miniapp" }
        val appId = intent.getStringExtra(MiniAppNotify.EXTRA_APP) ?: link?.pathSegments?.firstOrNull()
        val app = appId?.let { MiniApps.find(this, it) }
        if (app != null) {
            val notif = intent.getStringExtra(MiniAppNotify.EXTRA_NOTIF)
            val notifAction = intent.getStringExtra(MiniAppNotify.EXTRA_ACTION) ?: "tap"
            // a notification event only from the app's own notification (signed for this app, tag and action): an
            // intent:// link on a website reaches this screen too, and must not press the app's buttons
            if (notif != null && an.antigem.data.security.AppIntentKey.isTrusted(
                    this, intent, an.antigem.data.security.AppIntentKey.miniAppNotification(app.id, notif, notifAction))
            ) {
                val event = JSONObject().put("id", notif).put("action", notifAction)
                // the app is coming forward: the event waits for its page to be on screen
                MiniAppRuntime.deliverNotificationEvent(this, app, event, preferBackground = false)
            }
            if (link != null && link.pathSegments.size > 1) {
                // a link into the app: it decides where to go (AntiGem.on('intent', …) with action "view")
                val params = JSONObject().apply { link.queryParameterNames.forEach { put(it, link.getQueryParameter(it)) } }
                MiniAppRuntime.deliverIntent(app.id, JSONObject().put("action", "view").put("url", link.toString())
                    .put("path", link.pathSegments.drop(1).joinToString("/")).put("params", params).put("from", JSONObject().put("id", "link").put("name", "Link")))
            }
            MiniAppActivity.launch(this, app.id)
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
