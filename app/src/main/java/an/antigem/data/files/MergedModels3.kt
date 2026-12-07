package an.antigem.data.files

import an.antigem.data.miniapps.MiniAppSigning
import an.antigem.data.security.AppIntentKey
import an.antigem.i18n.L
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Merged from AntiGemFileProvider.kt
/**
 * AntiGem's FileProvider. It tells other apps that *.agapp files are mini app packages, so a package sent through
 * WhatsApp / Telegram / email keeps that type and tapping it on the other phone opens AntiGem's installer
 * (Android doesn't know the extension, so plain FileProvider would say application/octet-stream).
 */
class AntiGemFileProvider : FileProvider() {
    override fun getType(uri: Uri): String? =
        if (uri.path?.endsWith(".agapp", ignoreCase = true) == true) MiniAppSigning.MIME else super.getType(uri)

    override fun getTypeAnonymous(uri: Uri): String? =
        if (uri.path?.endsWith(".agapp", ignoreCase = true) == true) MiniAppSigning.MIME else super.getTypeAnonymous(uri)
}

// Merged from CacheJanitor.kt
/**
 * Keeps the app's temporary copies small: videos fetched from the bridge, chat attachments, and files copied so another
 * app can open or share them. Files older than a day go, then the oldest until the folder fits its budget. The newest
 * file always stays, since something (a player, a share target) may be using it right now.
 */
object CacheJanitor {

    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val MAX_BYTES = 512L * 1024 * 1024
    /** An unfinished download this old was abandoned (the app was killed mid-way). */
    private const val PART_MAX_AGE_MS = 60L * 60 * 1000
    private const val MIN_INTERVAL_MS = 60_000L

    val FOLDERS = listOf("bridge-media", "claude-attachments", "explorer_open", an.antigem.data.remote.HubMediaResolver.HUB_MEDIA_DIR)

    @Volatile private var lastRun = 0L

    /** Trims every temporary folder; calls closer than a minute apart are skipped unless [force]. */
    fun trimAll(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRun < MIN_INTERVAL_MS) return
        lastRun = now
        FOLDERS.forEach { trim(File(context.cacheDir, it)) }
    }

    fun trim(dir: File, maxBytes: Long = MAX_BYTES) {
        if (!dir.isDirectory) return
        val now = System.currentTimeMillis()
        val files = dir.walkBottomUp().filter { it.isFile }.toMutableList()
        files.removeAll { f ->
            val age = now - f.lastModified()
            val stale = if (f.name.endsWith(".part")) age > PART_MAX_AGE_MS else age > MAX_AGE_MS
            stale && f.delete()
        }
        // newest first: keep adding until the budget is used up, then drop the rest
        var total = 0L
        files.filter { !it.name.endsWith(".part") }.sortedByDescending { it.lastModified() }.forEachIndexed { i, f ->
            total += f.length()
            if (i > 0 && total > maxBytes) f.delete()
        }
        dir.walkBottomUp().filter { it.isDirectory && it != dir }.forEach { if (it.list().isNullOrEmpty()) it.delete() }
    }

    /** Marks a cached file as just used, so the size trim removes it last. */
    fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }
}

// Merged from FileProbe.kt
/**
 * Works out what a tapped file path is before opening it: a folder, a missing file, text (opens in the editor) or
 * anything else (video, archive, binary: the user picks an app). Text is judged from the first bytes, not the
 * extension, the same way the bridge does it: no NUL bytes and valid UTF-8.
 */
object FileProbe {

    private const val SAMPLE = 4096

    sealed class Result {
        /** [local]: the app reads it itself, so opening it needs no bridge. [mime]: from the content when known. */
        data class Found(val path: String, val name: String, val size: Long, val textual: Boolean, val mime: String, val local: Boolean) : Result()
        data class Folder(val path: String) : Result()
        data class Unavailable(val message: String) : Result()
    }

    suspend fun probe(path: String): Result = withContext(Dispatchers.IO) {
        val name = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
        val file = File(path)
        // readable here: the bridge runs on this phone, or the file is a copy downloaded into the app
        if (runCatching { file.isFile && file.canRead() }.getOrDefault(false)) {
            val textual = runCatching { looksLikeText(file) }.getOrElse { FileKinds.of(name).isTextual }
            return@withContext Result.Found(path, name, file.length(), textual, FileKinds.mimeOf(name), local = true)
        }
        FileExplorerApi.stat(path).fold(
            onSuccess = { s ->
                if (s.isDir) Result.Folder(s.path.ifBlank { path })
                else {
                    val textual = when (s.category) {
                        "text" -> true
                        "image", "binary" -> false
                        else -> FileKinds.of(name).isTextual // older bridge: fall back to the extension
                    }
                    val mime = s.sniffedMime.substringBefore(';').trim()
                        .takeIf { it.isNotBlank() && it != "application/octet-stream" && it != "text/plain" }
                        ?: s.mime.ifBlank { FileKinds.mimeOf(name) }
                    Result.Found(s.path.ifBlank { path }, name, s.size, textual, mime, local = false)
                }
            },
            onFailure = { Result.Unavailable(it.message?.takeIf { m -> m.isNotBlank() } ?: L.files.fileProbe.cannotOpenName(name)) }
        )
    }

