package an.antigem.data.miniapps

import an.antigem.BuildConfig
import an.antigem.i18n.L
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Size
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

// Merged from MiniAppIntents.kt
/**
 * Mini app intents, like Android's share / open-with: an app declares what it accepts
 * ("intents": [{"action": "share", "types": ["image/jpeg"]}], wildcards like image/… allowed), another sends one, the user picks the target.
 */
object MiniAppIntents {
    fun mimeMatches(pattern: String, type: String): Boolean {
        val p = pattern.lowercase().trim(); val t = type.lowercase().trim()
        return p == "*/*" || p == "*" || p == t || (p.endsWith("/*") && t.startsWith(p.removeSuffix("*")))
    }

    /** Apps that can run now and accept [action] with [type]. */
    fun targets(context: Context, action: String, type: String): List<MiniApp> = MiniApps.scan(context).filter { app ->
        !app.tampered && (app.signed || MiniApps.devMode(context)) &&
            app.intents.any { (a, types) -> a == action && types.any { mimeMatches(it, type) } }
    }
}

/** Network and battery, for AntiGem.device.status() and the 'network' / 'battery' events. */
object MiniAppDeviceStatus {
    fun network(context: Context): JSONObject {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val type = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        return JSONObject().put("online", online).put("type", type)
            .put("metered", caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    fun battery(context: Context, sticky: Intent? = null): JSONObject {
        val i = sticky ?: context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.let { val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100); if (l >= 0 && s > 0) l * 100 / s else null }
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return JSONObject().put("level", level ?: JSONObject.NULL)
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("saver", context.getSystemService(android.os.PowerManager::class.java).isPowerSaveMode)
    }
}

// Merged from MiniAppKv.kt
/**
 * Native key-value store behind localStorage and AntiGem.storage (one SQLite file per app, kv.db).
 * Reads come from an in-memory copy (handed to each page at load, so JS reads are synchronous and instant);
 * writes update the copy at once and reach SQLite on a background thread.
 */
class MiniAppKv(private val file: File) {
    private val exec = Executors.newSingleThreadExecutor { Thread(it, "miniapp-kv").apply { isDaemon = true } }
    private val cache = LinkedHashMap<String, String>()
    @Volatile private var loaded = false
    private var db: SQLiteDatabase? = null

    private fun open(): SQLiteDatabase = db ?: run {
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).also {
            it.enableWriteAheadLogging()
            it.execSQL("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
            db = it
        }
    }

    private val loadLock = Any()

    private fun load() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            // the first read waits for the disk once; afterwards everything is memory.
            // (Rows are collected on the db thread and copied in here: the db thread never takes the cache lock.)
            val rows = exec.submit<List<Pair<String, String>>> {
                open().rawQuery("SELECT k, v FROM kv", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
            }.get()
            synchronized(cache) { rows.forEach { (k, v) -> if (!cache.containsKey(k)) cache[k] = v } }
            loaded = true
        }
    }

    fun snapshot(): JSONObject {
        load()
        return synchronized(cache) { JSONObject(cache as Map<*, *>) }
    }

    /** ops: [{op:"set",k,v} | {op:"del",k} | {op:"clear",prefix}] */
    fun apply(ops: JSONArray) {
        load()
        val writes = ArrayList<Triple<String, String?, String?>>()
        synchronized(cache) {
            for (i in 0 until ops.length()) {
                val o = ops.optJSONObject(i) ?: continue
                when (o.optString("op")) {
                    "set" -> { val k = o.optString("k"); val v = o.optString("v"); cache[k] = v; writes += Triple("set", k, v) }
                    "del" -> { val k = o.optString("k"); cache.remove(k); writes += Triple("del", k, null) }
                    "clear" -> { val prefix = o.optString("prefix"); cache.keys.removeAll { it.startsWith(prefix) }; writes += Triple("clear", prefix, null) }
                }
            }
        }
        if (writes.isEmpty()) return
        exec.execute {
            val d = open()
            d.beginTransaction()
            try {
                for ((op, k, v) in writes) when (op) {
                    "set" -> d.execSQL("INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)", arrayOf(k, v))
                    "del" -> d.execSQL("DELETE FROM kv WHERE k = ?", arrayOf(k))
                    "clear" -> d.execSQL("DELETE FROM kv WHERE substr(k, 1, ?) = ?", arrayOf<Any>(k!!.length, k))
                }
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
        }
    }

    fun close() {
        runCatching { exec.submit { db?.close(); db = null }.get() }
        exec.shutdown()
    }
}

// Merged from MiniAppMedia.kt
/**
 * Native image work for mini apps: thumbnails of photos and video frames (fast grids instead of full-size images),
 * and HEIC/HEIF photos turned into JPEG (the WebView can't decode them). Results are cached in the app's data folder
 * (thumbs/), keyed by file, size and modification time.
 */
object MiniAppMedia {
    private const val FULL_MAX = 4096

