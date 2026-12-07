package an.antigem.crash

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Merged from CrashBreadcrumbs.kt
/**
 * What the user did just before a crash, for [CrashHandler]'s report: the last screens shown (activities and the main
 * pages), whether the app was on screen, and the open chat's agent. Memory only (nothing is written until a crash) and
 * a few array writes per screen change, so it costs nothing while the app runs. Only screen and agent names are kept,
 * never chat titles, paths or text.
 */
object CrashBreadcrumbs {
    private const val SIZE = 15

    private val times = LongArray(SIZE)
    private val events = arrayOfNulls<String>(SIZE)
    private var next = 0
    private var count = 0

    /** Activities started and not stopped yet: more than 0 means the app is on screen. */
    @Volatile
    private var started = 0

    /** Agent of the chat on screen (AgentKind name), "none" without one. Set by ChatViewModel. */
    @Volatile
    var chatAgent: String? = null

    /** Records one step (one short line, no line breaks). */
    fun add(event: String) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            times[next] = now
            events[next] = event
            next = (next + 1) % SIZE
            if (count < SIZE) count++
        }
    }

    val isInForeground: Boolean get() = started > 0

    /** The recorded steps, oldest first, as "HH:mm:ss  event" lines. */
    fun lines(): List<String> {
        val copyTimes = LongArray(SIZE)
        val copyEvents = arrayOfNulls<String>(SIZE)
        val n: Int
        val start: Int
        synchronized(this) {
            times.copyInto(copyTimes)
            events.copyInto(copyEvents)
            n = count
            start = (next - count + SIZE) % SIZE
        }
        val format = SimpleDateFormat("HH:mm:ss", Locale.US)
        return (0 until n).map { i ->
            val at = (start + i) % SIZE
            "${format.format(Date(copyTimes[at]))}  ${copyEvents[at]}"
        }
    }

    /** Records activities being shown and the app going to the background. */
    val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            started++
        }

        override fun onActivityResumed(activity: Activity) {
            add("${activity.javaClass.simpleName} shown")
        }

        override fun onActivityStopped(activity: Activity) {
            started = maxOf(0, started - 1)
            // (not for a rotation or theme change: the activity comes straight back)
            if (started == 0 && !activity.isChangingConfigurations) add("app in background")
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}

// Merged from CrashReportScrubber.kt
/**
 * Takes private details out of a crash report before it is shown and can leave the phone (a public GitHub issue, a
 * copy, a share): the app's folders, IP addresses, the hosts in URLs, e-mail and user@host names, and anything that
 * looks like a token or key. The stack trace (classes, methods, lines) stays as it is.
 */
object CrashReportScrubber {
    private val ipv4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val ipv6 = Regex("""\b(?:[0-9a-fA-F]{1,4}:){3,7}[0-9a-fA-F]{1,4}\b""")
    private val urlHost = Regex("""\b([a-zA-Z][a-zA-Z0-9+.-]*://)(?:[^/\s@]+@)?[^/\s:"'?#]+""")
    private val email = Regex("""\b[\w.+-]+@[\w-]+(?:\.[\w-]+)+\b""")
    private val quotedHost = Regex("""(?i)(\bhost\s+")([^"]+)(")""")
    private val keyValue = Regex("""(?i)\b(token|access_token|refresh_token|key|apikey|api_key|secret|password|passwd|pass|auth|sig|signature|code|session|cookie|csrf)(\s*[=:]\s*)([^\s&,;"']+)""")
    private val bearer = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val longSecret = Regex("""\b[A-Za-z0-9_\-+/=]{32,}\b""")
    private val secretHeader = Regex("""x-ag[a-z0-9 ]{12}_9qx""", RegexOption.IGNORE_CASE)

    fun scrub(context: Context, report: String): String {
        var s = report
        val pkg = Regex.escape(context.packageName)
        // the app's home first (the common case), then the rest of its data folder
        s = s.replace(Regex("""/data/(?:data|user/\d+)/$pkg/files/home"""), "~")
        s = s.replace(Regex("""/data/(?:data|user/\d+|user_de/\d+)/$pkg"""), "<app>")
        s = s.replace(Regex("""/storage/emulated/\d+"""), "/sdcard")
        s = s.replace(secretHeader, "<secret header>")
        s = s.replace(bearer) { "${it.groupValues[1]} <hidden>" }
        s = s.replace(keyValue) { "${it.groupValues[1]}${it.groupValues[2]}<hidden>" }
        s = s.replace(urlHost) { "${it.groupValues[1]}<host>" }
        s = s.replace(email, "<user@host>")
        s = s.replace(quotedHost) { "${it.groupValues[1]}<host>${it.groupValues[3]}" }
        s = s.replace(ipv4, "<ip>")
        s = s.replace(ipv6, "<ip>")
        s = s.replace(longSecret, "<hidden>")
        return s
    }
}
