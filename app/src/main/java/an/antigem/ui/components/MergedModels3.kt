package an.antigem.ui.components

import an.antigem.AppViewMode
import an.antigem.data.remote.HubMediaResolver
import an.antigem.data.security.UserConfirm
import an.antigem.i18n.L
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Merged from AppFocusCoordinator.kt
/**
 * Coordinates unified focus and keyboard (IME) handoff across persistent main screens:
 * CHAT, IDE, TERMINAL, and BROWSER.
 *
 * Rules:
 * 1. If keyboard is showing in the active screen, it stays showing across all other screens with 0 flicker.
 * 2. If keyboard is closed, it stays closed across all screens.
 * 3. Exact cursor position and selection are preserved independently in each screen.
 */
class AppFocusCoordinator {
    private val TAG = "AppFocusCoordinator"

    private val focusRequesters = mutableMapOf<AppViewMode, () -> Unit>()
    private val clearFocusRequesters = mutableMapOf<AppViewMode, () -> Unit>()

    fun registerScreen(
        mode: AppViewMode,
        onRequestFocus: () -> Unit,
        onClearFocus: () -> Unit
    ) {
        focusRequesters[mode] = onRequestFocus
        clearFocusRequesters[mode] = onClearFocus
    }

    fun unregisterScreen(mode: AppViewMode) {
        focusRequesters.remove(mode)
        clearFocusRequesters.remove(mode)
    }

    fun onScreenLeaving(leavingMode: AppViewMode, isKeyboardOpen: Boolean) {
        Log.d(TAG, "Screen $leavingMode leaving, isKeyboardOpen=$isKeyboardOpen")
        // Only force clear focus if the keyboard is closed.
        // If the keyboard is open, allowing the target screen to request focus transfers the IME seamlessly
        // without triggering Compose's explicit hideSoftInputFromWindow call.
        if (!isKeyboardOpen) {
            clearFocusRequesters[leavingMode]?.invoke()
        }
    }

    fun onScreenEntering(
        enteringMode: AppViewMode,
        isKeyboardOpen: Boolean
    ) {
        Log.d(TAG, "Screen $enteringMode entering, isKeyboardOpen=$isKeyboardOpen")

        if (isKeyboardOpen) {
            // Keyboard is active: immediately request focus on target screen to hand off IME with 0 flicker
            focusRequesters[enteringMode]?.invoke()
        } else {
            // Keyboard is not active: keep keyboard closed and ensure offscreen view is not holding active window focus
            clearFocusRequesters[enteringMode]?.invoke()
        }
    }
}

val LocalAppFocusCoordinator = compositionLocalOf { AppFocusCoordinator() }

// Merged from AppToastHelper.kt
enum class ChatToastType {
    SUCCESS,
    ERROR,
    INFO
}

data class ChatToast(
    val id: Long = System.currentTimeMillis(),
    val message: String,
    val type: ChatToastType = ChatToastType.INFO
)

object AppToastHelper {
    private val _toastFlow = MutableSharedFlow<ChatToast>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val toastFlow = _toastFlow.asSharedFlow()

    fun showToast(message: String, type: ChatToastType? = null) {
        val trimmed = message.trim()
        if (trimmed.isBlank()) return
        val resolvedType = type ?: run {
            val lower = trimmed.lowercase()
            when {
                lower.contains("success") || lower.contains("signed in") || lower.contains("logged in") ||
                lower.contains("saved") || lower.contains("switched") || lower.contains("copied") ||
                lower.contains("connected") || lower.contains("ready") -> ChatToastType.SUCCESS

                lower.contains("error") || lower.contains("fail") || lower.contains("cannot") ||
                lower.contains("can't") || lower.contains("invalid") || lower.contains("refused") ||
                lower.contains("timeout") || lower.contains("exception") || lower.contains("denied") -> ChatToastType.ERROR

                else -> ChatToastType.INFO
            }
        }
        _toastFlow.tryEmit(ChatToast(message = trimmed, type = resolvedType))
    }
}

// Merged from TouchClock.kt
/**
 * When the user last touched a view. Web content (mini apps, interactive chat blocks) may write the clipboard only right
 * after a tap: a page that writes it on its own can plant a command the user pastes into the terminal later.
 */
class TouchClock {
    @Volatile
    private var last = 0L

    /** Records touches on [view] (they still reach the view as before). */
    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: View) {
        view.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_UP) last = SystemClock.uptimeMillis()
            false
        }
    }

    /** A touch within the last [withinMs]. */
    fun recent(withinMs: Long = 5_000L): Boolean = last != 0L && SystemClock.uptimeMillis() - last <= withinMs
}

// Merged from TwoFingerTapDetector.kt
/**
 * A quick tap with two fingers anywhere on the screen: the second finger lands soon after the first, neither moves
 * and both are lifted quickly. Fed every touch of the window (Activity.dispatchTouchEvent), before any page sees it.
 * Anything else (a pinch, a scroll, a hold, a third finger) is left alone.
 */
class TwoFingerTapDetector(private val touchSlopPx: Float) {
    private var tracking = false
    private var twoDown = false
    private var downTime = 0L
    private val startX = FloatArray(2)
    private val startY = FloatArray(2)
    private val ids = IntArray(2)

    /** Two fingers are down (or one of them just lifted), neither moved, and it is still quick enough to be a tap. */
    fun isTapCandidate(ev: MotionEvent): Boolean = tracking && twoDown && ev.eventTime - downTime <= TAP_MS