    /** A JPEG of [f]: a thumbnail of at most [size] px, or (null) the whole image, capped at 4096 px. */
    fun jpeg(context: Context, app: MiniApp, f: File, size: Int?): File {
        val dir = File(MiniApps.dataDir(context, app.id), "thumbs").also { it.mkdirs() }
        val key = Integer.toHexString("${f.path}|${f.length()}|${f.lastModified()}|${size ?: 0}".hashCode())
        val out = File(dir, "$key.jpg")
        if (out.isFile && out.length() > 0) return out
        val bmp = decode(f, size) ?: error("Can't decode ${f.name}")
        val tmp = File(dir, "$key.tmp")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, if (size != null) 82 else 90, it) }
        bmp.recycle()
        if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        return out
    }

    private fun isVideo(f: File) = MiniAppNet.guessMime(f.name).startsWith("video/")

    private fun decode(f: File, size: Int?): Bitmap? {
        if (isVideo(f)) return videoFrame(f, size ?: 1024)
        // ImageDecoder (Android 9+): HEIF, EXIF rotation, decoding at the target size directly
        if (Build.VERSION.SDK_INT >= 28) runCatching {
            if (size != null && Build.VERSION.SDK_INT >= 29) return ThumbnailUtils.createImageThumbnail(f, Size(size, size), null)
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { decoder, info, _ ->
                val max = size ?: FULL_MAX
                val w = info.size.width; val h = info.size.height
                if (w > max || h > max) { val s = max.toFloat() / maxOf(w, h); decoder.setTargetSize((w * s).toInt().coerceAtLeast(1), (h * s).toInt().coerceAtLeast(1)) }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var sample = 1
        val max = size ?: FULL_MAX
        while (o.outWidth / (sample * 2) >= max || o.outHeight / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun videoFrame(f: File, size: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) runCatching { return ThumbnailUtils.createVideoThumbnail(f, Size(size, size), null) }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.path)
            r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { b ->
                val s = size.toFloat() / maxOf(b.width, b.height)
                if (s < 1) Bitmap.createScaledBitmap(b, (b.width * s).toInt(), (b.height * s).toInt(), true) else b
            }
        } finally { runCatching { r.release() } }
    }
}

// Merged from MiniAppStore.kt
/**
 * "Get apps": a catalog of signed mini app packages hosted on GitHub (antigem-mini-apps.json, written by
 * `agapp.mjs publish`). Each entry names its package's sha256 and the signing key's fingerprint, and a download that
 * doesn't match is refused before the install screen. The packages themselves are installed like any other .agapp.
 */
object MiniAppStore {
    const val REPO = "antigem/antigem_mini_apps"
    const val INDEX = "antigem-mini-apps.json"
    /** HEAD = the repository's default branch, whatever it is called. */
    const val CATALOG = "https://raw.githubusercontent.com/$REPO/HEAD/$INDEX"
    const val PAGE = "https://github.com/$REPO"
    /** SHA-256 of the key that signs this repository's apps (the official ones). */
    const val SIGNER = "57b8a7a0466f5dda67b1082e15305d5e3f3156e10ee9e9d0f7af6a505af53bed"

    /** Installed from a package signed with the official key, and its files still match the signature. */
    fun isOfficial(app: MiniApp) = app.signed && !app.tampered && app.signer.equals(SIGNER, ignoreCase = true)

