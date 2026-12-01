package com.limelight.local.danmaku

import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.DanmakuMode
import com.limelight.local.plugin.HostDanmakuTransport
import com.limelight.local.plugin.HostHttpRequester
import com.limelight.local.plugin.PluginCrypto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class DanDanPlayFileFingerprint(
    val fileName: String,
    val fileHash: String,
    val fileSize: Long,
)

data class DanDanPlayMatch(
    val episodeId: Long,
    val animeId: Long = 0L,
    val animeTitle: String = "",
    val episodeTitle: String = "",
    val shiftSec: Double = 0.0,
)

data class DanDanPlayMatchResponse(
    val isMatched: Boolean,
    val matches: List<DanDanPlayMatch>,
)

data class DanDanPlayMatchedDanmaku(
    val match: DanDanPlayMatch,
    val items: List<DanmakuItem>,
)

/**
 * DanDanPlay OpenAPI v2 matcher & danmaku fetcher for local, SMB, and WebDAV media files.
 *
 * Computes the streaming MD5 of the first `16 MiB` (`16 * 1024 * 1024` bytes) plus total byte
 * length without loading the file into RAM, posts to `/api/v2/match`, and fetches
 * `/api/v2/comment/{episodeId}?withRelated=true&chConvert=1`, parsing `"p": "timeSec,mode,color,uid"`
 * into Dreama [DanmakuItem]s for 3D floating danmaku playback.
 */