    private fun looksLikeText(file: File): Boolean {
        val buf = ByteArray(SAMPLE + 1) // one extra byte tells whether the file goes on past the sample
        val read = file.inputStream().use { input ->
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            n
        }
        if (read == 0) return true
        val truncated = read > SAMPLE
        val n = minOf(read, SAMPLE)
        for (i in 0 until n) if (buf[i] == 0.toByte()) return false
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        // when the sample was cut, a character split at the end is not an error (endOfInput = false)
        return !decoder.decode(ByteBuffer.wrap(buf, 0, n), CharBuffer.allocate(n), !truncated).isError
    }
}

// Merged from IncomingUriGuard.kt
/**
 * URIs another app hands to AntiGem (share, "open with", install). AntiGem can open its own private files, so another
 * app could otherwise make it read them for it: `content://<pkg>.fileprovider/…/shared_prefs/…`,
 * `file:///data/data/<pkg>/files/home/.ssh/…`, and copy them into a mini app or open them where it can see them.
 *
 * Refused unless AntiGem itself sent the intent ([AppIntentKey.OPEN_OWN_URI]):
 *  - content:// of a provider that runs as AntiGem's user id (its own, and those of the apps that share it);
 *  - file:// anywhere but shared storage (apps targeting Android 7+ can't send file:// at all).
 */
object IncomingUriGuard {

    fun isAntiGemPrivate(context: Context, uri: Uri): Boolean = when (uri.scheme?.lowercase()) {
        "content" -> {
            val authority = uri.authority
            if (authority.isNullOrBlank()) true
            else {
                val info = runCatching {
                    @Suppress("DEPRECATION")
                    context.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)
                }.getOrNull()
                info != null && info.applicationInfo.uid == context.applicationInfo.uid
            }
        }
        "file" -> {
            val canon = runCatching { File(uri.path ?: "").canonicalPath }.getOrNull()
            // shared storage only, and not AntiGem's own folder there (Android/data/<pkg>, closed to other apps on 11+)
            val dirs: List<File?> = context.externalCacheDirs.orEmpty().toList() + context.getExternalFilesDirs(null).orEmpty().toList()
            val ownExternal = dirs.mapNotNull { d: File? -> runCatching { d?.parentFile?.canonicalPath }.getOrNull() }
            canon == null || SHARED.none { canon == it.trimEnd('/') || canon.startsWith(it) } ||
                ownExternal.any { canon == it || canon.startsWith("$it/") }
        }
        else -> false
    }

    private val SHARED = listOf("/storage/", "/sdcard/", "/mnt/media_rw/")

    /** Whether [uri] may be used for this [intent]: not a private one, or one AntiGem sent itself. */
    fun allowed(context: Context, intent: Intent?, uri: Uri): Boolean =
        !isAntiGemPrivate(context, uri) || AppIntentKey.isTrusted(context, intent, AppIntentKey.OPEN_OWN_URI)

    fun toastRefused(context: Context) {
        Toast.makeText(context, L.files.incomingUriGuard.antigemDoesNotOpenItsOwn, Toast.LENGTH_LONG).show()
    }

    /** Signs an explicit intent to one of AntiGem's own screens that carries one of its own files. */
    fun signOwn(context: Context, intent: Intent): Intent = AppIntentKey.sign(context, intent, AppIntentKey.OPEN_OWN_URI)

    /**
     * A chooser for AntiGem's own files without AntiGem's own screens in it: they would refuse the file (they can't
     * tell it came from AntiGem through a chooser).
     */
    fun chooser(context: Context, target: Intent, title: CharSequence?): Intent =
        Intent.createChooser(target, title).putExtra(
            Intent.EXTRA_EXCLUDE_COMPONENTS,
            arrayOf(
                ComponentName(context, "an.antigem.MainActivity"),
                ComponentName(context, "an.antigem.ui.miniapps.MiniAppShareActivity"),
                ComponentName(context, "an.antigem.ui.miniapps.MiniAppInstallActivity"),
            )
        )
}
