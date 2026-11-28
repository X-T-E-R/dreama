package com.limelight.local.library

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class NfoKind {
    MOVIE,
    SERIES,
    EPISODE,
    UNKNOWN,
}

data class NfoActor(
    val name: String,
    val role: String? = null,
    val order: Int? = null,
)

data class NfoData(
    val kind: NfoKind,
    val title: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val premiered: String? = null,
    val plot: String? = null,
    val runtimeMin: Int? = null,
    val rating: Float? = null,
    val voteCount: Int? = null,
    /** Movie or Series TMDB id (never populated from `<episodedetails>` or legacy `<tvshow><id>`). */
    val tmdbId: String? = null,
    /** Episode-level TMDB id from `<episodedetails>` (`<uniqueid type="tmdb">` / `<tmdbid>`). */
    val episodeTmdbId: String? = null,
    val imdbId: String? = null,
    val tvdbId: String? = null,
    val genres: List<String> = emptyList(),
    val actors: List<NfoActor> = emptyList(),
    val directors: List<String> = emptyList(),
    val season: Int? = null,
    val episode: Int? = null,
) {
    fun hasAnyData(): Boolean =
        title != null ||
            originalTitle != null ||
            year != null ||
            premiered != null ||
            plot != null ||
            runtimeMin != null ||
            rating != null ||
            tmdbId != null ||
            episodeTmdbId != null ||
            imdbId != null ||
            tvdbId != null ||
            genres.isNotEmpty() ||
            actors.isNotEmpty() ||
            directors.isNotEmpty() ||
            season != null ||
            episode != null
}

/**
 * Pure-Kotlin parser for Kodi / tinyMediaManager `.nfo` sidecar files
 * (`<movie>`, `<tvshow>`, `<episodedetails>`) and URL-only `.nfo` files.
 *
 * Security & robustness guarantees (`docs/specs/09-infuse-home.md`):
 * - Hard size limit: [MAX_NFO_BYTES] (1 MiB); oversized inputs are skipped cleanly (returns `null`).
 * - DTD and external entities are strictly disabled: `<!DOCTYPE` / `<!ENTITY` in the XML prolog
 *   is rejected before parsing, AND Jsoup's `Parser.xmlParser()` performs zero DTD loading or
 *   external/custom entity expansion.
 * - Encoding: UTF-8 (stripping UTF-8 BOM if present, plus UTF-16 BOM support), falling back to
 *   GB18030 if strict UTF-8 decoding fails.
 * - Remote image URLs (`<thumb>`, `<fanart>`) are intentionally ignored.
 */
object NfoParser {

    const val MAX_NFO_BYTES = 1024 * 1024 // 1 MiB

    private val GB18030: Charset = Charset.forName("GB18030")

