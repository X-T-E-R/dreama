package com.limelight.local.library

import com.limelight.local.media.SourceKind
import java.util.Calendar
import java.util.Locale

enum class GuessKind {
    MOVIE,
    EPISODE,
    UNKNOWN,
    OTHER,
}

data class ParsedName(
    val title: String,
    val altTitle: String? = null,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeEnd: Int? = null,
    val kind: GuessKind,
    val edition: String? = null,
    val part: Int? = null,
    val height: Int? = null,
    val hdr: String? = null,
    val codec: String? = null,
    /** For [GuessKind.UNKNOWN]: true when [title] contains CJK or at least 2 Latin words. */
    val looksLikeTitle: Boolean = false,
    /** True when the file or an ancestor folder matches skip rules (Extras, Sample, Trailer, hidden). */
    val skipped: Boolean = false,
)

/**
 * Pure-Kotlin media filename and parent-folder parser implementing the rules in
 * `docs/specs/09-infuse-home.md`. Does no network I/O and touches no filesystem.
 */
object FileNameParser {

    private const val MAX_INPUT_LEN = 2048

    private val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mts",
        "wmv", "flv", "rmvb", "rm", "3gp", "3g2", "mpg", "mpeg", "vob",
        "ogm", "ogv", "iso", "strm", "f4v", "asf", "divx", "tp", "trp",
    )

    private val SKIP_FOLDERS = setOf(
        "extras",
        "featurettes",
        "behind the scenes",
        "deleted scenes",
        "trailers",
        "sample",
        ".actors",
        "@eadir",
        "#recycle",
        ".@__thumb",
        "\$recycle.bin",
    )

    private val SKIP_FILENAME_TRAILER_OR_SAMPLE =
        Regex("""-(?:trailer|sample)(?:$|[^a-z])""", RegexOption.IGNORE_CASE)
    private val SKIP_FILENAME_SAMPLE_DOT =
        Regex("""(?:^|[^a-z0-9])sample\.""", RegexOption.IGNORE_CASE)

    private val CAMERA_PREFIX_RE =
        Regex("""^(?:VID|IMG|PXL|DJI|MVIMG)_""", RegexOption.IGNORE_CASE)
    private val SCREENRECORD_RE =
        Regex("""(?:screen[\s._-]?record(?:ing)?|录屏)""", RegexOption.IGNORE_CASE)
    private val LEADING_DATE_SEP_RE =
        Regex("""^(?:19|20)\d{2}[.\-_](?:0?[1-9]|1[0-2])[.\-_](?:0?[1-9]|[12]\d|3[01])(?=$|[^0-9])""")
    private val LEADING_DATE_COMPACT_RE =
        Regex("""^(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])(?:[_\-\sT]?\d{4,6})?(?=$|[^0-9])""")

    private val GENERIC_MOVIE_NAMES = setOf("movie", "video", "film", "main", "正片")
    private val HEX_16_PLUS_RE = Regex("""^[0-9a-f]{16,}$""", RegexOption.IGNORE_CASE)

    private val RESOLUTION_NUMBERS = setOf(480, 576, 720, 1080, 2160)

    private val GROUP_CJK_KEYWORDS = listOf("字幕组", "字幕", "组", "发布", "压制")
    private val GROUP_LATIN_RE = Regex("""(?:subs?|raws?)""", RegexOption.IGNORE_CASE)

    private val LANG_SUB_TOKENS = setOf(
        "chs", "cht", "gb", "big5", "sc", "tc",
        "简", "繁", "简体", "繁体", "简繁", "简中", "繁中", "简日", "繁日",
        "中字", "中英", "双语", "内封", "内嵌", "外挂", "中英字幕", "中英双字",
        "简繁中字", "简繁内封", "简繁外挂", "国语", "粤语", "国粤双语",
    )

    // Season & episode patterns (order follows spec Rule 3)
    private val SXX_EXX_RE = Regex(
        """(?<![A-Za-z0-9])S(\d{1,2})[.\s]?E(\d{1,4})(?:\s*[-~]\s*E?(\d{1,4})|E(\d{1,4}))?(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val NXNN_OR_DIM_RE = Regex(
        """(?<![A-Za-z0-9])(\d{1,4})[xX](\d{2,4})(?![A-Za-z0-9])""",
    )
    private val CN_EPISODE_RE = Regex(
        """第\s*([0-9一二三四五六七八九十百零〇两]+)\s*[集话話回期](?:\s*[-~至到]\s*第?\s*([0-9一二三四五六七八九十百零〇两]+)\s*[集话話回期]?)?""",
    )
    private val CN_SEASON_RE = Regex(
        """第\s*([0-9一二三四五六七八九十百零〇两]+)\s*[季部]""",
    )
    private val EP_RE = Regex(
        """(?<![A-Za-z0-9])(?:EP(?:\.|\s)?|E\.?)(\d{1,4})(?:\s*[-~]\s*E?P?(\d{1,4}))?(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val FANSUB_DASH_EP_RE = Regex(
        """(?:^|\s)[-\u2013\u2014]\s*(\d{1,4})(?:v\d)?(?=$|\s)""",
        RegexOption.IGNORE_CASE,
    )
    private val SEASON_WORD_RE = Regex(
        """(?<![A-Za-z0-9])Season\s*(\d{1,2})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val SEASON_SHORT_RE = Regex(
        """(?<![A-Za-z0-9])S(\d{1,2})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val SPECIAL_WITH_NUM_RE = Regex(
        """(?<![A-Za-z0-9])(?:SP|OVA|特别篇)\s*(\d{1,3})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val SPECIAL_MARKER_RE = Regex(
        """(?<![A-Za-z0-9])(?:Specials?|SPs?|OVA|OVAs|特别篇)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    // Season folder whole-name patterns
    private val FOLDER_SEASON_EN_RE = Regex("""^(?:Season\s*|S)(\d{1,2})$""", RegexOption.IGNORE_CASE)
    private val FOLDER_SEASON_CN_RE = Regex("""^第\s*([0-9一二三四五六七八九十百零〇两]+)\s*[季部]$""")
    private val FOLDER_SPECIAL_RE = Regex("""^(?:Specials?|SPs?|OVA|OVAs|特别篇)$""", RegexOption.IGNORE_CASE)

    // Part / multi-disc pattern (Rule 5 - recorded in `part`, does NOT trigger MOVIE classification alone)
    private val PART_RE = Regex(
        """(?<![A-Za-z0-9])(?:CD|Part|Pt|Disc|Disk)\s*(\d{1,2})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    // Edition patterns (Rule 5)
    private val EDITION_RE = Regex(
        """(?<![A-Za-z0-9])(Director'?s\s+Cut|Extended(?:\s+(?:Cut|Edition))?|Unrated(?:\s+(?:Cut|Edition))?|IMAX(?:\s+Edition)?|Remastered)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    // Resolution / source / codec / HDR / audio / Chinese release tag patterns (Rule 5)
    private val RES_TAG_RE = Regex(
        """(?<![A-Za-z0-9])(2160p|1080p|1080i|720p|576p|480p|4K|UHD)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val DIM_RES_RE = Regex(
        """(?<![A-Za-z0-9])(\d{3,4})[xX](\d{3,4})(?![A-Za-z0-9])""",
    )
    private val SOURCE_TAG_RE = Regex(
        """(?<![A-Za-z0-9])(Blu-?Ray|BDRip|BDRemux|REMUX|WEB-?DL|WEBRip|HDTV|DVDRip|HDRip)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val BARE_WEB_TAG_RE = Regex("""(?<![A-Za-z0-9])WEB(?![A-Za-z0-9])""")
    private val CODEC_TAG_RE = Regex(
        """(?<![A-Za-z0-9])(x265|x264|H\.?265|H\.?264|HEVC|AVC|AV1|10bit|8bit)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val HDR_TAG_RE = Regex(
        """(?<![A-Za-z0-9])(HDR10\+|HDR10|HDR|DoVi)(?![A-Za-z0-9])|(?<![A-Za-z0-9])(DV)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val BARE_DV_RE = Regex("""(?<![A-Za-z0-9])DV(?![A-Za-z0-9])""")
    private val AUDIO_TAG_RE = Regex(
        """(?<![A-Za-z0-9])(DTS-HD(?:\s*MA)?|DTS-X|DTS|TrueHD|Atmos|DDP\s*[257]\.[01]|DDP|DD\s*[257]\.[01]|EAC3|AC3|AAC(?:\s*[257]\.[01])?|FLAC)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val CN_RELEASE_TAG_RE = Regex(
        """(?:国粤双语|国语|粤语|中英字幕|中英双字|中字|双语|高清|蓝光)""",
    )

    private val YEAR_4_RE = Regex("""(?<![0-9])((?:19|20)\d{2})(?![0-9pPiIkK])""")
    private val PURE_DIGITS_1_4_RE = Regex("""^(\d{1,4})$""")
    private val PRESERVE_PAREN_PART_RE = Regex("""^(?:上|下|中|前篇|后篇|前編|後編)$""")
    private val TRAILING_GROUP_RE = Regex("""\s*-[A-Za-z0-9]+$""")
    private val LATIN_WORD_RE = Regex("""[A-Za-z]+""")
    private val MULTI_SPACE_RE = Regex("""\s+""")

    private data class BracketSegment(
        val raw: String,
        val inner: String,
        val open: Char,
        val startIdx: Int,
        val endIdx: Int,
    )

    private data class TechInfo(
        var height: Int? = null,
        var hdr: String? = null,
        var codec: String? = null,
        var edition: String? = null,
        var part: Int? = null,
        var hasReleaseTag: Boolean = false,
        var firstReleaseTagIdx: Int = Int.MAX_VALUE,
    )

    private data class EpInfo(
        var season: Int? = null,
        var episode: Int? = null,
        var episodeEnd: Int? = null,
        var seasonExplicit: Boolean = false,
        var firstMarkerIdx: Int = Int.MAX_VALUE,
    )

    fun defaultCurrentYear(): Int = Calendar.getInstance().get(Calendar.YEAR)

    /**
     * Convenience wrapper that splits a slash-delimited path (e.g. `剧集/潮汐表/第二季/EP05.mkv`)
     * into `folderPath` and `fileName` before invoking [parse].
     */
    fun parsePath(
        path: String,
        sourceKind: SourceKind = SourceKind.WEBDAV,
        currentYear: Int = defaultCurrentYear(),
    ): ParsedName {
        val normalized = path.replace('\\', '/')
        val lastSlash = normalized.lastIndexOf('/')
        val folder = if (lastSlash >= 0) normalized.substring(0, lastSlash) else ""
        val file = if (lastSlash >= 0) normalized.substring(lastSlash + 1) else normalized
        return parse(fileName = file, folderPath = folder, sourceKind = sourceKind, currentYear = currentYear)
    }

    /**
     * Returns true if the folder name itself should be skipped during scanning
     * (dot-prefixed folders, Extras, Featurettes, Sample, Trailers, `@eaDir`, etc.).
     */
    fun shouldSkipFolder(folderName: String): Boolean {
        val trimmed = folderName.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith(".")) return true
        return trimmed.lowercase(Locale.ROOT) in SKIP_FOLDERS
    }

    /**
     * Returns true if the given file/folder combination should be skipped per Rule 8.
     */
    fun shouldSkip(fileName: String, folderPath: String = ""): Boolean {
        if (folderPath.isNotEmpty()) {
            val segments = splitFolderSegments(folderPath)
            for (seg in segments) {
                if (shouldSkipFolder(seg)) return true
            }
        }
        val trimmed = TitleNormalizer.toHalfWidth(fileName.take(MAX_INPUT_LEN)).trim()
        if (trimmed.isEmpty()) return false
        return SKIP_FILENAME_TRAILER_OR_SAMPLE.containsMatchIn(trimmed) ||
            SKIP_FILENAME_SAMPLE_DOT.containsMatchIn(trimmed)
    }

    fun parse(
        fileName: String,
        folderPath: String = "",
        sourceKind: SourceKind = SourceKind.WEBDAV,
        currentYear: Int = defaultCurrentYear(),
    ): ParsedName {
        val safeFile = if (fileName.length > MAX_INPUT_LEN) fileName.substring(0, MAX_INPUT_LEN) else fileName
        val safeFolder = if (folderPath.length > MAX_INPUT_LEN) folderPath.substring(0, MAX_INPUT_LEN) else folderPath
        val maxYear = currentYear + 1

        // Rule 8: Skip non-library folders / trailers / samples
        if (shouldSkip(safeFile, safeFolder)) {
            return ParsedName(title = "", kind = GuessKind.OTHER, skipped = true)
        }

        val folderSegments = splitFolderSegments(safeFolder)
        val rawStem = stripVideoExtension(TitleNormalizer.toHalfWidth(safeFile).trim())

        // Rule 9 (early check): Camera / screen recording folders (LOCAL) and filenames -> OTHER
        if (isCameraOrScreenRecordFolder(folderSegments, sourceKind) || isCameraOrScreenRecordName(rawStem)) {
            return ParsedName(
                title = rawStem.trim(),
                kind = GuessKind.OTHER,
                looksLikeTitle = false,
            )
        }

        // Rule 1: Normalize dots/underscores and whitespace while preserving bracket structure
        val normalized = normalizeDelimiters(rawStem)

        // Rule 2: Extract and classify bracket segments
        val brackets = extractBrackets(normalized)
        val outsideRaw = removeBracketsPreservingSpaces(normalized, brackets)
        val tech = TechInfo()
        val ep = EpInfo()
        var bracketYear: Int? = null
        val candidateBracketTitles = ArrayList<BracketSegment>()
        val preservedParenIndices = HashSet<Int>()

        for ((idx, seg) in brackets.withIndex()) {
            val innerClean = MULTI_SPACE_RE.replace(seg.inner.trim(), " ")
            if (innerClean.isEmpty()) continue

            // Keep short Chinese part markers like 赤壁(上) attached to outside title
            if (seg.open == '(' && PRESERVE_PAREN_PART_RE.matches(innerClean) && outsideRaw.isNotBlank()) {
                preservedParenIndices += idx
                continue
            }

            // Year in brackets: (2023) / （2023） (also handle [2023] since years aren't episodes)
            val pureYear = innerClean.toIntOrNull()
            if (pureYear != null && innerClean.length == 4 && pureYear in 1900..maxYear) {
                if (seg.open == '(' || bracketYear == null) {
                    bracketYear = pureYear
                }
                continue
            }

            // Pure 1-4 digit episode in brackets: [05]
            val pureEpMatch = PURE_DIGITS_1_4_RE.matchEntire(innerClean)
            if (pureEpMatch != null) {
                val n = pureEpMatch.groupValues[1].toIntOrNull()
                if (n != null && n !in 1900..2099 && n !in RESOLUTION_NUMBERS) {
                    if (ep.episode == null) {
                        ep.episode = n
                    }
                    continue
                }
            }

            // Season/episode inside brackets: [第05集], [S01E05], [EP05], [第一季], [SP01]
            if (extractEpisodeFromBracket(innerClean, ep)) {
                continue
            }

            // Explicit group / fansub keywords
            if (isExplicitGroupTag(innerClean)) {
                continue
            }

            // Release tags / language / subtitle tags inside brackets
            val hadTag = extractTechFromText(innerClean, tech, trackCutoff = false)
            if (isOnlyTechOrLangOrYear(innerClean, maxYear)) {
                // Also extract year if combined like (2023 1080p)
                YEAR_4_RE.find(innerClean)?.groupValues?.get(1)?.toIntOrNull()?.let { y ->
                    if (y in 1900..maxYear && bracketYear == null) {
                        bracketYear = y
                    }
                }
                continue
            }
            if (hadTag && stripTechAndLang(innerClean).isBlank()) {
                continue
            }

            // Leading bracket with more brackets after it -> likely fansub/release group,
            // UNLESS outside is empty and this ends up being the only remaining text bracket.
            candidateBracketTitles += seg
        }

        // Rebuild outside text, restoring preserved parens like (上)
        val outsideText = if (preservedParenIndices.isEmpty()) {
            outsideRaw
        } else {
            removeBracketsPreservingSpaces(normalized, brackets, keepIndices = preservedParenIndices)
        }

        // Rule 3: Extract season & episode from outside text
        val outsideAfterEp = extractEpisodeAndSeason(outsideText, ep)

        // Rule 5: Extract release tags & part from outside text (and locate first release tag cutoff)
        extractTechFromText(outsideText, tech, trackCutoff = true)
        extractPartFromText(outsideText, tech)

        // Check if outsideText (after removing tech tags and part) is just a bare 1-4 digit episode number (e.g. `05.mkv`, `01.mkv`)
        val outsideNoPartOrTech = stripPartAndTrailingTags(outsideAfterEp, tech)
        val bareDigitsMatch = PURE_DIGITS_1_4_RE.matchEntire(outsideNoPartOrTech.trim())
        var usedBareDigitsAsEpisode = false
        if (ep.episode == null && bareDigitsMatch != null && brackets.isEmpty()) {
            val n = bareDigitsMatch.groupValues[1].toIntOrNull()
            if (n != null && n !in 1900..2099 && n !in RESOLUTION_NUMBERS) {
                ep.episode = n
                usedBareDigitsAsEpisode = true
            }
        }

        // Rule 4: Extract year (bracket year takes priority over bare year)
        var resolvedYear: Int? = bracketYear
        var yearCutIdx = Int.MAX_VALUE
        if (resolvedYear == null) {
            val searchLimit = minOf(tech.firstReleaseTagIdx, outsideText.length)
            val beforeRelease = outsideText.substring(0, searchLimit)
            val yearMatches = YEAR_4_RE.findAll(beforeRelease)
                .mapNotNull { m ->
                    val y = m.groupValues[1].toIntOrNull()
                    if (y != null && y in 1900..maxYear) m to y else null
                }
                .toList()
            if (yearMatches.isNotEmpty()) {
                val chosen = yearMatches.last()
                val prefixBeforeChosen = beforeRelease.substring(0, chosen.first.range.first)
                    .trim { it.isWhitespace() || it == '-' || it == '/' || it == '.' }
                // If there is only one year and nothing precedes it (e.g. `1917.1080p.mkv` or `2001.A.Space.Odyssey.1080p.mkv`),
                // it belongs to the title rather than being a release year.
                if (yearMatches.size >= 2 || prefixBeforeChosen.isNotEmpty()) {
                    resolvedYear = chosen.second
                    yearCutIdx = chosen.first.range.first
                }
            }
        }

        // Build cleaned title from outside text
        val cutIdx = minOf(
            outsideText.length,
            ep.firstMarkerIdx,
            tech.firstReleaseTagIdx,
            yearCutIdx,
        )
        var rawTitle = if (usedBareDigitsAsEpisode) {
            ""
        } else {
            val head = outsideText.substring(0, cutIdx)
            cleanTitleSegment(head, hasYearOrRelease = (resolvedYear != null || tech.hasReleaseTag))
        }

        // Rule 2 fallback: If outside has no title, pick first remaining bracket with CJK/letters
        // (dropping index-0 leading bracket when there are multiple candidates, since Rule 2 treats
        // leading bracket followed by other brackets as a release/fansub group).
        if (rawTitle.isBlank() && candidateBracketTitles.isNotEmpty()) {
            val filtered = candidateBracketTitles.filter { hasCjkOrLatin(it.inner) }
            val chosenBracket = if (
                filtered.size >= 2 &&
                brackets.size >= 2 &&
                filtered.first().startIdx == 0
            ) {
                filtered[1]
            } else {
                filtered.firstOrNull()
            }
            if (chosenBracket != null) {
                rawTitle = cleanTitleSegment(chosenBracket.inner, hasYearOrRelease = tech.hasReleaseTag)
            }
        }

        // Rule 6: Bilingual split
        var (title, altTitle) = splitBilingualTitle(rawTitle)

        // Rule 7: Parent folder completion (look at most 2 parent folders)
        val parent1 = folderSegments.lastOrNull()
        val parent2 = if (folderSegments.size >= 2) folderSegments[folderSegments.size - 2] else null

        if (ep.episode != null) {
            val parent1Season = parent1?.let { parseSeasonFolder(it) }
            if (title.isBlank()) {
                if (parent1Season != null) {
                    if (!ep.seasonExplicit) {
                        ep.season = parent1Season
                    }
                    if (parent2 != null) {
                        val (fTitle, fAlt, fYear) = parseFolderName(parent2, maxYear)
                        title = fTitle
                        altTitle = fAlt
                        if (resolvedYear == null && fYear != null) resolvedYear = fYear
                    }
                } else if (parent1 != null) {
                    val (fTitle, fAlt, fYear) = parseFolderName(parent1, maxYear)
                    title = fTitle
                    altTitle = fAlt
                    if (resolvedYear == null && fYear != null) resolvedYear = fYear
                }
            } else if (!ep.seasonExplicit && parent1Season != null) {
                ep.season = parent1Season
            }
            // Default season to 1 when episode exists without explicit season
            if (ep.season == null) {
                ep.season = 1
            }
        } else {
            // Non-episode Rule 7b: generic movie filename -> take title & year from immediate parent folder
            val stemLower = rawStem.trim().lowercase(Locale.ROOT)
            val titleLower = title.trim().lowercase(Locale.ROOT)
            val isGenericName = stemLower in GENERIC_MOVIE_NAMES ||
                titleLower in GENERIC_MOVIE_NAMES ||
                HEX_16_PLUS_RE.matches(stemLower)
            if (isGenericName && parent1 != null) {
                val (fTitle, fAlt, fYear) = parseFolderName(parent1, maxYear)
                if (fTitle.isNotBlank()) {
                    title = fTitle
                    altTitle = fAlt
                }
                if (resolvedYear == null && fYear != null) {
                    resolvedYear = fYear
                }
            } else if (title.isNotBlank() && resolvedYear == null && parent1 != null) {
                // Non-episode Rule 7c: filename has title but no year; parent folder is same title + year
                val (fTitle, fAlt, fYear) = parseFolderName(parent1, maxYear)
                if (fYear != null && sameNormalizedTitle(title, altTitle, fTitle, fAlt)) {
                    resolvedYear = fYear
                }
            }
        }

        // Rule 9: Final classification
        val finalKind = when {
            ep.episode != null -> GuessKind.EPISODE
            resolvedYear != null || tech.hasReleaseTag -> GuessKind.MOVIE
            else -> GuessKind.UNKNOWN
        }
        val finalSeason = if (finalKind == GuessKind.EPISODE) (ep.season ?: 1) else null
        val finalEpisode = if (finalKind == GuessKind.EPISODE) ep.episode else null
        val finalEpisodeEnd = if (finalKind == GuessKind.EPISODE) ep.episodeEnd else null

        val looksLike = isTitleLike(title) || (altTitle != null && isTitleLike(altTitle))

        return ParsedName(
            title = title,
            altTitle = altTitle,
            year = resolvedYear,
            season = finalSeason,
            episode = finalEpisode,
            episodeEnd = finalEpisodeEnd,
            kind = finalKind,
            edition = tech.edition,
            part = tech.part,
            height = tech.height,
            hdr = tech.hdr,
            codec = tech.codec,
            looksLikeTitle = looksLike,
            skipped = false,
        )
    }

    /**
     * Parses Arabic digits or Chinese numerals (一到九十九, 两, 零/〇, 百).
     * Returns null if input cannot be parsed as a valid non-negative integer.
     */
    fun parseChineseOrArabicInt(raw: String): Int? {
        val s = TitleNormalizer.toHalfWidth(raw).trim()
        if (s.isEmpty()) return null
        if (s.all { it in '0'..'9' }) {
            return s.toIntOrNull()
        }
        val hasUnit = s.any { it == '十' || it == '百' }
        if (!hasUnit) {
            // Pure positional Chinese digits like "零五" or "一二"
            var value = 0
            for (c in s) {
                val d = cnDigit(c) ?: return null
                value = value * 10 + d
                if (value > 9999) return null
            }
            return value
        }
        var total = 0
        var current = 0
        for (i in s.indices) {
            val c = s[i]
            when (c) {
                '百' -> {
                    val mult = if (current == 0) 1 else current
                    total += mult * 100
                    current = 0
                }
                '十' -> {
                    val mult = if (current == 0) 1 else current
                    total += mult * 10
                    current = 0
                }
                else -> {
                    val d = cnDigit(c) ?: return null
                    if (d == 0) {
                        current = 0
                    } else {
                        current = current * 10 + d
                    }
                }
            }
        }
        total += current
        return if (total in 0..9999) total else null
    }

    private fun cnDigit(c: Char): Int? = when (c) {
        '0', '零', '〇' -> 0
        '1', '一' -> 1
        '2', '二', '两', '兩' -> 2
        '3', '三' -> 3
        '4', '四' -> 4
        '5', '五' -> 5
        '6', '六' -> 6
        '7', '七' -> 7
        '8', '八' -> 8
        '9', '九' -> 9
        else -> null
    }

    private fun splitFolderSegments(folderPath: String): List<String> =
        folderPath.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun stripVideoExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.length - 1) return name
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return if (ext in VIDEO_EXTENSIONS) name.substring(0, dot) else name
    }

    private fun isCameraOrScreenRecordFolder(segments: List<String>, sourceKind: SourceKind): Boolean {
        if (sourceKind != SourceKind.LOCAL || segments.isEmpty()) return false
        val lower = segments.map { it.lowercase(Locale.ROOT) }
        for (i in lower.indices) {
            val seg = lower[i]
            if (seg == "dcim" || seg == "screenshots") return true
            if (seg == "movies" && i + 1 < lower.size && lower[i + 1] == "screenrecord") return true
        }
        return false
    }

    private fun isCameraOrScreenRecordName(stem: String): Boolean {
        val t = stem.trim()
        if (t.isEmpty()) return false
        if (CAMERA_PREFIX_RE.containsMatchIn(t)) return true
        if (SCREENRECORD_RE.containsMatchIn(t)) return true
        if (LEADING_DATE_SEP_RE.containsMatchIn(t)) return true
        if (LEADING_DATE_COMPACT_RE.containsMatchIn(t)) return true
        return false
    }

    /**
     * Replaces `.` and `_` with spaces while preserving:
     * - `H.264` / `H.265`
     * - Single-digit decimal numbers like `5.1`, `7.1`, `2.0` (e.g. `DDP5.1`),
     *   NOT 4-digit years or resolutions like `1917.2019` or `2023.2160p`.
     */
    private fun normalizeDelimiters(input: String): String {
        val sb = StringBuilder(input.length)
        val n = input.length
        for (i in 0 until n) {
            val c = input[i]
            when (c) {
                '_' -> sb.append(' ')
                '.' -> {
                    val prev = if (i > 0) input[i - 1] else '\u0000'
                    val next = if (i + 1 < n) input[i + 1] else '\u0000'
                    val isH26x = (prev == 'H' || prev == 'h') &&
                        (i == 1 || !input[i - 2].isLetterOrDigit()) &&
                        i + 3 < n && input[i + 1] == '2' && input[i + 2] == '6' &&
                        (input[i + 3] == '4' || input[i + 3] == '5') &&
                        (i + 4 >= n || !input[i + 4].isLetterOrDigit())
                    val isShortDecimal = prev in '0'..'9' && next in '0'..'9' &&
                        (i < 2 || input[i - 2] !in '0'..'9') &&
                        (i + 2 >= n || input[i + 2] !in '0'..'9')
                    if (isH26x || isShortDecimal) {
                        sb.append('.')
                    } else {
                        sb.append(' ')
                    }
                }
                else -> sb.append(c)
            }
        }
        return MULTI_SPACE_RE.replace(sb.toString(), " ").trim()
    }

    private fun extractBrackets(text: String): List<BracketSegment> {
        val result = ArrayList<BracketSegment>()
        var i = 0
        val n = text.length
        while (i < n) {
            val open = text[i]
            val close = when (open) {
                '[' -> ']'
                '【' -> '】'
                '(' -> ')'
                else -> null
            }
            if (close != null) {
                val end = text.indexOf(close, i + 1)
                if (end > i) {
                    result += BracketSegment(
                        raw = text.substring(i, end + 1),
                        inner = text.substring(i + 1, end),
                        open = open,
                        startIdx = i,
                        endIdx = end + 1,
                    )
                    i = end + 1
                    continue
                }
            }
            i++
        }
        return result
    }

    private fun removeBracketsPreservingSpaces(
        text: String,
        brackets: List<BracketSegment>,
        keepIndices: Set<Int> = emptySet(),
    ): String {
        if (brackets.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        for ((idx, b) in brackets.withIndex()) {
            if (b.startIdx > cursor) {
                sb.append(text, cursor, b.startIdx)
            }
            if (idx in keepIndices) {
                sb.append(text, b.startIdx, b.endIdx)
            } else {
                sb.append(' ')
            }
            cursor = b.endIdx
        }
        if (cursor < text.length) {
            sb.append(text, cursor, text.length)
        }
        return MULTI_SPACE_RE.replace(sb.toString(), " ").trim()
    }

    private fun isExplicitGroupTag(inner: String): Boolean {
        if (inner.contains('@')) return true
        for (kw in GROUP_CJK_KEYWORDS) {
            if (inner.contains(kw)) return true
        }
        if (GROUP_LATIN_RE.containsMatchIn(inner)) return true
        return false
    }

    private fun isOnlyTechOrLangOrYear(inner: String, maxYear: Int): Boolean {
        val cleaned = stripTechAndLang(inner)
        if (cleaned.isEmpty()) return true
        val leftoverTokens = cleaned.split(Regex("""[\s&+/|,_-]+""")).filter { it.isNotEmpty() }
        return leftoverTokens.all { tok ->
            val y = tok.toIntOrNull()
            (y != null && tok.length == 4 && y in 1900..maxYear) ||
                tok.lowercase(Locale.ROOT) in LANG_SUB_TOKENS
        }
    }

    private fun stripTechAndLang(text: String): String {
        var s = text
        s = RES_TAG_RE.replace(s, " ")
        s = DIM_RES_RE.replace(s) { m ->
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            if (w >= 320 && h >= 480) " " else m.value
        }
        s = SOURCE_TAG_RE.replace(s, " ")
        s = BARE_WEB_TAG_RE.replace(s, " ")
        s = CODEC_TAG_RE.replace(s, " ")
        s = HDR_TAG_RE.replace(s, " ")
        s = AUDIO_TAG_RE.replace(s, " ")
        s = EDITION_RE.replace(s, " ")
        s = PART_RE.replace(s, " ")
        s = CN_RELEASE_TAG_RE.replace(s, " ")
        val tokens = s.split(Regex("""[\s&+/|,_-]+""")).filter { it.isNotEmpty() }
        return tokens.filter { it.lowercase(Locale.ROOT) !in LANG_SUB_TOKENS }.joinToString(" ")
    }

    private fun extractEpisodeFromBracket(inner: String, ep: EpInfo): Boolean {
        SXX_EXX_RE.find(inner)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) {
                if (ep.episode == null) {
                    ep.season = s
                    ep.seasonExplicit = true
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[3], m.groupValues[4])
                }
                return true
            }
        }
        CN_EPISODE_RE.find(inner)?.let { m ->
            val e = parseChineseOrArabicInt(m.groupValues[1])
            if (e != null) {
                if (ep.episode == null) {
                    ep.episode = e
                    val endRaw = m.groupValues[2]
                    if (endRaw.isNotEmpty()) {
                        val endVal = parseChineseOrArabicInt(endRaw)
                        if (endVal != null && endVal > e) ep.episodeEnd = endVal
                    }
                }
                CN_SEASON_RE.find(inner)?.let { sm ->
                    parseChineseOrArabicInt(sm.groupValues[1])?.let { sVal ->
                        if (!ep.seasonExplicit) {
                            ep.season = sVal
                            ep.seasonExplicit = true
                        }
                    }
                }
                return true
            }
        }
        EP_RE.find(inner)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) {
                if (ep.episode == null) {
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[2], "")
                }
                return true
            }
        }
        SPECIAL_WITH_NUM_RE.find(inner)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) {
                if (ep.episode == null) {
                    ep.season = 0
                    ep.seasonExplicit = true
                    ep.episode = e
                }
                return true
            }
        }
        FOLDER_SEASON_CN_RE.matchEntire(inner)?.let { m ->
            parseChineseOrArabicInt(m.groupValues[1])?.let { sVal ->
                if (!ep.seasonExplicit) {
                    ep.season = sVal
                    ep.seasonExplicit = true
                }
                return true
            }
        }
        FOLDER_SEASON_EN_RE.matchEntire(inner)?.let { m ->
            m.groupValues[1].toIntOrNull()?.let { sVal ->
                if (!ep.seasonExplicit) {
                    ep.season = sVal
                    ep.seasonExplicit = true
                }
                return true
            }
        }
        if (FOLDER_SPECIAL_RE.matches(inner)) {
            if (!ep.seasonExplicit) {
                ep.season = 0
                ep.seasonExplicit = true
            }
            return true
        }
        return false
    }

    private fun extractEpisodeAndSeason(text: String, ep: EpInfo): String {
        if (text.isEmpty()) return text

        // 1. S01E02 / S01E01-E02 / S01E01E02
        SXX_EXX_RE.find(text)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) {
                ep.season = s
                ep.seasonExplicit = true
                ep.episode = e
                ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[3], m.groupValues[4])
                ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                return text
            }
        }

        // 2. 1x05 (excluding WxH resolutions like 1920x1080 where W>=320 && H>=480)
        for (m in NXNN_OR_DIM_RE.findAll(text)) {
            val firstStr = m.groupValues[1]
            val secondStr = m.groupValues[2]
            val first = firstStr.toIntOrNull() ?: continue
            val second = secondStr.toIntOrNull() ?: continue
            if (first >= 320 && second >= 480) {
                continue // Resolution, handled by extractTechFromText
            }
            if (firstStr.length <= 2 && secondStr.length in 2..3) {
                ep.season = first
                ep.seasonExplicit = true
                ep.episode = second
                ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                return text
            }
        }

        // 3. 第X集/话/話/回/期 and optional 第X季/部
        CN_EPISODE_RE.find(text)?.let { m ->
            val e = parseChineseOrArabicInt(m.groupValues[1])
            if (e != null) {
                if (ep.episode == null) {
                    ep.episode = e
                    val endRaw = m.groupValues[2]
                    if (endRaw.isNotEmpty()) {
                        val endVal = parseChineseOrArabicInt(endRaw)
                        if (endVal != null && endVal > e) ep.episodeEnd = endVal
                    }
                }
                ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
            }
        }

        // 4. EP02 / E02 / Ep.02 / EP 02
        if (ep.episode == null) {
            EP_RE.find(text)?.let { m ->
                val e = m.groupValues[1].toIntOrNull()
                if (e != null) {
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[2], "")
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
        }

        // 5. SP01 / OVA 01 / 特别篇 01
        if (ep.episode == null) {
            SPECIAL_WITH_NUM_RE.find(text)?.let { m ->
                val e = m.groupValues[1].toIntOrNull()
                if (e != null) {
                    ep.season = 0
                    ep.seasonExplicit = true
                    ep.episode = e
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
        }

        // 6. Fansub style ` - 05 `
        if (ep.episode == null) {
            for (m in FANSUB_DASH_EP_RE.findAll(text)) {
                val n = m.groupValues[1].toIntOrNull() ?: continue
                if (n in 1900..2099 || n in RESOLUTION_NUMBERS) continue
                // Require some title text before the dash
                if (text.substring(0, m.range.first).isNotBlank()) {
                    ep.episode = n
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                    break
                }
            }
        }

        // Season modifiers (only applied when an episode was detected in outside or brackets)
        if (ep.episode != null) {
            CN_SEASON_RE.find(text)?.let { m ->
                parseChineseOrArabicInt(m.groupValues[1])?.let { sVal ->
                    if (!ep.seasonExplicit) {
                        ep.season = sVal
                        ep.seasonExplicit = true
                    }
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
            SEASON_WORD_RE.find(text)?.let { m ->
                m.groupValues[1].toIntOrNull()?.let { sVal ->
                    if (!ep.seasonExplicit) {
                        ep.season = sVal
                        ep.seasonExplicit = true
                    }
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
            SEASON_SHORT_RE.find(text)?.let { m ->
                m.groupValues[1].toIntOrNull()?.let { sVal ->
                    if (!ep.seasonExplicit) {
                        ep.season = sVal
                        ep.seasonExplicit = true
                    }
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
            if (!ep.seasonExplicit) {
                SPECIAL_MARKER_RE.find(text)?.let { m ->
                    ep.season = 0
                    ep.seasonExplicit = true
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
        }

        return text
    }

    private fun parseEpisodeEnd(episode: Int, dashGroup: String, directGroup: String): Int? {
        val raw = if (directGroup.isNotEmpty()) directGroup else dashGroup
        if (raw.isEmpty()) return null
        val endVal = raw.toIntOrNull() ?: return null
        if (endVal <= episode) return null
        if (directGroup.isEmpty() && (endVal in 1900..2099 || endVal in RESOLUTION_NUMBERS)) return null
        return endVal
    }

    private fun extractTechFromText(text: String, tech: TechInfo, trackCutoff: Boolean): Boolean {
        if (text.isEmpty()) return false
        var found = false

        fun mark(idx: Int) {
            found = true
            tech.hasReleaseTag = true
            if (trackCutoff) {
                tech.firstReleaseTagIdx = minOf(tech.firstReleaseTagIdx, idx)
            }
        }

        for (m in RES_TAG_RE.findAll(text)) {
            mark(m.range.first)
            val h = when (m.groupValues[1].lowercase(Locale.ROOT)) {
                "2160p", "4k", "uhd" -> 2160
                "1080p", "1080i" -> 1080
                "720p" -> 720
                "576p" -> 576
                "480p" -> 480
                else -> null
            }
            if (h != null && (tech.height == null || h > tech.height!!)) {
                tech.height = h
            }
        }

        for (m in DIM_RES_RE.findAll(text)) {
            val w = m.groupValues[1].toIntOrNull() ?: continue
            val h = m.groupValues[2].toIntOrNull() ?: continue
            if (w >= 320 && h >= 480) {
                mark(m.range.first)
                if (tech.height == null || h > tech.height!!) {
                    tech.height = h
                }
            }
        }

        for (m in SOURCE_TAG_RE.findAll(text)) {
            mark(m.range.first)
        }
        for (m in BARE_WEB_TAG_RE.findAll(text)) {
            mark(m.range.first)
        }

        for (m in CODEC_TAG_RE.findAll(text)) {
            mark(m.range.first)
            val c = when (m.groupValues[1].lowercase(Locale.ROOT).replace(".", "")) {
                "x265", "h265", "hevc" -> "HEVC"
                "x264", "h264", "avc" -> "AVC"
                "av1" -> "AV1"
                else -> null
            }
            if (c != null && tech.codec == null) {
                tech.codec = c
            }
        }

        for (m in HDR_TAG_RE.findAll(text)) {
            val matched = m.groupValues[1].ifEmpty { m.groupValues[2] }
            // Only treat bare `DV` as HDR tag when uppercase (avoid matching lowercase words)
            if (matched.equals("dv", ignoreCase = true) && !BARE_DV_RE.matches(matched)) {
                continue
            }
            mark(m.range.first)
            val hdrVal = when (matched.lowercase(Locale.ROOT)) {
                "hdr10+" -> "HDR10+"
                "hdr10" -> "HDR10"
                "hdr" -> "HDR"
                "dv", "dovi" -> "DV"
                else -> null
            }
            if (hdrVal != null && tech.hdr == null) {
                tech.hdr = hdrVal
            }
        }

        for (m in AUDIO_TAG_RE.findAll(text)) {
            mark(m.range.first)
        }

        for (m in EDITION_RE.findAll(text)) {
            mark(m.range.first)
            val lower = m.groupValues[1].lowercase(Locale.ROOT)
            val ed = when {
                lower.startsWith("extended") -> "Extended"
                lower.startsWith("director") -> "Director's Cut"
                lower.startsWith("unrated") -> "Unrated"
                lower.startsWith("imax") -> "IMAX"
                lower.startsWith("remastered") -> "Remastered"
                else -> null
            }
            if (ed != null && tech.edition == null) {
                tech.edition = ed
            }
        }

        for (m in CN_RELEASE_TAG_RE.findAll(text)) {
            mark(m.range.first)
        }

        return found
    }

    private fun extractPartFromText(text: String, tech: TechInfo) {
        if (text.isEmpty()) return
        PART_RE.find(text)?.let { m ->
            val p = m.groupValues[1].toIntOrNull()
            if (p != null && p > 0) {
                tech.part = p
            }
        }
    }

    private fun stripPartAndTrailingTags(text: String, tech: TechInfo): String {
        val cut = minOf(text.length, tech.firstReleaseTagIdx)
        var s = text.substring(0, cut)
        s = PART_RE.replace(s, " ")
        return MULTI_SPACE_RE.replace(s, " ").trim()
    }

    private fun cleanTitleSegment(raw: String, hasYearOrRelease: Boolean): String {
        var s = PART_RE.replace(raw, " ")
        if (hasYearOrRelease) {
            s = TRAILING_GROUP_RE.replace(s, "")
        }
        s = MULTI_SPACE_RE.replace(s, " ").trim()
        s = s.trimEnd('-', '_', '/', '|', '·', '—', '–', '.', ':', ' ')
            .trimStart('-', '_', '/', '|', '·', '—', '–', ' ')
            .trim()
        return s
    }

    private fun splitBilingualTitle(raw: String): Pair<String, String?> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "" to null
        if (!TitleNormalizer.containsCjk(trimmed)) return trimmed to null
        if (!LATIN_WORD_RE.containsMatchIn(trimmed)) return trimmed to null

        val tokens = trimmed.split(' ').filter { it.isNotEmpty() }
        if (tokens.size < 2) return trimmed to null

        val firstCjk = tokens.indexOfFirst { TitleNormalizer.containsCjk(it) }
        val lastCjk = tokens.indexOfLast { TitleNormalizer.containsCjk(it) }
        if (firstCjk < 0 || lastCjk < 0) return trimmed to null

        // Case 1: CJK segment first, followed by Latin segment (e.g. `流浪地球2 The Wandering Earth II`)
        if (lastCjk < tokens.lastIndex && firstCjk == 0) {
            // If a standalone number right after CJK precedes Latin words, attach it to CJK (`流浪地球 2 The ...`)
            var splitAfter = lastCjk
            while (splitAfter + 1 < tokens.lastIndex && tokens[splitAfter + 1].all { it in '0'..'9' }) {
                splitAfter++
            }
            val cjkPart = tokens.subList(0, splitAfter + 1).joinToString(" ")
                .trimEnd('-', '/', '|', ' ')
            val latinPart = tokens.subList(splitAfter + 1, tokens.size).joinToString(" ")
                .trimStart('-', '/', '|', ' ')
            if (cjkPart.isNotEmpty() && countLatinLetters(latinPart) >= 2) {
                return cjkPart to latinPart
            }
        }

        // Case 2: Latin segment first, followed by CJK segment (e.g. `The Wandering Earth II 流浪地球2`)
        if (firstCjk > 0 && lastCjk == tokens.lastIndex) {
            val latinPart = tokens.subList(0, firstCjk).joinToString(" ")
                .trimEnd('-', '/', '|', ' ')
            val cjkPart = tokens.subList(firstCjk, tokens.size).joinToString(" ")
                .trimStart('-', '/', '|', ' ')
            if (cjkPart.isNotEmpty() && !TitleNormalizer.containsCjk(latinPart) && countLatinLetters(latinPart) >= 2) {
                return cjkPart to latinPart
            }
        }

        // Handle leading Latin followed by CJK + trailing digit (e.g. `The Wandering Earth II 流浪地球 2`)
        if (firstCjk > 0) {
            val tailAfterCjk = tokens.subList(lastCjk + 1, tokens.size)
            val tailAllNumOrPunct = tailAfterCjk.all { tok -> tok.all { it in '0'..'9' || it in "()上中下" } }
            if (tailAllNumOrPunct) {
                val latinPart = tokens.subList(0, firstCjk).joinToString(" ")
                    .trimEnd('-', '/', '|', ' ')
                val cjkPart = tokens.subList(firstCjk, tokens.size).joinToString(" ")
                    .trimStart('-', '/', '|', ' ')
                if (cjkPart.isNotEmpty() && !TitleNormalizer.containsCjk(latinPart) && countLatinLetters(latinPart) >= 2) {
                    return cjkPart to latinPart
                }
            }
        }

        return trimmed to null
    }

    private fun countLatinLetters(s: String): Int {
        var count = 0
        for (c in s) {
            if (c in 'A'..'Z' || c in 'a'..'z') count++
        }
        return count
    }

    internal fun parseSeasonFolder(folderName: String): Int? {
        val norm = normalizeDelimiters(TitleNormalizer.toHalfWidth(folderName).trim())
        if (norm.isEmpty()) return null
        FOLDER_SEASON_EN_RE.matchEntire(norm)?.let { return it.groupValues[1].toIntOrNull() }
        FOLDER_SEASON_CN_RE.matchEntire(norm)?.let { return parseChineseOrArabicInt(it.groupValues[1]) }
        if (FOLDER_SPECIAL_RE.matches(norm)) return 0
        return null
    }

    private fun parseFolderName(folderName: String, maxYear: Int): Triple<String, String?, Int?> {
        val norm = normalizeDelimiters(TitleNormalizer.toHalfWidth(folderName).trim())
        if (norm.isEmpty()) return Triple("", null, null)
        val brackets = extractBrackets(norm)
        var bracketYear: Int? = null
        val kept = HashSet<Int>()
        for ((idx, b) in brackets.withIndex()) {
            val inner = b.inner.trim()
            if (b.open == '(' && PRESERVE_PAREN_PART_RE.matches(inner)) {
                kept += idx
                continue
            }
            val y = inner.toIntOrNull()
            if (y != null && inner.length == 4 && y in 1900..maxYear) {
                if (b.open == '(' || bracketYear == null) bracketYear = y
            }
        }
        val outside = removeBracketsPreservingSpaces(norm, brackets, keepIndices = kept)
        val tech = TechInfo()
        extractTechFromText(outside, tech, trackCutoff = true)
        var year = bracketYear
        var yearCut = Int.MAX_VALUE
        if (year == null) {
            val beforeRelease = outside.substring(0, minOf(outside.length, tech.firstReleaseTagIdx))
            val ys = YEAR_4_RE.findAll(beforeRelease)
                .mapNotNull { m -> m.groupValues[1].toIntOrNull()?.takeIf { it in 1900..maxYear }?.let { m to it } }
                .toList()
            if (ys.isNotEmpty()) {
                val chosen = ys.last()
                val prefix = beforeRelease.substring(0, chosen.first.range.first).trim()
                if (ys.size >= 2 || prefix.isNotEmpty()) {
                    year = chosen.second
                    yearCut = chosen.first.range.first
                }
            }
        }
        val cut = minOf(outside.length, tech.firstReleaseTagIdx, yearCut)
        val cleaned = cleanTitleSegment(outside.substring(0, cut), hasYearOrRelease = (year != null || tech.hasReleaseTag))
        val (t, alt) = splitBilingualTitle(cleaned)
        return Triple(t, alt, year)
    }

    private fun sameNormalizedTitle(t1: String, alt1: String?, t2: String, alt2: String?): Boolean {
        val set1 = listOfNotNull(t1, alt1).map { TitleNormalizer.normalizeForMatch(it) }.filter { it.isNotEmpty() }.toSet()
        val set2 = listOfNotNull(t2, alt2).map { TitleNormalizer.normalizeForMatch(it) }.filter { it.isNotEmpty() }.toSet()
        return set1.any { it in set2 }
    }

    private fun hasCjkOrLatin(text: String): Boolean {
        for (c in text) {
            if (TitleNormalizer.isCjkIdeograph(c) || c in 'A'..'Z' || c in 'a'..'z') return true
        }
        return false
    }

    /**
     * Spec Rule 9: a title "looks like a title" when it contains at least one CJK character
     * OR at least two Latin words.
     */
    fun isTitleLike(title: String): Boolean {
        if (title.isBlank()) return false
        if (TitleNormalizer.containsCjk(title)) return true
        var wordCount = 0
        for (ignored in LATIN_WORD_RE.findAll(title)) {
            wordCount++
            if (wordCount >= 2) return true
        }
        return false
    }
}
