package an.antigem.ui.browser

import an.antigem.BuildConfig
import an.antigem.i18n.L
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Merged from BrowserAutomationController.kt
/** Extension-owned automation leases. Expiring leases also recover input after a worker crashes. */
object BrowserAutomationController {
    private val handler = Handler(Looper.getMainLooper())
    private val busy = mutableMapOf<String, MutableMap<String, Long>>()
    private val locks = mutableMapOf<String, MutableSet<String>>()

    fun update(tab: BrowserTabSession, owner: String, working: Boolean? = null, locked: Boolean? = null) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (working != null) {
            val owners = busy.getOrPut(tab.id) { mutableMapOf() }
            if (working) owners[owner] = System.currentTimeMillis() + 60_000 else owners.remove(owner)
        }
        if (locked != null) {
            val owners = locks.getOrPut(tab.id) { mutableSetOf() }
            if (locked) owners.add(owner) else owners.remove(owner)
        }
        sync(tab)
        handler.postDelayed({ sync(tab) }, 61_000)
    }

    private fun sync(tab: BrowserTabSession) {
        busy[tab.id]?.entries?.removeAll { it.value < System.currentTimeMillis() }
        tab.aiBusy = !busy[tab.id].isNullOrEmpty()
        tab.aiLocked = !locks[tab.id].isNullOrEmpty()
        if (!tab.aiLocked) tab.userUnlocked = false
        BrowserSessionManager.instance.setAutomationInput(tab, tab.aiBusy)
    }

    fun release(owner: String) {
        handler.post {
            busy.values.forEach { it.remove(owner) }
            locks.values.forEach { it.remove(owner) }
            BrowserSessionManager.instance.tabs.forEach { sync(it) }
        }
    }
}

// Merged from BrowserIdentity.kt
/**
 * How the in-app browser presents itself to websites.
 *
 * Google's sign-in risk checks compare the User-Agent string, the Sec-CH-UA client hints and the
 * X-Requested-With header with each other and with earlier sessions. A browser that looks like
 * plain Chrome, the same way every launch, passes far more often than one with random or
 * contradicting markers. Phones still differ from each other the same way real Chrome installs do:
 * by Chrome version (from each phone's WebView) and by device model (in high-entropy client hints).
 */
object BrowserIdentity {
    private const val WEBVIEW_BRAND = "Android WebView"
    private const val CHROME_BRAND = "Google Chrome"

    /** WebView's own metadata, captured from the first WebView before anything was overridden. */
    @Volatile
    private var defaultMetadata: UserAgentMetadata? = null

    /** Pages where nothing may be injected and no DevTools session may be attached. */
    fun isGoogleSignInUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "accounts.youtube.com" ||
            host == "myaccount.google.com" ||
            Regex("""^accounts\.google\.[a-z.]+$""").matches(host)
    }

    fun chromeFullVersion(userAgent: String): String {
        Regex("""Chrome/(\d+\.\d+\.\d+\.\d+)""").find(userAgent)?.groupValues?.get(1)?.let { return it }
        Regex("""Chrome/(\d+)""").find(userAgent)?.groupValues?.get(1)?.let { return "$it.0.0.0" }
        return "0.0.0.0"
    }

    private fun chromeMajorVersion(context: Context) =
        chromeFullVersion(WebSettings.getDefaultUserAgent(context)).substringBefore('.')

    /**
     * The reduced UA that Chrome for Android sends on every phone ("Android 10; K"), with this
     * phone's real Chrome major version. Tablets drop "Mobile" like Chrome does.
     */
    fun mobileUserAgent(context: Context): String {
        val mobile = if (WebSettings.getDefaultUserAgent(context).contains(" Mobile")) " Mobile" else ""
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${chromeMajorVersion(context)}.0.0.0$mobile Safari/537.36"
    }

    /** The UA Chrome for Android sends for "Desktop site". */
    fun desktopUserAgent(context: Context): String =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${chromeMajorVersion(context)}.0.0.0 Safari/537.36"

    /** True when client hints (header and navigator.userAgentData) can be set natively. */
    fun canSetClientHints() = WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)

    /** Applies the UA string, matching client hints and the X-Requested-With removal to one WebView. */
    fun applyTo(settings: WebSettings, context: Context, desktop: Boolean) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
        }
        if (canSetClientHints()) {
            val base = defaultMetadata ?: WebSettingsCompat.getUserAgentMetadata(settings).also { defaultMetadata = it }
            runCatching { WebSettingsCompat.setUserAgentMetadata(settings, chromeMetadata(base, desktop)) }
        }
        settings.userAgentString = if (desktop) desktopUserAgent(context) else mobileUserAgent(context)
    }

    /**
     * WebView's metadata with "Android WebView" renamed to "Google Chrome". The GREASE brand,
     * versions and brand order stay as WebView generated them, which is the same list Chrome of
     * this version sends.
     */
    private fun chromeMetadata(base: UserAgentMetadata, desktop: Boolean): UserAgentMetadata {
        val brands = base.brandVersionList.map { brand ->
            if (brand.brand == WEBVIEW_BRAND) UserAgentMetadata.BrandVersion.Builder(brand).setBrand(CHROME_BRAND).build() else brand
        }.toMutableList()
        if (brands.none { it.brand == CHROME_BRAND }) {
            brands.firstOrNull { it.brand == "Chromium" }?.let {
                brands.add(UserAgentMetadata.BrandVersion.Builder(it).setBrand(CHROME_BRAND).build())
            }
        }
        val builder = UserAgentMetadata.Builder(base).setBrandVersionList(brands)
        if (desktop) {
            builder.setPlatform(L.browser.identity.linux).setPlatformVersion("").setArchitecture("x86").setBitness(64)
                .setModel("").setMobile(false).setWow64(false)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) {
            builder.setFormFactors(listOf(if (desktop) UserAgentMetadata.FORM_FACTOR_DESKTOP else UserAgentMetadata.FORM_FACTOR_MOBILE))
        }
        return builder.build()
    }
}

