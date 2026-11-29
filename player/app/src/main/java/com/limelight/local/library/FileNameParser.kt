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
    /** For [GuessKind.UNKNOWN]: true when [title] contains CJK/Kana/Hangul or at least 2 Latin words. */
    val looksLikeTitle: Boolean = false,
    /** True when the file or an ancestor folder matches skip rules (Extras, Sample, Trailer, hidden). */
    val skipped: Boolean = false,
    /**
     * Candidate episode number for CJK title + space/dot + 1-3 trailing digits (e.g. `甄嬛传 01.mp4`,
     * `甄嬛传 01 1080p.mp4`, `甄嬛传 2011 01.mp4`). The scanner promotes siblings sharing
     * [episodeCandidateTitle] to [GuessKind.EPISODE] when sibling promotion criteria match.
     */
    val episodeCandidate: Int? = null,
    /** Prefix title paired with [episodeCandidate] (e.g. `"甄嬛传"`). */
    val episodeCandidateTitle: String? = null,
    /** True when the raw candidate digit token was zero-padded (e.g. `01`, `02`, `001`). */
    val episodeCandidateZeroPadded: Boolean = false,
    /** True when [episodeCandidate] appeared immediately after a 4-digit year (e.g. `甄嬛传 2011 01.mp4`). */
    val episodeCandidateAfterYear: Boolean = false,
)

/**
 * Pure-Kotlin media filename and parent-folder parser implementing the rules in
 * `docs/specs/09-infuse-home.md`. Does no network I/O and touches no filesystem.
 */
object FileNameParser {

    const val MAX_INPUT_LEN = 512

