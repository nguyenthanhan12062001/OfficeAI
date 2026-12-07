package an.antigem.data.local

import an.antigem.domain.model.AgentKind
import an.antigem.i18n.L
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

// Merged from ChatBackups.kt
/**
 * The agents' chats backup (scripts backup_chats / restore_chats): each agent's own folders and files in the home
 * folder, packed with their paths. Keep [Agent.paths] in sync with agent_paths in both scripts.
 */
object ChatBackups {
    enum class Agent(val id: String, val kind: AgentKind, val paths: List<String>) {
        AGY("agy", AgentKind.AGY, listOf(".gemini")),
        CLAUDE("claude", AgentKind.CLAUDE, listOf(".claude", ".claude.json", ".antigem/claude-rewinds", ".antigem/claude-attachments")),
        CODEX("codex", AgentKind.CODEX, listOf(".codex")),
        OPENCODE("opencode", AgentKind.OPENCODE, listOf(".local/share/opencode", ".config/opencode", ".antigem_bridge/opencode")),
        DSH("dsh", AgentKind.DSH, listOf(".dsh", ".local/share/dsh/config.json", ".local/share/dsh/meta.json"));

        /** The agent's main folder: without it, there is nothing of the agent to back up. */
        val mainPath: String get() = paths.first()

        val label: String
            get() = when (this) {
                AGY -> L.common.antigravity
                CLAUDE -> L.common.claudeCode
                CODEX -> L.common.codex
                OPENCODE -> "OpenCode"
                DSH -> L.common.deepseekHarness
            }
    }

    /** The agent has data in [home] (its main folder exists). */
    fun hasData(home: File, agent: Agent): Boolean = File(home, agent.mainPath).exists()

    /** The script argument for [agents]: "agy,claude". */
    fun argument(agents: Collection<Agent>): String = Agent.entries.filter { it in agents }.joinToString(",") { it.id }

    /**
     * The agents in a chats backup, read from its file names (names are readable without the password). Older AGY
     * backups (only .gemini, or the inside of .gemini) count as AGY. Null: the file is not a zip.
     */
    fun agentsIn(zip: File): Set<Agent>? {
        val names = zipEntryNames(zip)?.map { it.removePrefix("./") } ?: return null
        val found = Agent.entries.filter { a -> names.any { it == a.mainPath || it.startsWith(a.mainPath + "/") } }.toMutableSet()
        if (Agent.AGY !in found) {
            val agyMarks = setOf("antigravity-cli", "conversations", "conversation_summaries.db")
            val legacy = names.any { n ->
                Agent.entries.none { n.startsWith(it.mainPath + "/") } && n.split('/').take(2).any { it in agyMarks }
            }
            if (legacy) found += Agent.AGY
        }
        return found
    }

    /**
     * The file names in a zip's central directory, ZIP64 included. java.util.zip.ZipFile refuses a zip with encrypted
     * entries ("invalid CEN header") and commons-compress' ZipFile crashes on Android 7, so the directory is read here.
     * Null: not a zip (or a damaged one).
     */
    internal fun zipEntryNames(file: File): List<String>? = try {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            // End of central directory record: 22 bytes plus a comment of up to 65535 bytes, at the end of the file
            val tailLen = minOf(len, 22L + 65535L).toInt()
            if (tailLen < 22) return@use null
            val tail = ByteArray(tailLen)
            raf.seek(len - tailLen)
            raf.readFully(tail)
            val t = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
            val eocd = (tailLen - 22 downTo 0).firstOrNull { t.getInt(it) == 0x06054b50 } ?: return@use null
            var count = (t.getShort(eocd + 10).toInt() and 0xFFFF).toLong()
            var cdSize = t.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
            var cdOffset = t.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
            if (count == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
                // ZIP64 (over 65535 files or 4 GB): a 20-byte locator right before the record points at the ZIP64 one
                val locatorAt = len - tailLen + eocd - 20
                if (locatorAt < 0) return@use null
                val loc = ByteArray(20)
                raf.seek(locatorAt)
                raf.readFully(loc)
                val l = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
                if (l.getInt(0) != 0x07064b50) return@use null
                val z64At = l.getLong(8)
                if (z64At < 0 || z64At + 56 > len) return@use null
                val z64 = ByteArray(56)
                raf.seek(z64At)
                raf.readFully(z64)
                val z = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
                if (z.getInt(0) != 0x06064b50) return@use null
                count = z.getLong(32)
                cdSize = z.getLong(40)
                cdOffset = z.getLong(48)
            }
            if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > len || cdSize > (512L shl 20)) return@use null
            val cd = ByteArray(cdSize.toInt())
            raf.seek(cdOffset)
            raf.readFully(cd)
            val c = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
            val names = ArrayList<String>(count.coerceIn(0, 1_000_000).toInt())
            var p = 0
            // Central directory file headers: 46 fixed bytes, then the name, extra field and comment
            while (p + 46 <= cd.size && c.getInt(p) == 0x02014b50) {
                val nameLen = c.getShort(p + 28).toInt() and 0xFFFF
                val extraLen = c.getShort(p + 30).toInt() and 0xFFFF
                val commentLen = c.getShort(p + 32).toInt() and 0xFFFF
                if (p + 46 + nameLen > cd.size) break
                names += String(cd, p + 46, nameLen, Charsets.UTF_8)
                p += 46 + nameLen + extraLen + commentLen
            }
            names
        }
    } catch (_: Exception) {
        null
    }
}