    class Entry(
        val id: String, val name: String, val version: String, val versionCode: Long, val description: String,
        val developer: String, val fingerprint: String, val packageUrl: String, val sha256: String, val size: Long,
        val iconUrl: String?, val permissions: Any?, val updated: String,
    )

    class Catalog(val name: String, val url: String, val apps: List<Entry>)

    enum class State { INSTALL, UPDATE, OPEN, OTHER_DEVELOPER, DEV_COPY }

    private val client by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build() }
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")

    /** https only; debug builds also take a catalog on this computer through adb reverse (testing a repo before pushing). */
    fun allowed(url: HttpUrl): Boolean = url.isHttps || (BuildConfig.DEBUG && (url.host == "127.0.0.1" || url.host == "localhost"))

    suspend fun load(url: String = CATALOG): Catalog = withContext(Dispatchers.IO) {
        val u = url.toHttpUrlOrNull()?.takeIf(::allowed) ?: throw MiniAppError("TypeError", "Not a catalog URL: $url")
        client.newCall(Request.Builder().url(u).header("Cache-Control", "no-cache").build()).execute().use { r ->
            if (r.code == 404) throw MiniAppError("NotFoundError", "The catalog isn't published yet (no $INDEX in $REPO)")
            if (!r.isSuccessful) throw MiniAppError("NetworkError", "The catalog answered ${r.code}")
            val body = r.body?.string() ?: throw MiniAppError("NetworkError", "Empty catalog")
            val o = runCatching { JSONObject(body) }.getOrElse { throw MiniAppError("DataError", "The catalog isn't valid JSON") }
            if (o.optInt("format", 1) > 1) throw MiniAppError("NotSupportedError", "This catalog needs a newer AntiGem")
            val arr = o.optJSONArray("apps") ?: JSONArray()
            Catalog(o.optString("name").ifBlank { L.miniapps.miniAppStore.miniApps }, u.toString(),
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { a -> runCatching { entry(u, a) }.getOrNull() })
        }
    }

    private fun entry(base: HttpUrl, a: JSONObject): Entry {
        val id = a.getString("id").trim()
        require(ID.matches(id))
        val pkg = base.resolve(a.getString("package"))?.takeIf(::allowed) ?: error("bad package URL")
        val sha = a.optString("sha256").trim().lowercase()
        val fp = a.optString("fingerprint").trim().lowercase()
        require(HEX64.matches(sha) && HEX64.matches(fp))
        return Entry(
            id, a.optString("name").ifBlank { id }, a.optString("version").ifBlank { "0.0.0" }, a.optLong("version_code"),
            a.optString("description"), a.optString("developer").ifBlank { L.miniapps.miniAppStore.unknownDeveloper }, fp, pkg.toString(), sha, a.optLong("size"),
            a.optString("icon").takeIf { it.isNotBlank() }?.let { base.resolve(it)?.takeIf(::allowed)?.toString() },
            a.opt("permissions"), a.optString("updated"),
        )
    }

    /** What the store offers for [e] on this phone, and a detail (the installed version, or the development folder). */
    fun state(context: Context, e: Entry): Pair<State, String?> {
        MiniAppInstaller.record(context, e.id)?.let { rec ->
            return when {
                !rec.fingerprint.equals(e.fingerprint, ignoreCase = true) -> State.OTHER_DEVELOPER to rec.developer
                e.versionCode > rec.versionCode -> State.UPDATE to rec.version
                else -> State.OPEN to rec.version
            }
        }
        MiniApps.devFolders(context).firstOrNull { it.second == e.id }?.let { return State.DEV_COPY to it.first.name }
        return State.INSTALL to null
    }

    /** What an entry will ask for, as the permission prompt says it ("Internet", "Notifications", …). */
    fun permissionTitles(e: Entry): List<String> = runCatching {
        val app = MiniApps.parse(java.io.File("/"), JSONObject().put("id", e.id).put("permissions", e.permissions ?: JSONObject()))
        app.permissions.keys.map { MiniAppPermissions.describe(app, it).title }.distinct()
    }.getOrDefault(emptyList())
}