    /** True on the last finger's lift that completes a two-finger tap. */
    fun onTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                twoDown = false
                downTime = ev.eventTime
                ids[0] = ev.getPointerId(0)
                startX[0] = ev.x
                startY[0] = ev.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!tracking) return false
                if (twoDown || ev.pointerCount != 2 || ev.eventTime - downTime > SECOND_FINGER_MS) {
                    tracking = false
                    return false
                }
                val i = ev.actionIndex
                ids[1] = ev.getPointerId(i)
                startX[1] = ev.getX(i)
                startY[1] = ev.getY(i)
                twoDown = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                for (n in 0 until if (twoDown) 2 else 1) {
                    val i = ev.findPointerIndex(ids[n])
                    if (i < 0) continue
                    if (hypot(ev.getX(i) - startX[n], ev.getY(i) - startY[n]) > touchSlopPx) {
                        tracking = false
                        return false
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (tracking && !twoDown) tracking = false
            }
            MotionEvent.ACTION_UP -> {
                val tap = tracking && twoDown && ev.eventTime - downTime <= TAP_MS
                tracking = false
                return tap
            }
            MotionEvent.ACTION_CANCEL -> tracking = false
        }
        return false
    }

    private companion object {
        const val SECOND_FINGER_MS = 200L
        const val TAP_MS = 400L
    }
}

// Merged from UserConfirmHost.kt
/**
 * Shows the questions of [UserConfirm] (one at a time) on this screen. Put it once in every activity that can be in
 * front while an agent, Jarvis or a mini app works (MainActivity, MiniAppActivity).
 */
@Composable
fun UserConfirmHost() {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        var shown = false
        fun set(on: Boolean) { if (on != shown) { shown = on; UserConfirm.hostShown(on) } }
        val obs = LifecycleEventObserver { _, _ -> set(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs); set(false) }
    }
    val list by UserConfirm.requests.collectAsState()
    val r = list.firstOrNull() ?: return
    AlertDialog(
        onDismissRequest = { UserConfirm.answer(r, false) },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { FilterObscuredTouches(); Text(r.title) },
        text = { Text(r.message, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = { UserConfirm.answer(r, true) }) {
                // fixed icons: a language can't make the buttons look swapped
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(androidx.compose.ui.unit.Dp(16f)))
                androidx.compose.foundation.layout.Spacer(Modifier.width(androidx.compose.ui.unit.Dp(4f)))
                Text(r.confirmLabel, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = { UserConfirm.answer(r, false) }) {
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.Close, null, modifier = Modifier.size(androidx.compose.ui.unit.Dp(16f)))
                androidx.compose.foundation.layout.Spacer(Modifier.width(androidx.compose.ui.unit.Dp(4f)))
                Text(L.components.userConfirmHost.dontAllow)
            }
        }
    )
}

// Merged from VideoThumbnailCache.kt
/**
 * Process-local previews only: no video or thumbnail files are written. Besides a small first frame it reads the
 * length and size, so the chat card has the right shape and shows the duration before anything plays. Bridge videos
 * are read over the stream (only the header and one frame are fetched, not the whole file).
 */
internal object VideoThumbnailCache {

    data class Info(val bitmap: Bitmap?, val durationMs: Int, val width: Int, val height: Int) {
        val aspect: Float? get() = if (width > 0 && height > 0) width.toFloat() / height else null
    }

    private val previews = object : LruCache<String, Info>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Info): Int = value.bitmap?.allocationByteCount ?: 4096
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // a slow network video must not hold up previews of files on the phone
    private val localLock = Mutex()
    private val remoteLock = Mutex()
    private val pending = mutableMapOf<String, Deferred<Info>>()

    fun peek(key: String): Info? = previews.get(key)

    suspend fun load(context: Context, key: String, stream: HubMediaResolver.MediaStream): Info {
        val request = synchronized(pending) {
            previews.get(key)?.let { return it }
            pending.getOrPut(key) {
                // Survives list-item disposal, so scrolling cannot restart extraction.
                scope.async(start = CoroutineStart.LAZY) {
                    val remote = stream.uri.scheme == "http" || stream.uri.scheme == "https"
                    (if (remote) remoteLock else localLock).withLock {
                        val info = extract(context, stream)
                        // Remember failures too, instead of retrying on every scroll.
                        previews.put(key, info)
                        info
                    }
                }.also { task ->
                    task.invokeOnCompletion { synchronized(pending) { pending.remove(key) } }
                }
            }
        }
        request.start()
        return request.await()
    }

    private fun extract(context: Context, stream: HubMediaResolver.MediaStream): Info {
        val retriever = MediaMetadataRetriever()
        return try {
            if (stream.uri.scheme == "http" || stream.uri.scheme == "https") {
                retriever.setDataSource(stream.uri.toString(), stream.headers)
            } else {
                retriever.setDataSource(context, stream.uri)
            }
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
            var w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) { val t = w; w = h; h = t }
            val frame = runCatching { frameOf(retriever) }.getOrNull()
            Info(frame, duration, w, h)
        } catch (_: Exception) {
            Info(null, 0, 0, 0)
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun frameOf(retriever: MediaMetadataRetriever): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
        } else {
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frame ->
                val scale = minOf(480f / frame.width, 480f / frame.height, 1f)
                if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        frame, (frame.width * scale).toInt().coerceAtLeast(1),
                        (frame.height * scale).toInt().coerceAtLeast(1), true
                    ).also { if (it !== frame) frame.recycle() }
                } else frame
            }
        }
}