    private val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mts",
        "wmv", "flv", "rmvb", "rm", "3gp", "3g2", "mpg", "mpeg", "vob",
        "ogm", "ogv", "iso", "strm", "f4v", "asf", "divx", "tp", "trp",
    )

    /**
     * NAS and OS housekeeping folders (recycle bins, thumbnail and snapshot stores, file system
     * leftovers). Never media, so hidden when browsing a share as well as skipped when scanning.
     */
    private val SYSTEM_FOLDERS = setOf(
        "@eadir",
        "#recycle",
        "@recycle",
        "#snapshot",
        "@recently-snapshot",
        "\$recycle.bin",
        "system volume information",
        "lost+found",
    )

    private val SKIP_FOLDERS = setOf(
        "extras",
        "featurettes",
        "behind the scenes",
        "deleted scenes",
        "trailers",
        "sample",
        ".actors",
        ".@__thumb",
    ) + SYSTEM_FOLDERS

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

    // Resource site domains & names stripped before dot->space normalization
    private val SITE_DOMAIN_RE = Regex(
        """(?i)(?:https?://)?(?:www\.[a-z0-9-]{1,63}(?:\.[a-z0-9-]{1,63}){1,3}|[a-z0-9][a-z0-9-]{0,62}(?:\.[a-z0-9-]{1,62}){0,3}\.(?:com|org|net|cc|cn|vip|xyz|info|biz)|(?:dygod|dy2018|dytt8|dytt|ygdy8|bd2020|mp4ba|btbtt|rarbg|yts|yify)\.[a-z]{2,6})(?![a-z0-9])""",
    )
    private val SITE_NAME_RE = Regex(
        """(?:阳光电影|电影天堂|飘花电影网|飘花电影|电影港|人人影视|人人美剧|片源网|高清电台|龙部落|迅雷电影|6v电影|66影视|最新电影|BT天堂|BT之家|BD影视|迅播影院)""",
        RegexOption.IGNORE_CASE,
    )

    // Hard group keywords (matched safely with word boundaries / CamelCase suffix)
    private val GROUP_CJK_HARD_KEYWORDS = listOf("字幕组", "字幕社", "字幕", "发布", "压制")
    private val GROUP_LATIN_WORD_RE = Regex("""\b(?:subs?|raws?)\b""", RegexOption.IGNORE_CASE)
    private val GROUP_LATIN_CAMEL_SUFFIX_RE = Regex("""(?:Subs?|Raws?)\b""")
    private val GROUP_CJK_SUFFIX_RE = Regex("""[组社]$""")

    private val LANG_SUB_AND_NOISE_TOKENS = setOf(
        "chs", "cht", "gb", "big5", "sc", "tc",
        "mp4", "mkv", "avi", "mov", "webm", "flv", "ts",
        "gb_mp4", "big5_mp4", "chs_mp4", "cht_mp4", "gb_mkv", "big5_mkv", "chs_mkv", "cht_mkv",
        "baha", "bilibili", "b-global", "end", "fin", "final", "repack", "proper", "mp4ba",
        "v2", "v3", "uncensored",
        "简", "繁", "简体", "繁体", "简繁", "简中", "繁中", "简日", "繁日",
        "中字", "中英", "双语", "内封", "内嵌", "外挂", "中英字幕", "中英双字", "国英双语", "中英双语",
        "简繁中字", "简繁内封", "简繁外挂", "国语", "粤语", "国粤双语", "国语中英双字", "国语中字",
        "国漫", "日漫", "美漫", "番剧", "新番", "动画", "动漫", "电影", "剧集", "电视剧", "纪录片", "综艺",
        "完", "完结", "全集", "合集", "无修", "修正",
    )

    private val BRACKET_TOKEN_SPLIT_RE = Regex("""[\s&+/|,_-]+""")

    // Season & episode patterns (order follows spec Rule 3)
    private val SXX_EXX_RE = Regex(
        """(?<![A-Za-z0-9])S(\d{1,2})[.\s]?E(\d{1,4})(?:\s*[-~]\s*E?(\d{1,4})|E(\d{1,4}))?(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val SEASON_EPISODE_WORD_RE = Regex(
        """(?<![A-Za-z0-9])Season\s*(\d{1,2})[\s._-]+(?:Episode|Ep\.?)\s*(\d{1,4})(?:\s*[-~]\s*(?:Episode|Ep\.?)?\s*(\d{1,4}))?(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val EPISODE_WORD_RE = Regex(
        """(?<![A-Za-z0-9])Episode\s*(\d{1,4})(?:\s*[-~]\s*(?:Episode\s*)?(\d{1,4}))?(?![A-Za-z0-9])""",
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
    // CJK title followed directly by `-` or `_` + 1-3 digits (e.g. `繁花-01.mp4`, `繁花_05.mkv`)
    private val CJK_SEP_EP_RE = Regex(
        """([\u4E00-\u9FFF\u3400-\u4DBF\uF900-\uFAFF])\s*[-_]\s*(\d{1,3})(?=$|[^0-9A-Za-z])""",
    )
    // CJK title + space/dot + 1-3 trailing digits -> episodeCandidate (e.g. `甄嬛传 01.mp4`, `甄嬛传.01.mp4`)
    private val CJK_SPACE_EP_CANDIDATE_RE = Regex(
        """^(.+[\u4E00-\u9FFF\u3400-\u4DBF\uF900-\uFAFF])\s+(\d{1,3})$""",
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

    // Bracket episode variants: `[05]`, `[05v2]`, `[05END]`, `[05完]`, `[01-12]`
    private val BRACKET_SINGLE_EP_RE = Regex("""^(\d{1,4})(?:v\d|END|FIN|完结|完)?$""", RegexOption.IGNORE_CASE)
    private val BRACKET_RANGE_EP_RE = Regex("""^(\d{1,4})\s*[-~]\s*(\d{1,4})(?:v\d|END|FIN|完结|完|全)?$""", RegexOption.IGNORE_CASE)

    // Season folder whole-name patterns
    private val FOLDER_SEASON_EN_RE = Regex("""^(?:Season\s*|S)(\d{1,2})$""", RegexOption.IGNORE_CASE)
    private val FOLDER_SEASON_CN_RE = Regex("""^第\s*([0-9一二三四五六七八九十百零〇两]+)\s*[季部]$""")
    private val FOLDER_SPECIAL_RE = Regex("""^(?:Specials?|SPs?|OVA|OVAs|特别篇)$""", RegexOption.IGNORE_CASE)

    // Multi-part patterns: compact (`CD1`, `Part1`, `pt2`, `Disc1`) anywhere; spaced `Part N` ONLY after year/release tag
    private val PART_COMPACT_RE = Regex(
        """(?<![A-Za-z0-9])(?:CD\s*|Pt\.?\s*|Disc\s*|Disk\s*|Part)(\d{1,2})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val PART_SPACED_RE = Regex(
        """(?<![A-Za-z0-9])Part\s+(\d{1,2})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    // Edition patterns (Rule 5)
    private val EDITION_RE = Regex(
        """(?<![A-Za-z0-9])(Director'?s\s+Cut|Extended(?:\s+(?:Cut|Edition))?|Unrated(?:\s+(?:Cut|Edition))?|IMAX(?:\s+Edition)?|Remastered)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    // Resolution / source / codec / HDR / audio / Chinese release tag patterns (Rule 5)
    private val RES_TAG_RE = Regex(
        """(?<![A-Za-z0-9])((?:HD|BD)?2160p|(?:HD|BD)?1080p|(?:HD|BD)?1080i|(?:HD|BD)?720p|576p|480p|(?:HD|BD)?4K|UHD)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val DIM_RES_RE = Regex(
        """(?<![A-Za-z0-9])(\d{3,4})[xX](\d{3,4})(?![A-Za-z0-9])""",
    )
    private val SOURCE_TAG_RE = Regex(
        """(?<![A-Za-z0-9])(Blu-?Ray|BDRip|BDRemux|REMUX|WEB-?DL|WEBRip|HDTV|DVDRip|HDRip|HDTC|DVDScr|Mp4Ba)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val UPPER_SOURCE_TAG_RE = Regex("""(?<![A-Za-z0-9])(WEB|HD|BD|TC)(?![A-Za-z0-9])""")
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
        """(?:国粤双语|国英双语|中英双语|国语中英双字|国语中字|中英字幕|中英双字|国语|粤语|中字|双语|高清|蓝光)""",
    )

    private val YEAR_4_RE = Regex("""(?<![0-9])((?:19|20)\d{2})(?![0-9pPiIkK])""")
    // Resolution / stereo / frame-rate tokens indicating a bare `1920` is pixel width, not the year 1920.
    private val RESOLUTION_CONTEXT_RE = Regex(
        """(?<![A-Za-z0-9])(?:2D|3D|H?SBS|H?OU|TAB|LR|TB|VR180|VR360|180|360|\d{2,3}fps|width|px)(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val UNDERSCORE_1920_RE = Regex("""(?:_1920(?=$|[^0-9])|(?<=^|[^0-9])1920_)""")
    private val PURE_DIGITS_1_3_RE = Regex("""^(\d{1,3})$""")
    private val PURE_DIGITS_1_4_RE = Regex("""^(\d{1,4})$""")
    private val PRESERVE_PAREN_PART_RE = Regex("""^(?:上|下|中|前篇|后篇|前編|後編)$""")
    private val BOOK_TITLE_MARKS_RE = Regex("""[《》]""")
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
        var hasExplicitResolution: Boolean = false,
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
     * Entries no listing shows, browsing or scanning: dot-prefixed names (as WebDAV hides them)
     * and the [SYSTEM_FOLDERS]. Narrower than [shouldSkipFolder], which also skips Extras,
     * Trailers and the like when scanning.
     */
    fun isSystemEntry(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith(".")) return true
        return trimmed.lowercase(Locale.ROOT) in SYSTEM_FOLDERS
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
        val hasTrailerOrSample = trimmed.indexOf('-') >= 0 &&
            (trimmed.contains('t', ignoreCase = true) || trimmed.contains('s', ignoreCase = true)) &&
            SKIP_FILENAME_TRAILER_OR_SAMPLE.containsMatchIn(trimmed)
        if (hasTrailerOrSample) return true
        return trimmed.indexOf('.') >= 0 &&
            trimmed.contains('s', ignoreCase = true) &&
            SKIP_FILENAME_SAMPLE_DOT.containsMatchIn(trimmed)
    }

    private data class CharSummary(
        val hasLetter: Boolean,
        val hasDigit: Boolean,
        val hasCjk: Boolean,
        val hasKanaOrHangul: Boolean,
        val hasDot: Boolean,
    )

    private fun summarizeChars(s: String): CharSummary {
        var letter = false
        var digit = false
        var cjk = false
        var kh = false
        var dot = false
        for (i in s.indices) {
            val c = s[i]
            when {
                c in 'A'..'Z' || c in 'a'..'z' -> letter = true
                c in '0'..'9' -> digit = true
                c == '.' -> dot = true
                TitleNormalizer.isCjkIdeograph(c) -> cjk = true
                TitleNormalizer.isKanaOrHangul(c) -> kh = true
            }
        }
        return CharSummary(letter, digit, cjk, kh, dot)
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
        val stemChars = summarizeChars(rawStem)

        // Fast-path: pure punctuation / whitespace / emoji filenames cannot match any title, year, or episode
        if (!stemChars.hasLetter && !stemChars.hasDigit && !stemChars.hasCjk && !stemChars.hasKanaOrHangul) {
            return ParsedName(
                title = "",
                kind = if (isCameraOrScreenRecordFolder(folderSegments, sourceKind)) GuessKind.OTHER else GuessKind.UNKNOWN,
                looksLikeTitle = false,
            )
        }

        // Rule 9 (early check): Camera / screen recording folders (LOCAL) and filenames -> OTHER
        if (isCameraOrScreenRecordFolder(folderSegments, sourceKind) || isCameraOrScreenRecordName(rawStem, stemChars)) {
            return ParsedName(
                title = rawStem.trim(),
                kind = GuessKind.OTHER,
                looksLikeTitle = false,
            )
        }

        // Strip resource-site domains & known download site names before dot->space normalization
        val siteCleanedStem = stripSiteNoise(rawStem, stemChars)

        // Check CJK + `-`/`_` + 1-3 digits BEFORE `_` becomes space (e.g. `繁花-01.mp4`, `繁花_05.mkv`)
        val cjkSepPreMatch = if (stemChars.hasCjk && stemChars.hasDigit) detectCjkSepEpisode(siteCleanedStem) else null

        // Rule 1: Normalize dots/underscores and whitespace while preserving bracket structure
        val normalized = normalizeDelimiters(siteCleanedStem)

        // Rule 2: Extract and classify bracket segments
        val brackets = extractBrackets(normalized)
        val outsideRaw = removeBracketsPreservingSpaces(normalized, brackets)

        // Only scan for explicit resolution elsewhere when a bracket actually contains a bare resolution number
        // like `[1080]` (so `[Subs][One Piece][1080][1080P]` treats `[1080]` as episode 1080).
        val needsExplicitResCheck = brackets.any { seg ->
            seg.inner.trim().toIntOrNull() in RESOLUTION_NUMBERS
        }
        val hasExplicitResAnywhere = needsExplicitResCheck && (
            RES_TAG_RE.containsMatchIn(normalized) ||
                DIM_RES_RE.findAll(normalized).any { m ->
                    (m.groupValues[1].toIntOrNull() ?: 0) >= 320 && (m.groupValues[2].toIntOrNull() ?: 0) >= 480
                }
            )

        val tech = TechInfo(hasExplicitResolution = hasExplicitResAnywhere)
        val ep = EpInfo()
        var bracketYear: Int? = null
        val textBrackets = ArrayList<BracketSegment>()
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

            // Bracket episode range: `[01-12]`, `[01-02完]`
            val rangeEp = BRACKET_RANGE_EP_RE.matchEntire(innerClean)
            if (rangeEp != null) {
                val startEp = rangeEp.groupValues[1].toIntOrNull()
                val endEp = rangeEp.groupValues[2].toIntOrNull()
                if (startEp != null && endEp != null && endEp > startEp &&
                    startEp !in 1900..2099 && endEp !in 1900..2099
                ) {
                    if (ep.episode == null) {
                        ep.episode = startEp
                        ep.episodeEnd = endEp
                    }
                    continue
                }
            }

            // Bracket single episode: `[05]`, `[05v2]`, `[05END]`, `[05完]`, or `[1080]` when `[1080P]` is present
            val singleEp = BRACKET_SINGLE_EP_RE.matchEntire(innerClean)
            if (singleEp != null) {
                val n = singleEp.groupValues[1].toIntOrNull()
                val hasSuffix = innerClean.length > singleEp.groupValues[1].length
                val allowedNumber = n != null && n !in 1900..2099 &&
                    (n !in RESOLUTION_NUMBERS || hasSuffix || hasExplicitResAnywhere)
                if (allowedNumber) {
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

            // Release tags / language / container / category noise inside brackets
            val hadTag = extractTechFromText(innerClean, tech, trackCutoff = false)
            if (isOnlyTechOrLangOrYear(innerClean, maxYear)) {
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

            // Collect remaining text brackets; group-keyword filtering runs in Pass 2 so the
            // sole remaining candidate is NEVER dropped.
            textBrackets += seg
        }

        // Rebuild outside text, restoring preserved parens like (上)
        val outsideText = if (preservedParenIndices.isEmpty()) {
            outsideRaw
        } else {
            removeBracketsPreservingSpaces(normalized, brackets, keepIndices = preservedParenIndices)
        }

        // Rule 3: Extract season & episode from outside text
        val outsideAfterEp = extractEpisodeAndSeason(outsideText, ep, cjkSepPreMatch)

        // Rule 5: Extract release tags & compact parts from outside text (and locate first release tag cutoff)
        extractTechFromText(outsideText, tech, trackCutoff = true)
        extractCompactPartFromText(outsideText, tech)

        // Inspect parent folders early so pure-digit filename rule knows whether parent1 is `片名 (年份)`
        val parent1 = folderSegments.lastOrNull()
        val parent2 = if (folderSegments.size >= 2) folderSegments[folderSegments.size - 2] else null
        val parent1Season = parent1?.let { parseSeasonFolder(it) }
        val parent1Parsed = parent1?.let { parseFolderName(it, maxYear) }
        val parent1HasTitleAndYear = parent1Season == null &&
            parent1Parsed != null &&
            parent1Parsed.first.isNotBlank() &&
            parent1Parsed.third != null

        // Check if outsideText (after removing tech tags and compact part) is just a bare 1-4 digit episode number
        // Rule 3c: when parent1 is `片名 (年份)` (not a season folder), bare digits are NOT episodes (e.g. `电影/雾港 (2025)/1.mkv`).
        val outsideNoPartOrTech = stripPartAndTrailingTags(outsideAfterEp, tech)
        val bareDigitsMatch = PURE_DIGITS_1_4_RE.matchEntire(outsideNoPartOrTech.trim())
        var usedBareDigitsAsEpisode = false
        if (ep.episode == null && bareDigitsMatch != null && brackets.isEmpty() && !parent1HasTitleAndYear) {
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
                    if (y == null || y !in 1900..maxYear) {
                        null
                    } else if (y == 1920 && isBare1920ResolutionWidth(siteCleanedStem)) {
                        null
                    } else {
                        m to y
                    }
                }
                .toList()
            if (yearMatches.isNotEmpty()) {
                val chosen = yearMatches.last()
                val prefixBeforeChosen = beforeRelease.substring(0, chosen.first.range.first)
                    .trim { it.isWhitespace() || it == '-' || it == '/' || it == '.' }
                if (yearMatches.size >= 2 || prefixBeforeChosen.isNotEmpty()) {
                    resolvedYear = chosen.second
                    yearCutIdx = chosen.first.range.first
                }
            }
        }

        // Spaced `Part N` only counts as multi-part AFTER year or release tag (keeps `Harry Potter ... Part 2 2011` intact!)
        if (tech.part == null) {
            val afterCutoffIdx = minOf(yearCutIdx, tech.firstReleaseTagIdx)
            if (afterCutoffIdx < outsideText.length) {
                PART_SPACED_RE.find(outsideText, startIndex = afterCutoffIdx)?.let { m ->
                    val p = m.groupValues[1].toIntOrNull()
                    if (p != null && p > 0) tech.part = p
                }
            }
        }

        // Build cleaned title from outside text (NEVER strip `-word` from the title segment!)
        val cutIdx = minOf(
            outsideText.length,
            ep.firstMarkerIdx,
            tech.firstReleaseTagIdx,
            yearCutIdx,
        )
        var rawTitle = if (usedBareDigitsAsEpisode) {
            ""
        } else {
            cleanTitleSegment(outsideText.substring(0, cutIdx), stripCompactPart = tech.part != null)
        }

        // Rule 6: Bilingual split (also populated from multi-bracket candidates when outside has no title)
        var (title, altTitle) = splitBilingualTitle(rawTitle)

        // Rule 2 Pass 2: If outside has no title, pick from remaining text brackets
        if (title.isBlank() && textBrackets.isNotEmpty()) {
            val picked = pickTitleFromBrackets(textBrackets, brackets.size)
            title = picked.first
            altTitle = picked.second
        }

        // Rule 7: Parent folder completion (look at most 2 parent folders)
        if (ep.episode != null) {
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
                } else if (parent1Parsed != null) {
                    title = parent1Parsed.first
                    altTitle = parent1Parsed.second
                    if (resolvedYear == null && parent1Parsed.third != null) resolvedYear = parent1Parsed.third
                }
            } else if (!ep.seasonExplicit && parent1Season != null) {
                ep.season = parent1Season
            }
            if (ep.season == null) {
                ep.season = 1
            }
        } else {
            val stemLower = rawStem.trim().lowercase(Locale.ROOT)
            val titleLower = title.trim().lowercase(Locale.ROOT)
            val isGenericName = stemLower in GENERIC_MOVIE_NAMES ||
                titleLower in GENERIC_MOVIE_NAMES ||
                HEX_16_PLUS_RE.matches(stemLower)
            val isPartOnlyInMovieFolder = title.isBlank() && tech.part != null && parent1HasTitleAndYear
            val isBareDigitInMovieFolder = bareDigitsMatch != null && brackets.isEmpty() && parent1HasTitleAndYear

            if ((isGenericName || isPartOnlyInMovieFolder || isBareDigitInMovieFolder) && parent1Parsed != null) {
                if (parent1Parsed.first.isNotBlank()) {
                    title = parent1Parsed.first
                    altTitle = parent1Parsed.second
                }
                if (resolvedYear == null && parent1Parsed.third != null) {
                    resolvedYear = parent1Parsed.third
                }
            } else if (title.isNotBlank() && resolvedYear == null && parent1Parsed != null) {
                val (fTitle, fAlt, fYear) = parent1Parsed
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

        // Rule 3b: CJK title + space/dot + 1-3 trailing digits -> episodeCandidate (for P2 sibling promotion)
        // Also catches `甄嬛传 2011 01.mp4` where a bare 1-3 digit episode token sits right after the 4-digit year.
        var epCandidate: Int? = null
        var epCandidateTitle: String? = null
        var epCandidateZeroPadded = false
        var epCandidateAfterYear = false
        if (finalKind != GuessKind.EPISODE && title.isNotBlank()) {
            CJK_SPACE_EP_CANDIDATE_RE.matchEntire(title)?.let { m ->
                val prefix = m.groupValues[1].trim()
                val rawNum = m.groupValues[2]
                val num = rawNum.toIntOrNull()
                if (prefix.isNotEmpty() && num != null && num !in RESOLUTION_NUMBERS) {
                    epCandidate = num
                    epCandidateTitle = prefix
                    epCandidateZeroPadded = rawNum.length >= 2 && rawNum[0] == '0'
                }
            }
            if (epCandidate == null &&
                resolvedYear != null &&
                yearCutIdx < outsideText.length &&
                TitleNormalizer.containsCjk(title)
            ) {
                val afterStart = minOf(yearCutIdx + 4, outsideText.length)
                val afterEnd = minOf(outsideText.length, tech.firstReleaseTagIdx)
                if (afterStart < afterEnd) {
                    val afterYear = outsideText.substring(afterStart, afterEnd)
                        .trim { it.isWhitespace() || it == '-' || it == '.' || it == '_' }
                    PURE_DIGITS_1_3_RE.matchEntire(afterYear)?.let { m ->
                        val rawNum = m.groupValues[1]
                        val num = rawNum.toIntOrNull()
                        if (num != null && num !in RESOLUTION_NUMBERS) {
                            epCandidate = num
                            epCandidateTitle = title
                            epCandidateZeroPadded = rawNum.length >= 2 && rawNum[0] == '0'
                            epCandidateAfterYear = true
                        }
                    }
                }
            }
        }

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
            episodeCandidate = epCandidate,
            episodeCandidateTitle = epCandidateTitle,
            episodeCandidateZeroPadded = epCandidateZeroPadded,
            episodeCandidateAfterYear = epCandidateAfterYear,
        )
    }

    /**
     * Parses Arabic digits or Chinese numerals (一到九十九, 两, 零/〇, 百), capped at `0..9999`.
     * Pure digits > 9999 (e.g. `第20230512期` date issues) return `null`.
     */
    fun parseChineseOrArabicInt(raw: String): Int? {
        val s = TitleNormalizer.toHalfWidth(raw).trim()
        if (s.isEmpty()) return null
        if (s.all { it in '0'..'9' }) {
            return s.toIntOrNull()?.takeIf { it in 0..9999 }
        }
        val hasUnit = s.any { it == '十' || it == '百' }
        if (!hasUnit) {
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

    private fun stripSiteNoise(stem: String, chars: CharSummary = summarizeChars(stem)): String {
        var s = stem
        if (chars.hasDot && chars.hasLetter) {
            s = SITE_DOMAIN_RE.replace(s, " ")
        }
        if (chars.hasCjk) {
            s = SITE_NAME_RE.replace(s, " ")
        }
        return s
    }

    /**
     * Distinguishes unbracketed `1920` pixel-width suffixes (e.g. `ToS_2D_1920.mp4`,
     * `C_sharp_1920.mp4`, `Video_1920x1080.mp4`) from genuine 1920 release years such as
     * `The.Cabinet.of.Dr.Caligari.1920.mkv`, `Movie.1920.mkv`, `电影.1920.mkv`,
     * `Way Down East 1920.mkv`, `电影 (1920).mkv`, and `Movie.1920.1080p.mkv`.
     */
    private fun isBare1920ResolutionWidth(rawStem: String): Boolean {
        // Bare `1920` directly attached to `_` in the original stem (e.g. `ToS_2D_1920`, `C_sharp_1920`) -> pixel width
        if (UNDERSCORE_1920_RE.containsMatchIn(rawStem)) return true
        // Accompanying 2D/3D/SBS/OU/VR/fps resolution/projection context in the same filename
        if (RESOLUTION_CONTEXT_RE.containsMatchIn(rawStem)) return true
        return false
    }

    /**
     * Detects `繁花-01` / `繁花_05` BEFORE `_` is converted to space, returning `(prefixBeforeSep, epNum)`.
     */
    private fun detectCjkSepEpisode(stem: String): Pair<String, Int>? {
        val m = CJK_SEP_EP_RE.find(stem) ?: return null
        val n = m.groupValues[2].toIntOrNull() ?: return null
        if (n in RESOLUTION_NUMBERS) return null
        // Extract prefix up to and including the CJK character right before `-`/`_`
        val cjkEnd = m.range.first + 1
        val prefix = stem.substring(0, cjkEnd)
        return prefix to n
    }

    private fun pickTitleFromBrackets(
        textBrackets: List<BracketSegment>,
        totalBrackets: Int,
    ): Pair<String, String?> {
        val usable = textBrackets.filter { hasTitleChar(it.inner) }
        if (usable.isEmpty()) return "" to null
        if (usable.size == 1) {
            // Sole remaining candidate is NEVER dropped by group keywords
            return splitBilingualTitle(cleanTitleSegment(usable[0].inner))
        }

        // Step A: Drop hard group tags while keeping at least 1 candidate
        var candidates = usable.filterNot { isHardGroupTag(it.inner) }
        if (candidates.isEmpty()) candidates = usable

        // Step B: Drop trailing `组`/`社` soft group tags only when another candidate remains
        if (candidates.size > 1) {
            val withoutSoftCjk = candidates.filterNot { GROUP_CJK_SUFFIX_RE.containsMatchIn(it.inner.trim()) }
            if (withoutSoftCjk.isNotEmpty()) candidates = withoutSoftCjk
        }

        // Step C: Drop position-0 leading bracket ONLY if it looks like a release/fansub group
        // (pure Latin or contains `-`/`&`/`_`) AND another candidate remains.
        if (candidates.size > 1 && totalBrackets >= 2 && candidates.first().startIdx == 0 && looksLikeGroupBracket(candidates.first().inner)) {
            candidates = candidates.drop(1)
        }

        if (candidates.size == 1) {
            return splitBilingualTitle(cleanTitleSegment(candidates[0].inner))
        }

        // Step D: Prefer candidate containing CJK/Kana/Hangul as `title`, and a remaining Latin candidate as `altTitle`
        val cjkCand = candidates.firstOrNull { TitleNormalizer.containsCjkKanaOrHangul(it.inner) }
        if (cjkCand != null) {
            val primaryCleaned = cleanTitleSegment(cjkCand.inner)
            val (t, altFromSame) = splitBilingualTitle(primaryCleaned)
            val latinCand = if (altFromSame == null) {
                candidates.firstOrNull {
                    it !== cjkCand &&
                        !TitleNormalizer.containsCjkKanaOrHangul(it.inner) &&
                        countLatinLetters(it.inner) >= 2
                }?.let { cleanTitleSegment(it.inner) }?.takeIf { it.isNotBlank() }
            } else {
                altFromSame
            }
            return t to latinCand
        }

        return splitBilingualTitle(cleanTitleSegment(candidates.first().inner))
    }

    private fun isHardGroupTag(inner: String): Boolean {
        if (inner.contains('@')) return true
        for (kw in GROUP_CJK_HARD_KEYWORDS) {
            if (inner.contains(kw)) return true
        }
        if (GROUP_LATIN_WORD_RE.containsMatchIn(inner)) return true
        if (GROUP_LATIN_CAMEL_SUFFIX_RE.containsMatchIn(inner)) return true
        return false
    }

    private fun looksLikeGroupBracket(inner: String): Boolean {
        val t = inner.trim()
        if (t.isEmpty()) return false
        if (t.contains('-') || t.contains('&') || t.contains('_') || t.contains('@')) return true
        return !TitleNormalizer.containsCjkKanaOrHangul(t)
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

    private fun isCameraOrScreenRecordName(stem: String, chars: CharSummary = summarizeChars(stem)): Boolean {
        val t = stem.trim()
        if (t.isEmpty()) return false
        if (chars.hasLetter) {
            if (CAMERA_PREFIX_RE.containsMatchIn(t)) return true
            if (SCREENRECORD_RE.containsMatchIn(t)) return true
        } else if (chars.hasCjk && t.contains("录屏")) {
            return true
        }
        if (chars.hasDigit) {
            if (LEADING_DATE_SEP_RE.containsMatchIn(t)) return true
            if (LEADING_DATE_COMPACT_RE.containsMatchIn(t)) return true
        }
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

    private fun isOnlyTechOrLangOrYear(inner: String, maxYear: Int): Boolean {
        val cleaned = stripTechAndLang(inner)
        if (cleaned.isEmpty()) return true
        val leftoverTokens = cleaned.split(BRACKET_TOKEN_SPLIT_RE).filter { it.isNotEmpty() }
        return leftoverTokens.all { tok ->
            val y = tok.toIntOrNull()
            (y != null && tok.length == 4 && y in 1900..maxYear) ||
                tok.lowercase(Locale.ROOT) in LANG_SUB_AND_NOISE_TOKENS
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
        s = UPPER_SOURCE_TAG_RE.replace(s, " ")
        s = CODEC_TAG_RE.replace(s, " ")
        s = HDR_TAG_RE.replace(s, " ")
        s = AUDIO_TAG_RE.replace(s, " ")
        s = EDITION_RE.replace(s, " ")
        s = PART_COMPACT_RE.replace(s, " ")
        s = CN_RELEASE_TAG_RE.replace(s, " ")
        val tokens = s.split(BRACKET_TOKEN_SPLIT_RE).filter { it.isNotEmpty() }
        return tokens.filter { it.lowercase(Locale.ROOT) !in LANG_SUB_AND_NOISE_TOKENS }.joinToString(" ")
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
        SEASON_EPISODE_WORD_RE.find(inner)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) {
                if (ep.episode == null) {
                    ep.season = s
                    ep.seasonExplicit = true
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[3], "")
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
        EPISODE_WORD_RE.find(inner)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) {
                if (ep.episode == null) {
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[2], "")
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

    private fun extractEpisodeAndSeason(
        text: String,
        ep: EpInfo,
        cjkSepPreMatch: Pair<String, Int>?,
    ): String {
        if (text.isEmpty()) return text
        val chars = summarizeChars(text)
        if (!chars.hasDigit && !chars.hasCjk) return text

        if (chars.hasLetter && chars.hasDigit) {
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

            // 1b. `Season 1 Episode 05`
            SEASON_EPISODE_WORD_RE.find(text)?.let { m ->
                val s = m.groupValues[1].toIntOrNull()
                val e = m.groupValues[2].toIntOrNull()
                if (s != null && e != null) {
                    ep.season = s
                    ep.seasonExplicit = true
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[3], "")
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
                    continue
                }
                if (firstStr.length <= 2 && secondStr.length in 2..3) {
                    ep.season = first
                    ep.seasonExplicit = true
                    ep.episode = second
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                    return text
                }
            }
        }

        // 3. 第X集/话/話/回/期 and optional 第X季/部
        if (chars.hasCjk) {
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
        }

        // 4. Episode 05 / EP02 / E02 / Ep.02 / EP 02
        if (ep.episode == null && chars.hasLetter && chars.hasDigit) {
            EPISODE_WORD_RE.find(text)?.let { m ->
                val e = m.groupValues[1].toIntOrNull()
                if (e != null) {
                    ep.episode = e
                    ep.episodeEnd = parseEpisodeEnd(e, m.groupValues[2], "")
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                }
            }
        }
        if (ep.episode == null && chars.hasLetter && chars.hasDigit) {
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
        if (ep.episode == null && chars.hasDigit && (chars.hasLetter || chars.hasCjk)) {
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

        // 6. Fansub style ` - 05 ` / `One Piece - 1080`
        if (ep.episode == null && chars.hasDigit &&
            (text.indexOf('-') >= 0 || text.indexOf('\u2013') >= 0 || text.indexOf('\u2014') >= 0)
        ) {
            for (m in FANSUB_DASH_EP_RE.findAll(text)) {
                val n = m.groupValues[1].toIntOrNull() ?: continue
                if (n in 1900..2099) continue
                if (text.substring(0, m.range.first).isNotBlank()) {
                    ep.episode = n
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                    break
                }
            }
        }

        // 7. CJK title + `-`/`_` + 1-3 digits (e.g. `繁花-01.mp4`, `繁花_05.mkv`)
        if (ep.episode == null && cjkSepPreMatch != null) {
            val (rawPrefix, epNum) = cjkSepPreMatch
            val cleanPrefix = normalizeDelimiters(
                removeBracketsPreservingSpaces(rawPrefix, extractBrackets(rawPrefix)),
            )
            if (cleanPrefix.isNotEmpty()) {
                val idx = text.indexOf(cleanPrefix)
                if (idx >= 0) {
                    ep.episode = epNum
                    ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, idx + cleanPrefix.length)
                }
            }
        }

        // Season modifiers (only applied when an episode was detected in outside or brackets)
        if (ep.episode != null) {
            if (chars.hasCjk) {
                CN_SEASON_RE.find(text)?.let { m ->
                    parseChineseOrArabicInt(m.groupValues[1])?.let { sVal ->
                        if (!ep.seasonExplicit) {
                            ep.season = sVal
                            ep.seasonExplicit = true
                        }
                        ep.firstMarkerIdx = minOf(ep.firstMarkerIdx, m.range.first)
                    }
                }
            }
            if (chars.hasLetter && chars.hasDigit) {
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
            }
            if (!ep.seasonExplicit && (chars.hasLetter || chars.hasCjk)) {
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
        val chars = summarizeChars(text)
        if (!chars.hasLetter && !chars.hasCjk) return false
        var found = false

        fun mark(idx: Int) {
            found = true
            tech.hasReleaseTag = true
            if (trackCutoff) {
                tech.firstReleaseTagIdx = minOf(tech.firstReleaseTagIdx, idx)
            }
        }

        if (chars.hasLetter) {
            for (m in RES_TAG_RE.findAll(text)) {
                mark(m.range.first)
                tech.hasExplicitResolution = true
                val tok = m.groupValues[1].lowercase(Locale.ROOT)
                val h = when {
                    tok.endsWith("2160p") || tok.endsWith("4k") || tok == "uhd" -> 2160
                    tok.endsWith("1080p") || tok.endsWith("1080i") -> 1080
                    tok.endsWith("720p") -> 720
                    tok == "576p" -> 576
                    tok == "480p" -> 480
                    else -> null
                }
                if (h != null && (tech.height == null || h > tech.height!!)) {
                    tech.height = h
                }
            }

            if (chars.hasDigit) {
                for (m in DIM_RES_RE.findAll(text)) {
                    val w = m.groupValues[1].toIntOrNull() ?: continue
                    val h = m.groupValues[2].toIntOrNull() ?: continue
                    if (w >= 320 && h >= 480) {
                        mark(m.range.first)
                        tech.hasExplicitResolution = true
                        if (tech.height == null || h > tech.height!!) {
                            tech.height = h
                        }
                    }
                }
            }

            for (m in SOURCE_TAG_RE.findAll(text)) {
                mark(m.range.first)
            }
            for (m in UPPER_SOURCE_TAG_RE.findAll(text)) {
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
        }

        if (chars.hasCjk) {
            for (m in CN_RELEASE_TAG_RE.findAll(text)) {
                mark(m.range.first)
            }
        }

        return found
    }

    private fun extractCompactPartFromText(text: String, tech: TechInfo) {
        if (text.isEmpty()) return
        val chars = summarizeChars(text)
        if (!chars.hasLetter || !chars.hasDigit) return
        PART_COMPACT_RE.find(text)?.let { m ->
            val p = m.groupValues[1].toIntOrNull()
            if (p != null && p > 0) {
                tech.part = p
            }
        }
    }

    private fun stripPartAndTrailingTags(text: String, tech: TechInfo): String {
        val cut = minOf(text.length, tech.firstReleaseTagIdx)
        var s = text.substring(0, cut)
        if (tech.part != null) {
            s = PART_COMPACT_RE.replace(s, " ")
        }
        return MULTI_SPACE_RE.replace(s, " ").trim()
    }

    private fun cleanTitleSegment(raw: String, stripCompactPart: Boolean = true): String {
        var s = if (stripCompactPart) PART_COMPACT_RE.replace(raw, " ") else raw
        if (s.indexOf('《') >= 0 || s.indexOf('》') >= 0) {
            s = BOOK_TITLE_MARKS_RE.replace(s, " ")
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

    /**
     * Returns true when a folder name carries a 4-digit release year (e.g. `雾港 (2025)` or
     * `G_yearfolder (2025)`), used by [LibraryScanner] to suppress non-zero-padded sibling-file
     * episode promotion inside movie-year folders.
     */
    internal fun folderHasYear(folderName: String, currentYear: Int = defaultCurrentYear()): Boolean {
        if (folderName.isBlank()) return false
        return parseFolderName(folderName, currentYear + 1).third != null
    }

    internal fun parseFolderTitleAndYear(
        folderName: String,
        currentYear: Int = defaultCurrentYear(),
    ): Triple<String, String?, Int?> {
        if (folderName.isBlank()) return Triple("", null, null)
        return parseFolderName(folderName, currentYear + 1)
    }

    internal fun titlesMatchNormalized(t1: String, alt1: String?, t2: String, alt2: String?): Boolean =
        sameNormalizedTitle(t1, alt1, t2, alt2)

    private fun parseFolderName(folderName: String, maxYear: Int): Triple<String, String?, Int?> {
        val norm = normalizeDelimiters(stripSiteNoise(TitleNormalizer.toHalfWidth(folderName).trim()))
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
        val cleaned = cleanTitleSegment(outside.substring(0, cut))
        val (t, alt) = splitBilingualTitle(cleaned)
        return Triple(t, alt, year)
    }

    private fun sameNormalizedTitle(t1: String, alt1: String?, t2: String, alt2: String?): Boolean {
        val set1 = listOfNotNull(t1, alt1).map { TitleNormalizer.normalizeForMatch(it) }.filter { it.isNotEmpty() }.toSet()
        val set2 = listOfNotNull(t2, alt2).map { TitleNormalizer.normalizeForMatch(it) }.filter { it.isNotEmpty() }.toSet()
        return set1.any { it in set2 }
    }

    private fun hasTitleChar(text: String): Boolean {
        for (c in text) {
            if (TitleNormalizer.isCjkIdeograph(c) || TitleNormalizer.isKanaOrHangul(c) || c in 'A'..'Z' || c in 'a'..'z') {
                return true
            }
        }
        return false
    }

    /**
     * Spec Rule 9: a title "looks like a title" when it contains CJK / Japanese Kana / Korean Hangul
     * OR at least two Latin words.
     */
    fun isTitleLike(title: String): Boolean {
        if (title.isBlank()) return false
        if (TitleNormalizer.containsCjkKanaOrHangul(title)) return true
        var wordCount = 0
        for (ignored in LATIN_WORD_RE.findAll(title)) {
            wordCount++
            if (wordCount >= 2) return true
        }
        return false
    }
}
