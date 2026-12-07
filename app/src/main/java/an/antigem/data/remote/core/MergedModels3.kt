package an.antigem.data.remote.core

import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

// Merged from AgyCsrfManager.kt
/**
 * Clean, lightweight holder for the AGY CSRF authentication token.
 * Populated directly by the Go Hub Supervisor over WebSocket / status updates.
 */
class AgyCsrfManager {
    companion object {
        private const val TAG = "AgyCsrfManager"
        val instance by lazy { AgyCsrfManager() }
    }

    private val _token = MutableStateFlow("")

    val token: String
        get() = _token.value

    private val _csrfEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val csrfEvents: SharedFlow<String> = _csrfEvents.asSharedFlow()

    fun getCsrfToken(hubUrl: String = "", forceRefresh: Boolean = false): String = token

    fun getCsrfTokenSync(hubUrl: String = "", forceRefresh: Boolean = false): String = token

    fun setCachedToken(hubUrl: String = "", newToken: String) {
        if (newToken.isNotBlank()) {
            _token.value = newToken
            Log.d(TAG, "⚡ [AgyCsrfManager] CSRF token updated (${newToken.take(8)}...)")
        }
    }

    fun clearToken(hubUrl: String? = null) {
        _token.value = ""
    }

    /** Waits up to [timeoutMs] for a token (the hub reports it shortly after it starts); "" if none came. */
    suspend fun awaitToken(timeoutMs: Long): String =
        token.ifBlank { withTimeoutOrNull(timeoutMs) { _token.first { it.isNotBlank() } } ?: "" }

    /**
     * A request was rejected for its CSRF token. [usedToken] is the token it was sent with (null = unknown): the
     * cached token is only dropped when it is still that one. A request sent before the token arrived (or with an
     * older one) must not wipe the valid token that came in meanwhile, which made the next requests fail too.
     */
    fun notifyCsrfExpired(hubUrl: String = "", endpoint: String = "", usedToken: String? = null) {
        val current = token
        if (usedToken != null && usedToken != current) {
            Log.d(TAG, "[AgyCsrfManager] stale CSRF rejection on $endpoint (sent before the current token): kept")
            return
        }
        Log.w(TAG, "⚠️ [AgyCsrfManager] CSRF token expired on $endpoint")
        _token.compareAndSet(current, "")
        _csrfEvents.tryEmit("CSRF token expired on $endpoint")
    }
}

// Merged from LocalDirectProxySelector.kt
/**
 * The proxy choice for the app's connections to the bridge, the AGY hub and other servers on this phone or the local
 * network: those always go direct; everything else follows the phone's proxy setting exactly as before.
 *
 * Android installs a mobile network's proxy (set in the APN by some carriers, or by a proxy app) only while that network
 * is in use, and its default proxy selector has no exception for 127.0.0.1. OkHttp then sent the requests to the
 * phone's own bridge through the carrier's proxy, which cannot reach them: the bridge ran, but the app showed it offline
 * on mobile data and online on Wi-Fi. A proxy can never reach this phone's or the LAN's addresses, so skipping it there
 * changes nothing for anyone else. Only literal addresses and `localhost` count as local (no DNS lookup here).
 */
object LocalDirectProxySelector : ProxySelector() {
    private val direct = listOf(Proxy.NO_PROXY)

    override fun select(uri: URI?): List<Proxy> {
        val host = uri?.host?.removePrefix("[")?.removeSuffix("]")
        if (host != null && isLocalAddress(host)) return direct
        val system = getDefault()
        if (system == null || system === this) return direct
        return system.select(uri)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        val system = getDefault() ?: return
        if (system !== this && uri != null && sa != null && ioe != null) runCatching { system.connectFailed(uri, sa, ioe) }
    }

    /** This phone (loopback), the local network (private and link-local ranges) or Tailscale's 100.64.0.0/10. */
    fun isLocalAddress(host: String): Boolean {
        val h = host.trim().lowercase().removeSuffix(".")
        if (h == "localhost" || h.endsWith(".localhost") || h == "ip6-localhost") return true
        val literal = h.isNotEmpty() && (h.all { it.isDigit() || it == '.' } || (':' in h && h.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' }))
        if (!literal) return false
        val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        val b = addr.address
        return when (b.size) {
            4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64 // 100.64.0.0/10
            16 -> (b[0].toInt() and 0xFE) == 0xFC // fc00::/7 (unique local)
            else -> false
        }
    }

    /** The proxy the phone's setting would use for [url] right now, or null for none (for the Troubleshoot page). */
    fun systemProxyFor(url: String): Proxy? = runCatching {
        val system = getDefault() ?: return null
        system.select(URI(url)).firstOrNull { it.type() != Proxy.Type.DIRECT }
    }.getOrNull()
}
