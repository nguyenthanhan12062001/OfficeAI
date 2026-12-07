package an.antigem.data.security

import an.antigem.MainActivity
import an.antigem.R
import an.antigem.data.clipboard.SafeClipboard
import an.antigem.i18n.L
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

// Merged from AppIntentKey.kt
/**
 * Tells "AntiGem itself sent this intent" from "another app sent it" on exported screens. `getReferrer()` can be faked
 * and `getCallingPackage()` is empty for a plain startActivity, so the app signs its own intents with a secret other
 * apps can't know: [EXTRA_SIG] = HMAC-SHA256(key, purpose).
 *
 * The purpose ties a signature to one action, so a leaked one unlocks only that: a home-screen link's URI, "jarvis-talk",
 * "voice-call", "miniapp-notif:<app>:<tag>:<action>", "open-own-uri". Signatures only travel in explicit intents and
 * PendingIntents to AntiGem's own components, never through a chooser (other apps would see them).
 *
 * The key is the home-screen links' key (prefs `home_links` / `key`): [rotate] renews it for everything at once.
 */
object AppIntentKey {
    const val EXTRA_SIG = "an.antigem.extra.SIG"

    const val JARVIS_TALK = "jarvis-talk"
    const val VOICE_CALL = "voice-call"
    const val OPEN_OWN_URI = "open-own-uri"
    fun miniAppNotification(appId: String, tag: String, action: String) = "miniapp-notif:$appId:$tag:$action"

    private const val PREFS = "home_links"
    private const val KEY = "key"

    @Volatile private var cachedKey: String? = null

    /** The raw key (only [an.antigem.data.homescreen.HomeLinks] needs it, to recognize links made before signatures). */
    @Synchronized
    internal fun key(context: Context): String {
        cachedKey?.let { return it }
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val k = p.getString(KEY, null) ?: newKey().also { p.edit().putString(KEY, it).commit() }
        cachedKey = k
        return k
    }

    /** A new key: every signature made before stops working (home-screen links are signed again by their owner). */
    @Synchronized
    fun rotate(context: Context) {
        val k = newKey()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, k).commit()
        cachedKey = k
    }

    private fun newKey(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun signature(context: Context, purpose: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key(context).toByteArray(), "HmacSHA256"))
        return mac.doFinal(purpose.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Puts the signature for [purpose] in [intent] (an explicit intent to one of AntiGem's own components). */
    fun sign(context: Context, intent: Intent, purpose: String): Intent = intent.putExtra(EXTRA_SIG, signature(context, purpose))

    fun isTrusted(context: Context, intent: Intent?, purpose: String): Boolean {
        val given = intent?.getStringExtra(EXTRA_SIG) ?: return false
        return MessageDigest.isEqual(given.toByteArray(), signature(context, purpose).toByteArray())
    }
}

// Merged from LocalPorts.kt
/**
 * The ports AntiGem's own servers on 127.0.0.1 actually got (a server moves on when its default port is taken, some
 * take a random one). Mini apps with the "localhost" permission may never reach them (MiniAppPermissions).
 * Entries stay until the app ends: a port AntiGem used once just stays closed to mini apps.
 */
object LocalPorts {
    private val ports = ConcurrentHashMap.newKeySet<Int>()

    fun add(port: Int) {
        if (port > 0) ports.add(port)
    }

    fun all(): Set<Int> = ports.toSet()
}

// Merged from SecretClipboard.kt
/**
 * Copies a secret (a token, a login code, a secret header): marked sensitive, so Android 13+ hides it in the copy
 * preview and keyboards leave it out of their clipboard history. Older Android versions ignore the mark.
 */
object SecretClipboard {
    // ClipDescription.EXTRA_IS_SENSITIVE (API 33); the plain name works on older SDK levels to compile against
    private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    /** False, after an error toast, when nothing was copied (too big for the clipboard, see [SafeClipboard]). */
    fun copy(context: Context, label: String, text: String): Boolean {
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply { putBoolean(EXTRA_IS_SENSITIVE, true) }
        return SafeClipboard.copy(context, clip)
    }
}

// Merged from UserConfirm.kt
/**
 * Asks the user on screen before an agent, Jarvis or a mini app does something only the user should decide (looser
 * approval modes, the AI reply language…). [ask] waits for a tap on [an.antigem.ui.components.UserConfirmHost] (shown
 * over the app and over mini apps); nothing answered in time counts as "no". When no AntiGem screen is in front, a
 * notification opens the app, where the question waits.
 */
object UserConfirm {
    class Request internal constructor(
        val id: Long,
        val title: String,
        val message: String,
        val confirmLabel: String,
        internal val answer: CompletableDeferred<Boolean>
    )

    private const val CHANNEL = "user_confirm"
    private const val NOTIF_ID = 7731
    private const val TIMEOUT_MS = 120_000L

    private val ids = AtomicLong(0)
    private val shownHosts = AtomicInteger(0)
    private val queue = MutableStateFlow<List<Request>>(emptyList())
    val requests: StateFlow<List<Request>> = queue.asStateFlow()

    /** True only after the user tapped [confirmLabel]; false for "Don't allow", dismissing, or no answer in time. */
    suspend fun ask(context: Context, title: String, message: String, confirmLabel: String = L.common.allow): Boolean {
        val r = Request(ids.incrementAndGet(), title, message, confirmLabel, CompletableDeferred())
        synchronized(queue) { queue.value = queue.value + r }
        if (shownHosts.get() == 0) notifyWaiting(context.applicationContext, title)
        return try {
            withTimeoutOrNull(TIMEOUT_MS) { r.answer.await() } ?: false
        } finally {
            r.answer.complete(false)
            val left = synchronized(queue) { queue.value = queue.value.filter { it.id != r.id }; queue.value }
            if (left.isEmpty()) runCatching { NotificationManagerCompat.from(context).cancel(NOTIF_ID) }
        }
    }

    fun answer(r: Request, ok: Boolean) {
        r.answer.complete(ok)
        synchronized(queue) { queue.value = queue.value.filter { it.id != r.id } }
    }

    /** A host on a screen in front started (true) or stopped (false) showing the questions. */
    fun hostShown(shown: Boolean) {
        if (shown) shownHosts.incrementAndGet() else shownHosts.updateAndGet { maxOf(0, it - 1) }
    }

    private fun notifyWaiting(context: Context, title: String) = runCatching {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return@runCatching
        if (Build.VERSION.SDK_INT >= 26) {
            val sys = context.getSystemService(NotificationManager::class.java)
            if (sys.getNotificationChannel(CHANNEL) == null) {
                sys.createNotificationChannel(
                    NotificationChannel(CHANNEL, L.security.userConfirm.confirmations, NotificationManager.IMPORTANCE_HIGH).apply {
                        description = L.security.userConfirm.questionsThatNeedYourOkBefore
                    }
                )
            }
        }
        val open = PendingIntent.getActivity(
            context, NOTIF_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_antigem)
            .setContentTitle(L.security.userConfirm.antigemNeedsYourOk)
            .setContentText(L.security.userConfirm.openAntigemToAnswerTitle(title))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(NOTIF_ID, n)
    }
}
