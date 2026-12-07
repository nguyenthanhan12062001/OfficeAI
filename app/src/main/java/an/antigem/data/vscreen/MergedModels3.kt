package an.antigem.data.vscreen

import an.antigem.R
import an.antigem.i18n.L
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// Merged from VScreenBinderProvider.kt
/**
 * Receives the virtual screen helper's binder in ADB and root mode ([VScreenMain] calls it as shell or root, like
 * Shizuku hands its binder to apps). Exported so the shell can reach it, but guarded by the manifest permission
 * (INTERACT_ACROSS_USERS_FULL: shell and root only) and here: only uid 0 or 2000 with the one-time token the app
 * just generated is accepted.
 */
class VScreenBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_BINDER) return null
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000) return null
        val binder = extras?.getBinder(EXTRA_BINDER) ?: return null
        val ok = VScreen.onHelperBinder(arg.orEmpty(), binder)
        return Bundle().apply { putBoolean(EXTRA_OK, ok) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_BINDER = "binder"
        const val EXTRA_BINDER = "binder"
        const val EXTRA_OK = "ok"
        fun authority(packageName: String) = "$packageName.vscreen"
    }
}

// Merged from VScreenMain.kt
/**
 * Entry point of the virtual screen helper in ADB and root mode, started by the app through `adb shell` or `su` as
 * `CLASSPATH=<this APK> app_process /system/bin an.antigem.data.vscreen.VScreenMain <authority> <token> <userId> <appUid>`.
 * It creates a [VScreenService] and hands its binder to the app's [VScreenBinderProvider] (the way Shizuku hands its
 * binder to apps), then serves it until AntiGem dies or stops it.
 */
object VScreenMain {
    private const val TAG = "VScreenHelper"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 4) {
            System.err.println("usage: VScreenMain <authority> <token> <userId> <appUid>")
            exitProcess(2)
        }
        val (authority, token) = args[0] to args[1]
        val userId = args[2].toIntOrNull() ?: 0
        val appUid = args[3].toIntOrNull() ?: -1
        @Suppress("DEPRECATION")
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        // Android's context objects are made on this (Looper) thread, before any binder call comes in
        runCatching { VScreenHidden.warmUp() }.onFailure { Log.w(TAG, "warm-up failed", it) }
        val service = VScreenService().apply { if (appUid > 0) expectOwner(appUid) }
        try {
            val reply = VScreenHidden.callProvider(authority, userId, VScreenBinderProvider.METHOD_BINDER, token,
                Bundle().apply { putBinder(VScreenBinderProvider.EXTRA_BINDER, service) })
            if (reply?.getBoolean(VScreenBinderProvider.EXTRA_OK) != true) {
                Log.e(TAG, "AntiGem didn't accept the helper (stale token?)")
                exitProcess(1)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Can't reach AntiGem's provider $authority", e)
            exitProcess(1)
        }
        // AntiGem never called in: don't linger
        Handler(Looper.getMainLooper()).postDelayed({ if (!service.initialized) exitProcess(0) }, 30_000)
        Looper.loop()
    }
}

// Merged from VScreenNotice.kt
/**
 * While the virtual screen exists: an ongoing, silent notification "AI is using a virtual screen · <app>" with Watch
 * and Stop, so a hidden screen is never secret (docs/vscreen/04-preview-ui.md).
 */
object VScreenNotice {
    private const val CHANNEL = "vscreen"
    private const val NOTIF_ID = 7411
    const val ACTION_STOP = "an.antigem.vscreen.STOP"

    @Volatile private var lastApp: String? = null

    /** Shows, updates or removes the notification for the current state; [app] = the app in front there. */
    fun update(context: Context, app: String? = lastApp) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val s = VScreen.state.value
        if (!s.running) {
            lastApp = null
            nm.cancel(NOTIF_ID)
            return
        }
        lastApp = app
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, L.vscreen.notice.channel, NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            })
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val watch = PendingIntent.getActivity(context, 41, Intent(context, an.antigem.ui.vscreen.VScreenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        val stop = PendingIntent.getBroadcast(context, 42, Intent(context, VScreenStopReceiver::class.java).setAction(ACTION_STOP), flags)
        val text = app?.let { appLabel(context, it) }?.let { L.vscreen.notice.inFront(it) } ?: L.vscreen.notice.noApp
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_antigem)
            .setContentTitle(L.vscreen.notice.title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(watch)
            .addAction(0, L.vscreen.notice.watch, watch)
            .addAction(0, L.vscreen.notice.stop, stop)
            .build()
        runCatching { nm.notify(NOTIF_ID, n) }
    }

    private fun appLabel(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}

/** The notification's Stop. */
class VScreenStopReceiver : BroadcastReceiver() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != VScreenNotice.ACTION_STOP) return
        val pending = goAsync()
        scope.launch {
            try {
                VScreen.init(context)
                VScreen.stop()
            } finally {
                pending.finish()
            }
        }
    }
}