// Merged from LocalInstallerState.kt
data class DiscoveredPackageInfo(
    val url: String,
    val releaseTag: String,
    val assetName: String,
    val arch: String,
    val sizeBytes: Long,
    val sizeFormatted: String,
    val packageName: String
)

sealed class LocalInstallerState {
    object Idle : LocalInstallerState()

    data class Discovering(
        val message: String = L.local.installerState.searchingGithubForCompatibleTermux
    ) : LocalInstallerState()

    data class AwaitingConfirmation(
        val packageInfo: DiscoveredPackageInfo
    ) : LocalInstallerState()
    
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val progressFraction: Float,
        val speedText: String,
        val currentPackageName: String
    ) : LocalInstallerState()

    data class Extracting(
        val extractedFilesCount: Int,
        val totalFilesEstimate: Int,
        val progressFraction: Float,
        val currentFileName: String
    ) : LocalInstallerState()

    data class Configuring(
        val stepDescription: String,
        val progressFraction: Float
    ) : LocalInstallerState()

    data class Verifying(
        val testName: String
    ) : LocalInstallerState()

    data class Success(
        val message: String,
        val prefixPath: String,
        val totalDiskUsageFormatted: String
    ) : LocalInstallerState()

    data class Error(
        val errorMessage: String,
        val canRetry: Boolean = true
    ) : LocalInstallerState()
}

// Merged from ProcessCompat.kt
// Process.waitFor(timeout, unit), Process.isAlive() and Process.destroyForcibly() only exist from
// Android 8.0 (API 26). On Android 7.x (API 24/25) calling them throws NoSuchMethodError (an Error,
// so `catch (e: Exception)` does not catch it), and core library desugaring does not backport them.
// These helpers call the real methods on API 26+ and an equivalent fallback below that.

/** Same as [Process.waitFor] with a timeout: true if the process exited before the time ran out. */
fun Process.waitForCompat(timeout: Long, unit: TimeUnit): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return waitFor(timeout, unit)
    // Same polling the JDK's default Process.waitFor(long, TimeUnit) does
    val total = unit.toNanos(timeout)
    val start = System.nanoTime()
    while (isAliveCompat) {
        val left = total - (System.nanoTime() - start)
        if (left <= 0) return false
        Thread.sleep(minOf(TimeUnit.NANOSECONDS.toMillis(left) + 1, 100L))
    }
    return true
}

/** Same as [Process.isAlive]. */
val Process.isAliveCompat: Boolean
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        isAlive
    } else {
        try {
            exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

/** Same as [Process.destroyForcibly]; below API 26 it falls back to [Process.destroy]. */
fun Process.destroyForciblyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) destroyForcibly() else destroy()
}

// Merged from StorageSpace.kt
/**
 * Free storage before a big install (a full phone gets "free up X" instead of a half-done install), and a plain
 * message when a write runs out of space anyway (ENOSPC).
 */
object StorageSpace {
    /** Kept free after an install: apt / npm caches and temp files during it, and room for the app to keep working. */
    const val MARGIN_BYTES = 200L * 1024 * 1024

    /** Free bytes on [dir]'s partition (/data when [dir] can't be read, e.g. a root-only chroot path); -1 when unknown. */
    fun freeBytes(dir: File): Long =
        runCatching { StatFs(dir.absolutePath).availableBytes }
            .recoverCatching { StatFs(Environment.getDataDirectory().absolutePath).availableBytes }
            .getOrDefault(-1L)

    /**
     * Null when [needed] bytes fit on [dir]'s partition (or its free space can't be read), else the message to show.
     * [reclaimable]: bytes the install deletes before it writes (an old copy it replaces).
     */
    fun shortage(dir: File, needed: Long, what: String, reclaimable: Long = 0L): String? {
        val free = freeBytes(dir)
        if (free < 0 || free + reclaimable >= needed) return null
        val have = free + reclaimable
        return L.local.storageSpace.notEnoughStorageForWhatIt(what, format(needed), format(have), format(needed - have))
    }

    /** True when [e] or one of its causes is a write that failed because the storage is full. */
    fun isOutOfSpace(e: Throwable?): Boolean = generateSequence(e) { it.cause }.take(8).any {
        (it is ErrnoException && it.errno == OsConstants.ENOSPC) || isOutOfSpaceLine(it.message)
    }

    /** True for an output line that means the storage is full: the kernel's ENOSPC text, or apt's own free-space check. */
    fun isOutOfSpaceLine(line: String?): Boolean = line != null && (
        line.contains("ENOSPC") ||
            line.contains("No space left on device", ignoreCase = true) ||
            line.contains("You don't have enough free space", ignoreCase = true))

    /** [what]: what was being installed; null for any task (a script, a build). */
    fun outOfSpaceMessage(what: String? = null): String =
        what?.let { L.local.storageSpace.thePhoneRanOutOfStorage2(it) } ?: L.local.storageSpace.thePhoneRanOutOfStorage

    /** An install step's size label ("≈150 MB", "≈1.5 GB", "<1 MB") in bytes; 0 when it has no size. */
    fun parseSize(label: String): Long {
        val m = Regex("([0-9]+(?:[.][0-9]+)?) *(KB|MB|GB)", RegexOption.IGNORE_CASE).find(label) ?: return 0L
        val unit = when (m.groupValues[2].uppercase()) {
            "GB" -> 1024.0 * 1024 * 1024
            "MB" -> 1024.0 * 1024
            else -> 1024.0
        }
        return (m.groupValues[1].toDouble() * unit).toLong()
    }

    fun format(bytes: Long): String = LocalEnvironmentManager.formatFileSize(bytes)
}