    private val DOCTYPE_OR_ENTITY_RE = Regex("""<!\s*(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val TMDB_URL_RE = Regex(
        """(?:https?://)?(?:www\.)?(?:themoviedb\.org|tmdb\.org)/(movie|tv)/(\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val IMDB_URL_RE = Regex(
        """(?:https?://)?(?:(?:www|m)\.)?imdb\.com/title/(tt\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val DIGITS_ONLY_RE = Regex("""^\d+$""")
    private val IMDB_ID_RE = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)
    private val LEADING_INT_RE = Regex("""^(\d+)""")
    private val YEAR_PREFIX_RE = Regex("""^(\d{4})""")

    fun parse(input: InputStream, maxBytes: Int = MAX_NFO_BYTES): NfoData? {
        if (maxBytes <= 0) return null
        val bytes = readBounded(input, maxBytes) ?: return null
        return parse(bytes, maxBytes)
    }

    fun parse(bytes: ByteArray, maxBytes: Int = MAX_NFO_BYTES): NfoData? {
        if (bytes.isEmpty() || bytes.size > maxBytes) return null
        val text = decodeText(bytes) ?: return null
        return parseText(text)
    }

    fun parseText(rawText: String): NfoData? {
        val text = rawText.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return null

        if (text.startsWith("<")) {
            // Strictly reject DTD / ENTITY declarations in the XML prolog (before the root start tag)
            // without false-rejecting literal `<!DOCTYPE` text inside `<plot>` or `<overview>` bodies.
            val prolog = extractXmlProlog(text)
            if (DOCTYPE_OR_ENTITY_RE.containsMatchIn(prolog)) {
                return null
            }
            return parseXmlInternal(text)
        }

        // URL-only `.nfo` (e.g. `https://www.themoviedb.org/movie/12345` or `imdb.com/title/tt1234567`)
        return parseUrlOnly(text)
    }

    /**
     * Scans the XML prolog (everything preceding the first root element start tag `<tag`, skipping
     * whitespace, `<?...?>` XML declarations/PIs, and `<!--...-->` comments) so `<!DOCTYPE` /
     * `<!ENTITY` in the prolog is reliably caught while text inside element bodies is untouched.
     */
    internal fun extractXmlProlog(text: String): String {
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n || text[i] != '<') break
            when {
                text.startsWith("<!--", i) -> {
                    val end = text.indexOf("-->", i + 4)
                    i = if (end >= 0) end + 3 else n
                }
                text.startsWith("<?", i) -> {
                    val end = text.indexOf("?>", i + 2)
                    i = if (end >= 0) end + 2 else n
                }
                text.startsWith("<!", i) -> {
                    // Declaration (DOCTYPE / ENTITY / etc.) in prolog -> return everything up to end of declaration
                    val end = findDeclarationEnd(text, i)
                    return text.substring(0, end)
                }
                else -> {
                    // Reached root element start tag (`<movie`, `<tvshow`, etc.)
                    return text.substring(0, i)
                }
            }
        }
        return text
    }

    private fun findDeclarationEnd(text: String, start: Int): Int {
        var i = start + 2
        var bracketDepth = 0
        val n = text.length
        while (i < n) {
            when (text[i]) {
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                '>' -> if (bracketDepth == 0) return i + 1
            }
            i++
        }
        return n
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val remainingPlusOne = (maxBytes + 1) - total
            val toRead = minOf(buf.size, remainingPlusOne)
            val n = input.read(buf, 0, toRead)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeText(bytes: ByteArray): String? {
        // UTF-8 BOM: EF BB BF
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return decodeStrict(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
                ?: decodeStrict(bytes, 3, bytes.size - 3, GB18030)
        }
        // UTF-16LE BOM: FF FE
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return decodeStrict(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        // UTF-16BE BOM: FE FF
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return decodeStrict(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }
        // Default: strict UTF-8 first, then GB18030 fallback
        return decodeStrict(bytes, 0, bytes.size, StandardCharsets.UTF_8)
            ?: decodeStrict(bytes, 0, bytes.size, GB18030)
    }

    private fun decodeStrict(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String? {
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /**
     * Parses XML with Jsoup `Parser.xmlParser()`. Exposed `internal` so security tests can also
     * verify Jsoup directly never resolves external entities even if prolog pre-filtering were bypassed.
     */
    internal fun parseXmlInternal(text: String): NfoData? {
        val doc = try {
            Jsoup.parse(text, "", Parser.xmlParser())
        } catch (_: Exception) {
            return null
        }

        val root = doc.children().firstOrNull { el ->
            val name = el.tagName().lowercase(Locale.ROOT)
            name == "movie" || name == "tvshow" || name == "episodedetails"
        } ?: return null

        val rootName = root.tagName().lowercase(Locale.ROOT)
        // Strict truncation guard: non-empty NFO root MUST have its matching closing tag `</rootName>`
        // (an empty self-closing `<movie/>` has no data anyway, and `<actor/>` inside truncated XML must not fool this).
        val closeIdx = text.lastIndexOf("</$rootName>", ignoreCase = true)
        if (closeIdx < 0) {
            return null
        }

        val kind = when (rootName) {
            "movie" -> NfoKind.MOVIE
            "tvshow" -> NfoKind.SERIES
            "episodedetails" -> NfoKind.EPISODE
            else -> NfoKind.UNKNOWN
        }

        val title = directText(root, "title")
        val originalTitle = directText(root, "originaltitle")
        val premiered = directText(root, "premiered") ?: directText(root, "aired")
        val year = parseYear(directText(root, "year")) ?: parseYear(premiered)
        val plot = directText(root, "plot") ?: directText(root, "outline")
        val runtimeMin = parsePositiveIntPrefix(directText(root, "runtime"))

        val (rating, voteCount) = extractRatingAndVotes(root)
        val ids = extractIds(root, kind)
        var tmdbId = ids.tmdbId
        var imdbId = ids.imdbId
        val episodeTmdbId = ids.episodeTmdbId
        val tvdbId = ids.tvdbId

        // Combo NFO support: trailing URL after closing root tag (e.g. `</movie>\nhttps://themoviedb.org/movie/123`)
        val tail = text.substring(closeIdx + rootName.length + 3).trim()
        if (tail.isNotEmpty() && kind != NfoKind.EPISODE) {
            val tailUrl = parseUrlOnly(tail)
            if (tailUrl != null) {
                if (tmdbId == null) tmdbId = tailUrl.tmdbId
                if (imdbId == null) imdbId = tailUrl.imdbId
            }
        }

        val genres = directChildren(root, "genre")
            .mapNotNull { it.text().trim().takeIf { s -> s.isNotEmpty() } }
            .distinct()

        val directors = directChildren(root, "director")
            .mapNotNull { it.text().trim().takeIf { s -> s.isNotEmpty() } }
            .distinct()

        val actors = directChildren(root, "actor")
            .mapNotNull { actorEl ->
                val name = directText(actorEl, "name") ?: return@mapNotNull null
                val role = directText(actorEl, "role")
                val order = directText(actorEl, "order")?.toIntOrNull()
                // Intentionally ignore <thumb> remote URLs per spec
                NfoActor(name = name, role = role, order = order)
            }
            .withIndex()
            .sortedWith(compareBy<IndexedValue<NfoActor>> { it.value.order ?: Int.MAX_VALUE }.thenBy { it.index })
            .map { it.value }

        val season = directText(root, "season")?.toIntOrNull()?.takeIf { it >= 0 }
        val episode = directText(root, "episode")?.toIntOrNull()?.takeIf { it >= 0 }

        val data = NfoData(
            kind = kind,
            title = title,
            originalTitle = originalTitle,
            year = year,
            premiered = premiered,
            plot = plot,
            runtimeMin = runtimeMin,
            rating = rating,
            voteCount = voteCount,
            tmdbId = tmdbId,
            episodeTmdbId = episodeTmdbId,
            imdbId = imdbId,
            tvdbId = tvdbId,
            genres = genres,
            actors = actors,
            directors = directors,
            season = season,
            episode = episode,
        )
        return if (data.hasAnyData()) data else null
    }

    private fun parseUrlOnly(text: String): NfoData? {
        var tmdbId: String? = null
        var imdbId: String? = null
        var kind = NfoKind.UNKNOWN

        TMDB_URL_RE.find(text)?.let { m ->
            kind = if (m.groupValues[1].equals("tv", ignoreCase = true)) NfoKind.SERIES else NfoKind.MOVIE
            tmdbId = m.groupValues[2]
        }
        IMDB_URL_RE.find(text)?.let { m ->
            imdbId = m.groupValues[1].lowercase(Locale.ROOT)
        }
        if (tmdbId == null && imdbId == null) return null
        return NfoData(
            kind = kind,
            tmdbId = tmdbId,
            imdbId = imdbId,
        )
    }

    private fun extractRatingAndVotes(root: Element): Pair<Float?, Int?> {
        val ratingsContainer = directChildren(root, "ratings").firstOrNull()
        if (ratingsContainer != null) {
            val ratingEls = directChildren(ratingsContainer, "rating")
            val preferred = ratingEls.firstOrNull { el ->
                val name = el.attr("name").trim().lowercase(Locale.ROOT)
                name == "themoviedb" || name == "tmdb"
            } ?: ratingEls.firstOrNull { el ->
                el.attr("default").equals("true", ignoreCase = true)
            } ?: ratingEls.firstOrNull()

            if (preferred != null) {
                val value = parseRating(directText(preferred, "value"), preferred.attr("max"))
                val votes = parseVotes(directText(preferred, "votes"))
                if (value != null) {
                    return value to (votes ?: parseVotes(directText(root, "votes")))
                }
            }
        }
        val legacyRating = parseRating(directText(root, "rating"), null)
        val legacyVotes = parseVotes(directText(root, "votes"))
        return legacyRating to legacyVotes
    }

    private data class ExtractedIds(
        val tmdbId: String?,
        val episodeTmdbId: String?,
        val imdbId: String?,
        val tvdbId: String?,
    )

    private fun extractIds(root: Element, kind: NfoKind): ExtractedIds {
        var tmdbId: String? = null
        var episodeTmdbId: String? = null
        var imdbId: String? = null
        var tvdbId: String? = null

        // 1. Modern <uniqueid type="tmdb|imdb|tvdb">...</uniqueid>
        for (el in directChildren(root, "uniqueid")) {
            val type = el.attr("type").trim().lowercase(Locale.ROOT)
            val value = el.text().trim()
            if (value.isEmpty()) continue
            when (type) {
                "tmdb", "themoviedb" -> if (DIGITS_ONLY_RE.matches(value)) {
                    if (kind == NfoKind.EPISODE) {
                        if (episodeTmdbId == null) episodeTmdbId = value
                    } else {
                        if (tmdbId == null) tmdbId = value
                    }
                }
                "imdb" -> if (imdbId == null && IMDB_ID_RE.matches(value)) imdbId = value.lowercase(Locale.ROOT)
                "tvdb" -> if (tvdbId == null && DIGITS_ONLY_RE.matches(value)) tvdbId = value
            }
        }

        // 2. Legacy <tmdbid> / <imdbid> / <imdb> / <id>
        directText(root, "tmdbid")?.takeIf { DIGITS_ONLY_RE.matches(it) }?.let { rawTmdb ->
            if (kind == NfoKind.EPISODE) {
                if (episodeTmdbId == null) episodeTmdbId = rawTmdb
            } else {
                if (tmdbId == null) tmdbId = rawTmdb
            }
        }
        if (imdbId == null) {
            val rawImdb = directText(root, "imdbid") ?: directText(root, "imdb")
            rawImdb?.takeIf { IMDB_ID_RE.matches(it) }?.let { imdbId = it.lowercase(Locale.ROOT) }
        }
        directText(root, "id")?.let { rawId ->
            when {
                IMDB_ID_RE.matches(rawId) && imdbId == null -> imdbId = rawId.lowercase(Locale.ROOT)
                DIGITS_ONLY_RE.matches(rawId) -> when (kind) {
                    // Kodi legacy `<tvshow><id>81189</id>` is a TVDB id, NOT TMDB!
                    NfoKind.SERIES -> if (tvdbId == null) tvdbId = rawId
                    // Episode legacy `<id>` is never the show's TMDB id
                    NfoKind.EPISODE -> if (tvdbId == null) tvdbId = rawId
                    else -> if (tmdbId == null) tmdbId = rawId
                }
            }
        }

        return ExtractedIds(
            tmdbId = tmdbId,
            episodeTmdbId = episodeTmdbId,
            imdbId = imdbId,
            tvdbId = tvdbId,
        )
    }

    private fun directChildren(parent: Element, tagName: String): List<Element> =
        parent.children().filter { it.tagName().equals(tagName, ignoreCase = true) }

    private fun directText(parent: Element, tagName: String): String? =
        directChildren(parent, tagName).firstOrNull()?.text()?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseYear(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val m = YEAR_PREFIX_RE.find(raw.trim()) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        return y.takeIf { it in 1800..2100 }
    }

    private fun parsePositiveIntPrefix(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val m = LEADING_INT_RE.find(raw.trim()) ?: return null
        val v = m.groupValues[1].toIntOrNull() ?: return null
        return v.takeIf { it > 0 }
    }

    private fun parseRating(raw: String?, maxAttr: String?): Float? {
        if (raw.isNullOrBlank()) return null
        val v = raw.trim().toFloatOrNull() ?: return null
        if (!v.isFinite() || v <= 0f) return null
        val max = maxAttr?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: 10f
        val scaled = if (max != 10f) (v / max) * 10f else v
        return scaled.takeIf { it in 0f..10f }
    }

    private fun parseVotes(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().replace(",", "")
        return cleaned.toIntOrNull()?.takeIf { it >= 0 }
    }
}