class DanDanPlayMatcher(
    private val httpRequester: HostHttpRequester = HostDanmakuTransport.defaultPublicHttpRequester,
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val normalizedBaseUrl = baseUrl.trimEnd('/')

    @Throws(IOException::class)
    fun match(
        fingerprint: DanDanPlayFileFingerprint,
        videoDurationSec: Int = 0,
        matchMode: String = "hashAndFileName",
    ): DanDanPlayMatchResponse {
        val bodyJson = buildJsonObject {
            put("fileName", fingerprint.fileName)
            put("fileHash", fingerprint.fileHash.lowercase(Locale.US))
            put("fileSize", fingerprint.fileSize.coerceAtLeast(0L))
            if (videoDurationSec > 0) put("videoDuration", videoDurationSec)
            put("matchMode", matchMode)
        }.toString()

        val resp = httpRequester.execute(
            method = "POST",
            url = "$normalizedBaseUrl/api/v2/match",
            headers = mapOf(
                "Accept" to "application/json",
                "User-Agent" to DEFAULT_USER_AGENT,
            ),
            jsonBody = bodyJson,
        )
        if (!resp.isSuccessful) {
            throw IOException("DanDanPlay /api/v2/match failed (HTTP ${resp.code})")
        }
        return parseMatchResponse(resp.body)
    }

    @Throws(IOException::class)
    fun fetchComments(
        episodeId: Long,
        shiftSec: Double = 0.0,
        withRelated: Boolean = true,
        chConvert: Int = 1,
    ): List<DanmakuItem> {
        require(episodeId > 0L) { "episodeId must be positive" }
        val url = "$normalizedBaseUrl/api/v2/comment/$episodeId?withRelated=$withRelated&chConvert=$chConvert"
        val resp = httpRequester.execute(
            method = "GET",
            url = url,
            headers = mapOf(
                "Accept" to "application/json",
                "User-Agent" to DEFAULT_USER_AGENT,
            ),
            jsonBody = null,
        )
        if (!resp.isSuccessful) {
            throw IOException("DanDanPlay /api/v2/comment/$episodeId failed (HTTP ${resp.code})")
        }
        return parseCommentsResponse(resp.body, shiftSec = shiftSec)
    }

    @Throws(IOException::class)
    fun matchAndFetchDanmaku(
        fingerprint: DanDanPlayFileFingerprint,
        videoDurationSec: Int = 0,
    ): DanDanPlayMatchedDanmaku? {
        val matchResp = match(fingerprint, videoDurationSec = videoDurationSec)
        val best = matchResp.matches.firstOrNull() ?: return null
        val items = fetchComments(best.episodeId, shiftSec = best.shiftSec)
        return DanDanPlayMatchedDanmaku(match = best, items = items)
    }

    companion object {
        const val HASH_HEAD_BYTES = 16 * 1024 * 1024
        const val MAX_COMMENTS = 50_000
        const val DEFAULT_BASE_URL = "https://api.dandanplay.net"
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val DEFAULT_USER_AGENT = "DreamaVR/1.0 (Quest; DanDanPlay)"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Computes the 32-char lowercase hex MD5 of the first [maxBytes] bytes (default `16 MiB`)
         * from [input] using constant 64 KB memory (compatible with local, SMB, and WebDAV streams).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun computeFileHeadMd5(
            input: InputStream,
            maxBytes: Int = HASH_HEAD_BYTES,
        ): String {
            require(maxBytes > 0) { "maxBytes must be positive" }
            val md = MessageDigest.getInstance("MD5")
            val buf = ByteArray(minOf(STREAM_BUFFER_BYTES, maxBytes))
            var remaining = maxBytes.toLong()
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) break
                if (n > 0) {
                    md.update(buf, 0, n)
                    remaining -= n
                }
            }
            return PluginCrypto.hexEncode(md.digest())
        }

        /** Computes DanDanPlay 16 MB head MD5 + total file size for a local [File]. */
        @JvmStatic
        @Throws(IOException::class)
        fun computeFileFingerprint(file: File): DanDanPlayFileFingerprint {
            val md5 = FileInputStream(file).use { fis -> computeFileHeadMd5(fis, HASH_HEAD_BYTES) }
            return DanDanPlayFileFingerprint(
                fileName = file.name,
                fileHash = md5,
                fileSize = file.length().coerceAtLeast(0L),
            )
        }

        /** Computes DanDanPlay 16 MB head MD5 fingerprint for an SMB / WebDAV / ContentResolver stream. */
        @JvmStatic
        @Throws(IOException::class)
        fun computeStreamFingerprint(
            fileName: String,
            stream: InputStream,
            totalFileSize: Long,
        ): DanDanPlayFileFingerprint = DanDanPlayFileFingerprint(
            fileName = fileName,
            fileHash = computeFileHeadMd5(stream, HASH_HEAD_BYTES),
            fileSize = totalFileSize.coerceAtLeast(0L),
        )

        internal fun parseMatchResponse(rawJson: String): DanDanPlayMatchResponse {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                ?: return DanDanPlayMatchResponse(false, emptyList())
            val isMatched = (root["isMatched"] as? JsonPrimitive)?.booleanOrNull ?: false
            val rawMatches = root["matches"] as? JsonArray ?: return DanDanPlayMatchResponse(isMatched, emptyList())
            val matches = rawMatches.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val epId = (o["episodeId"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L } ?: return@mapNotNull null
                val animeId = (o["animeId"] as? JsonPrimitive)?.longOrNull ?: 0L
                val animeTitle = (o["animeTitle"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                val epTitle = (o["episodeTitle"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                val shift = (o["shift"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: 0.0
                DanDanPlayMatch(
                    episodeId = epId,
                    animeId = animeId,
                    animeTitle = animeTitle,
                    episodeTitle = epTitle,
                    shiftSec = shift,
                )
            }
            return DanDanPlayMatchResponse(isMatched = isMatched || matches.isNotEmpty(), matches = matches)
        }

        internal fun parseCommentsResponse(
            rawJson: String,
            shiftSec: Double = 0.0,
            maxItems: Int = MAX_COMMENTS,
        ): List<DanmakuItem> {
            val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
            val arr = root["comments"] as? JsonArray ?: return emptyList()
            val out = ArrayList<DanmakuItem>(minOf(arr.size, maxItems))
            for (el in arr) {
                if (out.size >= maxItems) break
                val o = el as? JsonObject ?: continue
                val p = (o["p"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val m = (o["m"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                parseCommentEntry(p, m, shiftSec)?.let(out::add)
            }
            if (out.size > 1) {
                out.sortBy { it.timeMs }
            }
            return out
        }

        /**
         * Parses one DanDanPlay comment entry `"p": "timeSec,mode,color,uid"` + `"m": text`.
         */
        @JvmStatic
        @JvmOverloads
        fun parseCommentEntry(
            pAttr: String,
            rawText: String,
            shiftSec: Double = 0.0,
        ): DanmakuItem? {
            val parts = pAttr.split(',')
            if (parts.size < 3) return null
            val timeSec = parts[0].trim().toDoubleOrNull() ?: return null
            if (!timeSec.isFinite() || timeSec < 0.0 || timeSec > 86_400.0 * 7.0) return null
            val modeCode = parts[1].trim().toIntOrNull() ?: return null
            val mode = when (modeCode) {
                1, 2, 3, 6 -> DanmakuMode.SCROLL
                4 -> DanmakuMode.BOTTOM
                5 -> DanmakuMode.TOP
                else -> return null
            }
            val colorDec = parts[2].trim().toLongOrNull()
            val rgb = if (colorDec != null && colorDec in 0L..0xFFFFFFL) {
                colorDec.toInt()
            } else {
                0xFFFFFF
            }
            val text = DanmakuDepthMath.sanitizeText(rawText)
            if (text.isEmpty()) return null
            val shiftedMs = ((timeSec + shiftSec) * 1000.0).toLong().coerceAtLeast(0L)
            val hexColor = String.format(Locale.US, "#%06X", rgb and 0xFFFFFF)
            return DanmakuItem(
                timeMs = shiftedMs,
                text = text,
                color = hexColor,
                mode = mode,
            )
        }
    }
}
