package com.limelight.local.subtitle

import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.WebDav
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import okio.ByteString.Companion.toByteString

/** One ranked subtitle candidate returned by the Xunlei keyless CID API. */
data class XunleiSubtitleCandidate(
    val id: String,
    val name: String,
    val downloadUrl: String,
    val format: String,
    val language: String?,
    val rating: Double,
    val votes: Int,
    val rankScore: Int,
)

/** HTTP range response slice returned by [XunleiHttpTransport.getRange]. */
data class XunleiRangeResponse(
    val statusCode: Int,
    val bytes: ByteArray,
    val contentRangeHeader: String?,
    val contentLengthHeader: Long?,
    /** True if the response stream had more bytes past [bytes.size] (i.e. truncated at cap). */
    val truncated: Boolean = false,
)

/**
 * Narrow HTTP transport abstraction for [XunleiCidSubtitleFetcher] so all raw `OkHttpClient`
 * instances remain strictly inside audited [WebDav] (preserving `PluginBoundaryGuardTest`).
 */
interface XunleiHttpTransport {
    fun getText(url: String): String?
    fun getBytes(url: String, maxBytes: Int): ByteArray
    fun getRange(url: String, headers: Map<String, String>, start: Long, endInclusive: Long, maxReadBytes: Int): XunleiRangeResponse?
}

/**
 * Keyless Xunlei 60 KiB sparse-CID online subtitle matcher.
 *
 * Verified live (`2026-11-29`): `http://sub.xmp.sandai.net:8000/subxl/{CID}.json` responds with
 * HTTP 200 and ranked Chinese/bilingual `.ass/.srt` subtitle links without requiring an API key.
 *
 * CID algorithm (`xunlei.rs` / Thunder standard):
 * - File size `< 61,440` bytes (`0xF000`, 60 KiB): SHA-1 of the entire file.
 * - File size `>= 61,440` bytes: SHA-1 of three 20 KiB (`20,480` = `0x5000`) slices concatenated:
 *   1. `[0, 20480)`
 *   2. `[fileSize / 3, fileSize / 3 + 20480)`
 *   3. `[fileSize - 20480, fileSize)`
 * - Encoded as uppercase 40-character hex.
 */
