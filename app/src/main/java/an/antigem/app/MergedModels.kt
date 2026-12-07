package an.antigem.app

import an.antigem.data.receiver.TermuxOpenActivity as CoreOpenActivity
import an.antigem.data.receiver.TermuxOpenReceiver as CoreOpenReceiver
import an.antigem.data.receiver.TermuxSystemReceiver as CoreSystemReceiver
import an.antigem.data.service.AntiGemService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Merged from TermuxOpenActivity.kt
/**
 * Direct an.antigem.app.TermuxOpenActivity and TermuxUrlOpenActivity implementations.
 */
class TermuxOpenActivity : CoreOpenActivity()
class TermuxUrlOpenActivity : CoreOpenActivity()

// Merged from TermuxOpenReceiver.kt
/**
 * Direct an.antigem.app.TermuxOpenReceiver implementation for shell scripts
 * (e.g., xdg-open, termux-open) targeting explicit component an.antigem.app.TermuxOpenReceiver.
 */
class TermuxOpenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        CoreOpenReceiver.handleOpen(context, intent)
    }
}

// Merged from TermuxService.kt
/**
 * Direct an.antigem.app.TermuxService implementation for shell commands
 * (e.g., termux-wake-lock, termux-wake-unlock) targeting explicit component an.antigem.app.TermuxService.
 */
class TermuxService : AntiGemService()

// Merged from TermuxSystemReceiver.kt
/**
 * Direct an.antigem.app.TermuxSystemReceiver implementation for storage and style reloads.
 */
class TermuxSystemReceiver : CoreSystemReceiver()
