package com.limelight.local.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import com.limelight.LimeLog
import com.limelight.local.WebDav
import com.limelight.local.smb.SmbFs
import com.limelight.local.smb.SmbStore
import com.limelight.local.library.MetaArtCache
import com.limelight.local.library.MetaArtKind
import com.limelight.local.library.PluginMetaArtLocator
import com.limelight.local.library.SidecarArtLocator
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.TmdbLogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Turns an [Artwork] into a bitmap: a frame out of the video when the source
 * has no art, otherwise the image it points at. Frames are slow (a decoder
 * per file), so each is grabbed once and kept on disk under the artwork's
 * cache key, and recent ones stay in memory.
 */
object Artworks {
    /** The long side to grab at. Posters and cards share one, the backdrop is bigger. */
    enum class Size(val px: Int) { CARD(720), BACKDROP(1280) }

    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    // Files that would not give a frame, so a broken one is not retried per redraw
    private val failed = Collections.synchronizedSet(HashSet<String>())
    // Two decoders at once: more only makes every poster arrive later
    private val decoders = Semaphore(2)
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    }

    fun cached(art: Artwork, size: Size): Bitmap? = memory.get(key(art, size))

    fun cachedByKey(cacheKey: String): Bitmap? = memory.get(cacheKey)

    fun putCachedByKey(cacheKey: String, bitmap: Bitmap) {
        memory.put(cacheKey, bitmap)
    }

    /**
     * Sanctioned resolver registered by the plugin host for `plugin-meta://` artwork locators,
     * delegating image bytes fetching to `PluginImages.fetchMetadataArt` under the plugin's
     * strict `permissions.hosts` whitelist without exposing plugin internals to [Artworks].
     */
    @Volatile
    var pluginMetaArtFetcher: (suspend (pluginId: String, url: String, headers: Map<String, String>) -> ByteArray?)? = null

    /**
     * Loads a library metadata artwork (TMDB relative path `/abc.jpg` or `sidecar://...` locator)
     * backed by `cacheDir/meta-art/` (400 MB LRU) and in-memory LruCache.
     *
     * Never permanently poisons [failed] on transient download errors — TMDB image CDN failures
     * obey [TmdbClient.imageBackoff] (1m -> 5m -> 30m -> 2h -> 6h) so the UI shows the generated
     * poster until connectivity recovers.
     */
    suspend fun loadMetaArt(
        context: Context,
        locator: String?,
        kind: MetaArtKind,
        tmdbClient: TmdbClient = TmdbClient.get(context),
        httpClient: OkHttpClient = http,
    ): Bitmap? {
        val key = MetaArtCache.cacheKey(locator, kind) ?: return null
        memory.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            val dir = MetaArtCache.cacheDir(context)
            val cachedFile = MetaArtCache.getFileIfPresent(dir, key)
            val fromDisk = cachedFile?.let { decodeFileScaled(it, kind.maxPx) }
            if (fromDisk != null) {
                memory.put(key, fromDisk)
                return@withContext fromDisk
            }
            val bytes = decoders.withPermit {
                val pluginRef = PluginMetaArtLocator.decode(locator)
                if (pluginRef != null) {
                    runCatching {
                        pluginMetaArtFetcher?.invoke(pluginRef.pluginId, pluginRef.url, pluginRef.headers)
                    }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= MAX_META_ART_BYTES }
                } else {
                    fetchMetaArtBytes(context, locator!!, kind, tmdbClient, httpClient)
                }
            } ?: return@withContext null
            val saved = MetaArtCache.putBytes(dir, key, bytes)
            val bmp = (saved?.let { decodeFileScaled(it, kind.maxPx) }
                ?: decodeBytesScaled(bytes, kind.maxPx))
            if (bmp != null) {
                memory.put(key, bmp)
            }
            bmp
        }
    }

    /**
     * Prefetches ONLY poster (`w342`) raw bytes into `cacheDir/meta-art/` during library scan
     * without decoding into the in-memory bitmap cache (spec: ~30 KB per poster, backdrop/profile/
     * still are loaded on demand).
     */
    suspend fun prefetchMetaPoster(
        context: Context,
        locator: String?,
        tmdbClient: TmdbClient = TmdbClient.get(context),
        httpClient: OkHttpClient = http,
    ): Boolean {
        val key = MetaArtCache.cacheKey(locator, MetaArtKind.POSTER) ?: return false
        return withContext(Dispatchers.IO) {
            val dir = MetaArtCache.cacheDir(context)
            if (MetaArtCache.getFileIfPresent(dir, key) != null) return@withContext true
            val pluginRef = PluginMetaArtLocator.decode(locator)
            val bytes = if (pluginRef != null) {
                runCatching {
                    pluginMetaArtFetcher?.invoke(pluginRef.pluginId, pluginRef.url, pluginRef.headers)
                }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= MAX_META_ART_BYTES }
            } else {
                fetchMetaArtBytes(context, locator!!, MetaArtKind.POSTER, tmdbClient, httpClient)
            } ?: return@withContext false
            MetaArtCache.putBytes(dir, key, bytes) != null
        }
    }

    internal fun fetchMetaArtBytes(
        context: Context,
        locator: String,
        kind: MetaArtKind,
        tmdbClient: TmdbClient,
        httpClient: OkHttpClient = http,
    ): ByteArray? {
        if (MetaArtCache.isTmdbRelativePath(locator)) {
            if (tmdbClient.imageBackoff.isCoolingDown()) return null
            val url = MetaArtCache.buildTmdbImageUrl(tmdbClient.imageBaseUrl(), locator, kind)
            return try {
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val contentLen = resp.body.contentLength()
                        if (contentLen > MAX_META_ART_BYTES) {
                            LimeLog.warning(
                                "depth3d: meta-art exceeds size cap ($contentLen > $MAX_META_ART_BYTES bytes), discarded",
                            )
                            return@use null
                        }
                        val bytes = readBoundedBytes(resp.body.byteStream(), MAX_META_ART_BYTES)
                        if (bytes == null) {
                            LimeLog.warning(
                                "depth3d: meta-art stream exceeded $MAX_META_ART_BYTES bytes, discarded",
                            )
                            return@use null
                        }
                        tmdbClient.imageBackoff.reset()
                        bytes.takeIf { it.isNotEmpty() }
                    } else {
                        if (resp.code >= 500 || resp.code == 429) {
                            tmdbClient.imageBackoff.recordFailure()
                        }
                        null
                    }
                }
            } catch (e: Exception) {
                tmdbClient.imageBackoff.recordFailure()
                LimeLog.warning(
                    TmdbLogSanitizer.redact("depth3d: meta-art fetch failed (${e.javaClass.simpleName})"),
                )
                null
            }
        }
        val sidecar = SidecarArtLocator.decode(locator)
        if (sidecar != null) {
            return when (sidecar.sourceId) {
                WebDavSource.ID -> {
                    val server = WebDav.load(context) ?: return null
                    runCatching { WebDav.readBytes(server, sidecar.path, MAX_META_ART_BYTES) }.getOrNull()
                }
                LocalVideoSource.ID -> {
                    val f = File(sidecar.path)
                    if (f.isFile && f.canRead() && f.length() in 1..MAX_META_ART_BYTES) {
                        runCatching { f.readBytes() }.getOrNull()
                    } else {
                        null
                    }
                }
                else -> if (SmbStore.isSmbSourceId(sidecar.sourceId)) {
                    val cfg = SmbStore.of(context).get(sidecar.sourceId) ?: return null
                    runCatching { SmbFs.readBytes(cfg, sidecar.path, MAX_META_ART_BYTES) }.getOrNull()
                } else {
                    null
                }
            }
        }
        return null
    }

    internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeFileScaled(file: File, maxPx: Int): Bitmap? {
        val bmp = decodeFile(file) ?: return null
        return scaleDown(bmp, maxPx)
    }

    private fun decodeBytesScaled(bytes: ByteArray, maxPx: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        return scaleDown(bmp, maxPx)
    }

    private fun scaleDown(b: Bitmap, maxPx: Int): Bitmap {
        val longSide = maxOf(b.width, b.height)
        if (longSide <= maxPx) return b
        val f = maxPx.toFloat() / longSide
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
    }

    private const val MAX_META_ART_BYTES = 10 * 1024 * 1024

    suspend fun load(context: Context, art: Artwork, size: Size): Bitmap? {
        if (art.sourceKind == SourceKind.PLUGIN) {
            LimeLog.warning(
                "depth3d: Artworks.load refused SourceKind.PLUGIN artwork; returning null (use PluginImages.loadBitmap)",
            )
            return null
        }
        val key = key(art, size)
        memory.get(key)?.let { return it }
        if (key in failed) {
            return null
        }
        return withContext(Dispatchers.IO) {
            val file = File(dir(context), sha1(key) + ".jpg")
            val bmp = (if (file.exists()) decodeFile(file) else null) ?: decoders.withPermit {
                val fresh = if (art.isVideoFrame) frame(context, art, size) else fetch(art, size)
                fresh?.also { save(it, file) }?.let { it.copy(Bitmap.Config.RGB_565, false) ?: it }
            }
            if (bmp == null) {
                failed += key
            } else {
                memory.put(key, bmp)
            }
            bmp
        }
    }

    // A tenth of the way in, capped at five minutes, skips the black or the
    // studio logo a frame at zero usually is
    private fun frame(context: Context, art: Artwork, size: Size): Bitmap? {
        if (art.sourceKind == SourceKind.PLUGIN) {
            LimeLog.warning(
                "depth3d: Artworks.frame refused SourceKind.PLUGIN artwork; returning null (MediaMetadataRetriever forbidden for plugins)",
            )
            return null
        }
        val mmr = MediaMetadataRetriever()
        return try {
            if (art.url.startsWith("http")) {
                mmr.setDataSource(art.url, art.headers)
            } else {
                mmr.setDataSource(context, Uri.parse(art.url))
            }
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val atUs = (durationMs / 10).coerceAtMost(300_000) * 1000
            if (Build.VERSION.SDK_INT >= 27) {
                mmr.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, size.px, size.px)
            } else {
                mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaled(it, size) }
            }
        } catch (e: Exception) {
            LimeLog.warning("depth3d: no frame from ${art.cacheKey}: $e")
            null
        } finally {
            try {
                mmr.release()
            } catch (ignored: Exception) {
            }
        }
    }

    private fun fetch(art: Artwork, size: Size): Bitmap? = try {
        val req = Request.Builder().url(art.url).apply { art.headers.forEach { (k, v) -> header(k, v) } }.build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) null
            else BitmapFactory.decodeStream(r.body.byteStream())?.let { scaled(it, size) }
        }
    } catch (e: Exception) {
        LimeLog.warning("depth3d: no image from ${art.url}: $e")
        null
    }

    private fun scaled(b: Bitmap, size: Size): Bitmap {
        val long = maxOf(b.width, b.height)
        if (long <= size.px) {
            return b
        }
        val f = size.px.toFloat() / long
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt(), (b.height * f).toInt(), true)
    }

    private fun decodeFile(f: File): Bitmap? =
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })

    private fun save(b: Bitmap, f: File) {
        val tmp = File(f.path + ".tmp")
        try {
            tmp.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            tmp.renameTo(f)
        } catch (e: Exception) {
            tmp.delete()
        }
    }

    private fun dir(context: Context) = File(context.cacheDir, "frames").apply { mkdirs() }

    private fun key(art: Artwork, size: Size) = "${art.cacheKey}@${size.px}"

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