class XunleiCidSubtitleFetcher @JvmOverloads constructor(
    private val transport: XunleiHttpTransport = WebDav.newXunleiHttpTransport(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    /** Queries Xunlei for subtitles matching [cid] and returns ranked playable text candidates. */
    fun fetchCandidatesByCid(cid: String): List<XunleiSubtitleCandidate> {
        val cleanCid = cid.trim().uppercase(Locale.ROOT)
        if (!CID_REGEX.matches(cleanCid)) return emptyList()
        val endpoint = "${baseUrl.trimEnd('/')}/subxl/$cleanCid.json"
        return try {
            val body = transport.getText(endpoint) ?: return emptyList()
            parseAndRankResponse(body)
        } catch (e: IOException) {
            LimeLog.info("depth3d: xunlei cid probe unavailable (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    /** Downloads subtitle bytes from a Xunlei candidate URL with a strict size cap. */
    fun downloadSubtitleBytes(url: String): ByteArray =
        transport.getBytes(url, SubtitleParsers.MAX_SUBTITLE_BYTES)

    /** Converts ranked candidates into [ExternalSubtitleSpec] entries for [SubtitleSessionManager]. */
    fun toExternalSubtitleSpecs(
        candidates: List<XunleiSubtitleCandidate>,
        maxCount: Int = MAX_SPECS,
    ): List<ExternalSubtitleSpec> = candidates.take(maxCount).mapIndexed { index, c ->
        val displayLabel = buildString {
            append(c.name.substringBeforeLast('.', c.name).take(42))
            append(" [迅雷·")
            append(c.format.uppercase(Locale.ROOT))
            append(']')
        }
        ExternalSubtitleSpec(
            id = "xunlei|${c.id}",
            label = displayLabel,
            language = c.language,
            formatHint = c.format,
            fileNameHint = c.name,
            isDefault = index == 0,
            origin = SubtitleTrackOrigin.EXTERNAL_PLUGIN,
            loader = { downloadSubtitleBytes(c.downloadUrl) },
        )
    }

    /**
     * Computes the 60 KiB sparse CID for a remote HTTP/WebDAV video using at most 3 `Range` GETs.
     *
     * Strict fail-closed Range contract:
     * - On `206 Partial Content`: REQUIRES a valid `Content-Range: bytes actualStart-actualEnd/total`
     *   matching the requested start offset (`actualStart == start`) and `total > 0`. NEVER falls
     *   back to `Content-Length` (which is only the slice size, not total file size).
     * - On `200 OK`: ONLY accepted on the initial `start == 0` probe when the ENTIRE file fits
     *   strictly below [SPARSE_THRESHOLD] (`< 61,440` bytes) and was completely read (not truncated).
     *   Any `200 OK` for a `>= 60 KiB` file or any mid/tail request fails closed (`null`) so prefix
     *   bytes are NEVER silently hashed as mid/tail slices.
     */
    fun computeCidFromHttp(
        videoUrl: String,
        headers: Map<String, String> = emptyMap(),
    ): String? {
        val first = try {
            transport.getRange(videoUrl, headers, 0L, CHUNK_SIZE.toLong() - 1L, SPARSE_THRESHOLD)
        } catch (e: IOException) {
            LimeLog.info("depth3d: xunlei range head failed (${e.javaClass.simpleName}): ${DiagnosticLogSanitizer.sanitizeMessageHead(e.message)}")
            return null
        } ?: return null

        if (first.statusCode == 200) {
            // Only valid when the entire file is genuinely < 60 KiB and read completely
            if (first.truncated || first.bytes.isEmpty() || first.bytes.size >= SPARSE_THRESHOLD) {
                return null
            }
            val declaredLen = first.contentLengthHeader
            if (declaredLen != null && declaredLen >= 0L && declaredLen != first.bytes.size.toLong()) {
                return null
            }
            return sha1UpperHex(first.bytes)
        }

        if (first.statusCode != 206) return null
        val firstRange = parseContentRange(first.contentRangeHeader) ?: return null
        if (firstRange.start != 0L || firstRange.totalSize <= 0L) return null

        val totalSize = firstRange.totalSize
        if (totalSize < SPARSE_THRESHOLD) {
            if (first.bytes.size.toLong() == totalSize) {
                return sha1UpperHex(first.bytes)
            }
            val full = fetchStrictPartialSlice(videoUrl, headers, 0L, totalSize.toInt(), totalSize) ?: return null
            return sha1UpperHex(full)
        }

        if (first.bytes.size < CHUNK_SIZE) return null
        val midOffset = totalSize / 3L
        val tailOffset = totalSize - CHUNK_SIZE.toLong()
        val mid = fetchStrictPartialSlice(videoUrl, headers, midOffset, CHUNK_SIZE, totalSize) ?: return null
        val tail = fetchStrictPartialSlice(videoUrl, headers, tailOffset, CHUNK_SIZE, totalSize) ?: return null

        val md = MessageDigest.getInstance("SHA-1")
        md.update(first.bytes, 0, CHUNK_SIZE)
        md.update(mid, 0, CHUNK_SIZE)
        md.update(tail, 0, CHUNK_SIZE)
        return toUpperHex(md.digest())
    }

    private fun fetchStrictPartialSlice(
        url: String,
        headers: Map<String, String>,
        start: Long,
        length: Int,
        expectedTotalSize: Long,
    ): ByteArray? {
        val resp = try {
            transport.getRange(url, headers, start, start + length - 1L, length)
        } catch (e: IOException) {
            LimeLog.info("depth3d: xunlei range slice failed (${e.javaClass.simpleName}): ${DiagnosticLogSanitizer.sanitizeMessageHead(e.message)}")
            return null
        } ?: return null
        // Strict: mid/tail slices MUST be HTTP 206 with matching Content-Range start & total
        if (resp.statusCode != 206) return null
        val parsed = parseContentRange(resp.contentRangeHeader) ?: return null
        if (parsed.start != start || parsed.totalSize != expectedTotalSize) return null
        if (resp.bytes.size < length) return null
        return if (resp.bytes.size == length) resp.bytes else resp.bytes.copyOf(length)
    }

    internal data class ParsedContentRange(val start: Long, val end: Long, val totalSize: Long)

    companion object {
        const val DEFAULT_BASE_URL = "http://sub.xmp.sandai.net:8000"
        const val CHUNK_SIZE = 20_480      // 0x5000 = 20 KiB
        const val SPARSE_THRESHOLD = 61_440 // 0xF000 = 60 KiB
        private const val MAX_SPECS = 8

        private val CID_REGEX = Regex("^[0-9A-F]{40}$")
        private val CONTENT_RANGE_RE = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
        private val SUPPORTED_EXTS = setOf("ass", "ssa", "srt", "vtt")
        private val LENIENT_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        internal fun parseContentRange(header: String?): ParsedContentRange? {
            if (header.isNullOrBlank()) return null
            val m = CONTENT_RANGE_RE.matchEntire(header.trim()) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            val total = m.groupValues[3].toLongOrNull() ?: return null
            if (start < 0L || end < start || total <= end) return null
            return ParsedContentRange(start, end, total)
        }

        /** Universal 60 KiB sparse-CID calculation over any seekable random-access source (file, content://, smb://). */
        @JvmStatic
        fun computeCidFromSeekable(
            totalSize: Long,
            readSlice: (offset: Long, length: Int) -> ByteArray?,
        ): String? {
            if (totalSize <= 0L) return null
            if (totalSize < SPARSE_THRESHOLD) {
                val all = readSlice(0L, totalSize.toInt()) ?: return null
                if (all.size.toLong() != totalSize) return null
                return sha1UpperHex(all)
            }
            val head = readSlice(0L, CHUNK_SIZE) ?: return null
            val mid = readSlice(totalSize / 3L, CHUNK_SIZE) ?: return null
            val tail = readSlice(totalSize - CHUNK_SIZE.toLong(), CHUNK_SIZE) ?: return null
            if (head.size < CHUNK_SIZE || mid.size < CHUNK_SIZE || tail.size < CHUNK_SIZE) return null
            val md = MessageDigest.getInstance("SHA-1")
            md.update(head, 0, CHUNK_SIZE)
            md.update(mid, 0, CHUNK_SIZE)
            md.update(tail, 0, CHUNK_SIZE)
            return toUpperHex(md.digest())
        }

        /** Pure 60 KiB sparse-CID calculation over an in-memory byte array (exact Thunder spec). */
        @JvmStatic
        fun computeCidFromBytes(bytes: ByteArray): String? =
            computeCidFromSeekable(bytes.size.toLong()) { offset, length ->
                bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }

        /** Sparse-CID calculation over a local [File] via [RandomAccessFile] (reads <= 60 KiB). */
        @JvmStatic
        fun computeCidFromFile(file: File): String? {
            if (!file.isFile || !file.canRead()) return null
            val size = file.length()
            if (size <= 0L) return null
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    computeCidFromSeekable(size) { offset, length ->
                        val buf = ByteArray(length)
                        raf.seek(offset)
                        raf.readFully(buf)
                        buf
                    }
                }
            } catch (_: IOException) {
                null
            }
        }

        /**
         * Parses Xunlei `subxl/{CID}.json` body, sanitizing trailing empty `{}` objects and lone
         * UTF-16 surrogate escapes (`\uD800`-`\uDFFF`), then ranks Chinese/bilingual `.ass/.srt`
         * candidates highest.
         */
        @JvmStatic
        fun parseAndRankResponse(rawJson: String): List<XunleiSubtitleCandidate> {
            val sanitized = sanitizeLoneSurrogates(rawJson)
            val root = runCatching { LENIENT_JSON.parseToJsonElement(sanitized).jsonObject }.getOrNull()
                ?: return emptyList()
            val list = root["sublist"] as? JsonArray ?: return emptyList()
            val out = ArrayList<XunleiSubtitleCandidate>()
            val seenUrls = HashSet<String>()

            for ((idx, el) in list.withIndex()) {
                val obj = el as? JsonObject ?: continue
                if (obj.isEmpty()) continue
                val surl = obj.stringField("surl")?.trim()?.takeIf {
                    it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
                } ?: continue
                if (!seenUrls.add(surl)) continue

                val sname = obj.stringField("sname")?.trim().orEmpty()
                val format = detectSubtitleExt(sname, surl) ?: continue
                val language = obj.stringField("language")?.trim()?.takeIf { it.isNotEmpty() }
                val rating = obj.doubleField("rate") ?: 0.0
                val votes = obj.intField("svote") ?: 0
                val scid = obj.stringField("scid")?.trim().orEmpty().ifEmpty { "idx$idx" }

                val score = scoreCandidate(sname, language, format, rating, votes)
                out.add(
                    XunleiSubtitleCandidate(
                        id = scid,
                        name = sname.ifEmpty { "subtitle.$format" },
                        downloadUrl = surl,
                        format = format,
                        language = language,
                        rating = rating,
                        votes = votes,
                        rankScore = score,
                    ),
                )
            }
            return out.sortedWith(
                compareByDescending<XunleiSubtitleCandidate> { it.rankScore }
                    .thenByDescending { it.rating }
                    .thenByDescending { it.votes }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
        }

        internal fun scoreCandidate(
            name: String,
            language: String?,
            format: String,
            rating: Double,
            votes: Int,
        ): Int {
            val combined = "${name.lowercase(Locale.ROOT)} ${(language ?: "").lowercase(Locale.ROOT)}"
            var score = 0

            val isBilingual = combined.contains("双语") ||
                combined.contains("雙語") ||
                combined.contains("简英") ||
                combined.contains("繁英") ||
                combined.contains("中英") ||
                combined.contains("chs&eng") ||
                combined.contains("cht&eng") ||
                combined.contains("chs.eng") ||
                combined.contains("sc&en") ||
                combined.contains("zh-en") ||
                combined.contains("bilingual")

            val isSimplified = combined.contains("简体") ||
                combined.contains("简中") ||
                combined.contains("chs") ||
                combined.contains("zh-hans") ||
                combined.contains("zh-cn") ||
                combined.contains(".sc.") ||
                combined.contains("_sc.") ||
                combined.contains("gb")

            val isTraditional = combined.contains("繁体") ||
                combined.contains("繁體") ||
                combined.contains("繁中") ||
                combined.contains("cht") ||
                combined.contains("zh-hant") ||
                combined.contains("zh-tw") ||
                combined.contains("big5")

            val isChineseGeneric = combined.contains("中文") ||
                combined.contains("国语") ||
                combined.contains("chinese") ||
                combined.contains("chi") ||
                combined.contains("zho") ||
                combined.contains("zh")

            score += when {
                isBilingual -> 400
                isSimplified -> 320
                isTraditional -> 260
                isChineseGeneric -> 220
                else -> 50
            }

            score += when (format) {
                "ass", "ssa" -> 40
                "srt" -> 25
                "vtt" -> 10
                else -> 0
            }

            score += (rating * 10.0).toInt().coerceIn(0, 50)
            score += votes.coerceIn(0, 50)
            return score
        }

        internal fun sanitizeLoneSurrogates(raw: String): String {
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                if (i + 5 < raw.length && raw[i] == '\\' && raw[i + 1] == 'u') {
                    val hex = raw.substring(i + 2, i + 6)
                    val code = hex.toIntOrNull(16)
                    if (code != null && code in 0xD800..0xDFFF) {
                        val isHigh = code in 0xD800..0xDBFF
                        val hasValidLow = isHigh && i + 11 < raw.length &&
                            raw[i + 6] == '\\' && raw[i + 7] == 'u' &&
                            (raw.substring(i + 8, i + 12).toIntOrNull(16) ?: 0) in 0xDC00..0xDFFF
                        if (hasValidLow) {
                            sb.append(raw, i, i + 12)
                            i += 12
                            continue
                        } else {
                            sb.append("\\uFFFD")
                            i += 6
                            continue
                        }
                    }
                }
                sb.append(raw[i])
                i++
            }
            return sb.toString()
        }

        private fun detectSubtitleExt(name: String, url: String): String? {
            val fromName = name.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (fromName in SUPPORTED_EXTS) return fromName
            val fromUrl = url.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (fromUrl in SUPPORTED_EXTS) return fromUrl
            return null
        }

        private fun sha1UpperHex(bytes: ByteArray): String =
            toUpperHex(MessageDigest.getInstance("SHA-1").digest(bytes))

        private fun toUpperHex(digest: ByteArray): String =
            digest.toByteString().hex().uppercase(Locale.ROOT)

        private fun JsonObject.stringField(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.doubleField(key: String): Double? =
            (this[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

        private fun JsonObject.intField(key: String): Int? =
            (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
    }
}
