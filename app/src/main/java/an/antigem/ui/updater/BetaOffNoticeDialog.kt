package an.antigem.ui.updater

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import an.antigem.BuildConfig
import an.antigem.theme.ClaudeTerracotta
import an.antigem.i18n.L

/**
 * Shown once, on the first start of the stable version that turned beta updates off by itself
 * ([an.antigem.data.updater.BetaUpdates.offNoticeDue]): what happened, why, and how to get betas again.
 */
@Composable
fun BetaOffNoticeDialog(onDismiss: () -> Unit) {
    AlertDialog(
        // shown once: only OK (or Back) closes it, a stray tap outside must not hide it for good
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(dismissOnClickOutside = false),
        title = { Text(L.updater.betaOffNotice.betaUpdatesTurnedOff) },
        text = { Text(L.updater.betaOffNotice.youreNowOnTheStableVersion(BuildConfig.VERSION_NAME)) },
        confirmButton = {
            Button(onClick = onDismiss, colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)) {
                Text(L.common.ok, fontWeight = FontWeight.Bold)
            }
        }
    )
}