// Merged from ExtensionSkills.kt
/** One skill of a custom plugin: `skills/<name>.md`, with optional detail files in `skills/<name>/`. */
data class ExtensionSkill(
    val name: String,
    val title: String,
    val description: String,
    val path: String,
    val detailDir: String?
)

/**
 * Reads a plugin's skills the same way the extension host's `get_skills` tool does
 * (assets/browser-runtime/skills.mjs), so the chat's `/plu` picker matches what the model sees.
 */
object ExtensionSkills {
    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val FRONT = Regex("^---\\r?\\n([\\s\\S]*?)\\r?\\n---\\r?\\n?")
    private val BLOCK_START = Regex("^(#|```|[-*]\\s|\\d+\\.\\s|\\||>).*")
    private const val PEEK_CHARS = 16 * 1024

    fun list(pluginDir: File): List<ExtensionSkill> {
        val root = File(pluginDir, "skills")
        val files = root.listFiles() ?: return emptyList()
        return files.filter { it.isFile && it.name.endsWith(".md", ignoreCase = true) && NAME.matches(it.name.dropLast(3)) }
            .map { file ->
                val name = file.name.dropLast(3)
                val (title, description) = describe(peek(file), name)
                val details = File(root, name)
                ExtensionSkill(name, title, description, file.absolutePath, details.takeIf { it.isDirectory }?.absolutePath)
            }
            .sortedBy { it.name }
    }

    private fun peek(file: File): String = runCatching {
        file.bufferedReader().use { reader ->
            val buffer = CharArray(PEEK_CHARS)
            var count = 0
            while (count < buffer.size) { val n = reader.read(buffer, count, buffer.size - count); if (n < 0) break; count += n }
            String(buffer, 0, count)
        }
    }.getOrDefault("")

    /** Title and description from optional `---` frontmatter, else the first heading and paragraph. */
    internal fun describe(text: String, fallback: String): Pair<String, String> {
        var body = text
        val meta = mutableMapOf<String, String>()
        FRONT.find(text)?.let { match ->
            body = text.substring(match.range.last + 1)
            match.groupValues[1].lines().forEach { line ->
                Regex("^([A-Za-z_-]+):\\s*(.*)$").find(line)?.let {
                    meta[it.groupValues[1].lowercase()] = it.groupValues[2].trim().removeSurrounding("\"").removeSurrounding("'")
                }
            }
        }
        val lines = body.lines()
        val headingIndex = lines.indexOfFirst { Regex("^#\\s+\\S.*").matches(it) }
        var description = meta["description"].orEmpty()
        if (description.isEmpty()) {
            val paragraph = mutableListOf<String>()
            for (line in lines.drop(headingIndex + 1)) {
                val t = line.trim()
                if (t.isEmpty()) { if (paragraph.isNotEmpty()) break else continue }
                if (BLOCK_START.matches(t)) { if (paragraph.isNotEmpty()) break else continue }
                paragraph.add(t)
            }
            description = paragraph.joinToString(" ").replace(Regex("[*_`]"), "").replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        }
        if (description.length > 240) description = description.take(237).trimEnd() + "…"
        val title = meta["name"] ?: meta["title"] ?: lines.getOrNull(headingIndex)?.replace(Regex("^#\\s+"), "")?.trim() ?: fallback
        return title to description
    }
}

// Merged from WebDebug.kt
/**
 * WebView debugging (DevTools) only while something of AntiGem uses it. While it is on, the shell user (adb, Wireless
 * debugging, every app allowed in Shizuku) and root can attach to every WebView of the app: chat, Google sign-in, mini
 * apps. Holders: "plugins" (an enabled plugin: the plugin host drives tabs through DevTools), "cdp" (browser_mcp's
 * DevTools sessions), "rea" (REA's DevTools bridge). It goes off [IDLE_OFF_MS] after the last holder let go. Debug
 * builds keep it on.
 */
object WebDebug {
    private const val IDLE_OFF_MS = 120_000L
    private val holders = ConcurrentHashMap.newKeySet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val off = Runnable { if (holders.isEmpty()) apply(false) }

    /** [who] needs DevTools now: on at once (on the main thread when called from it, else posted first thing). */
    fun hold(who: String) {
        holders.add(who)
        main.removeCallbacks(off)
        apply(true)
    }

    fun drop(who: String) {
        holders.remove(who)
        if (holders.isEmpty()) {
            main.removeCallbacks(off)
            main.postDelayed(off, IDLE_OFF_MS)
        }
    }

    fun set(who: String, on: Boolean) = if (on) hold(who) else drop(who)

    private fun apply(on: Boolean) {
        val want = on || BuildConfig.DEBUG
        val run = Runnable { runCatching { WebView.setWebContentsDebuggingEnabled(want) } }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.postAtFrontOfQueue(run)
    }
}
