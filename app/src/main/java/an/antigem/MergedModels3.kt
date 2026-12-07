package an.antigem

import an.antigem.data.preferences.AuthPreferences
import an.antigem.theme.GeminiTheme
import an.antigem.theme.isSystemInDarkThemeRobust
import an.antigem.ui.components.LocalTerminalDialog
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.graphics.drawable.toBitmap
import java.security.MessageDigest
import java.util.UUID

// Merged from SimpleTelemetryId.kt
object SimpleTelemetryId {

    // App salt used to make the hash unique to AntiGem.
    // The raw Android ID is never sent. TelemetryDeck receives only this hash,
    // then hashes it again with its own salt.
    private const val APP_SALT = "k9X#mP2\$vL9!zQ_ANTIGEM_STABLE_SALT_5tG"

    fun getUniqueUserId(context: Context): String {
        // 1. Retrieve persistent Android ID. On Android 8+ this stays the same
        // across reinstalls of an app signed with the same key.
        var androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        )

        // 2. If Android ID is null, blank, or the known emulator dummy id ("9774d56d682e549c"),
        // fall back to a random UUID stored persistently in SharedPreferences.
        // That fallback is wiped on uninstall, so it only covers devices with no Android ID.
        if (androidId.isNullOrBlank() || androidId == "9774d56d682e549c") {
            val prefs = context.getSharedPreferences("telemetry_device_prefs", Context.MODE_PRIVATE)
            androidId = prefs.getString("fallback_device_id", null) ?: run {
                val newId = UUID.randomUUID().toString()
                prefs.edit().putString("fallback_device_id", newId).apply()
                newId
            }
        }

        // 3. Gather permanent hardware characteristics
        val hardwareMetrics = "${Build.BOARD}-${Build.BRAND}-${Build.MODEL}-${Build.DEVICE}"

        // 4. Combine and hash with SHA-256
        return sha256(androidId + APP_SALT + hardwareMetrics)
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }
    }
}

// Merged from TerminalActivity.kt
class TerminalActivity : ComponentActivity() {

    private val authPreferences: AuthPreferences by lazy { AuthPreferences(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        showTermuxIconInRecents()
        an.antigem.data.service.AntiGemService.start(this, fromForeground = true)

        setContent {
            val initialThemeMode = remember { authPreferences.getThemeModeSync() }
            val themeMode by authPreferences.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = isSystemInDarkThemeRobust()
            val useDarkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }

            GeminiTheme(darkTheme = useDarkTheme) {
                LocalTerminalDialog(
                    onDismiss = { finish() }
                )
            }
        }
    }

    /**
     * Recents shows this activity's own icon (the AntiGem one) for the terminal task, even when it was opened from the
     * Termux-style launcher icon. When that style is on, give the task the Termux icon and name instead. It must be a
     * bitmap: the Pixel launcher's Recents ignores a task icon given as a resource id.
     */
    private fun showTermuxIconInRecents() {
        if (an.antigem.data.preferences.TerminalLauncherManager.getLauncherStyle(this) !=
            an.antigem.data.preferences.TerminalLauncherManager.STYLE_TERMUX
        ) return
        try {
            val drawable = androidx.core.content.ContextCompat.getDrawable(this, R.mipmap.ic_termux_launcher) ?: return
            val size = (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).launcherLargeIconSize
            val icon = drawable.toBitmap(size, size)
            @Suppress("DEPRECATION")
            setTaskDescription(android.app.ActivityManager.TaskDescription(getString(R.string.termux_name), icon))
        } catch (_: Exception) {
        }
    }
}
