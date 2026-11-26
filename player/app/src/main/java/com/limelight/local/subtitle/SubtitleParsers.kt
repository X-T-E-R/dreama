package com.limelight.local.subtitle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin subtitle parsers (SRT, WebVTT, ASS/SSA with safe downgrade, and plugin JSON)
 * plus an O(log N) [SubtitleTimelineIndex] and sidecar path helper.
 *
 * Hard invariants:
 * - Enforces [MAX_SUBTITLE_BYTES] (10 MB) and [MAX_CUE_COUNT] (25,000) to prevent OOM.
 * - Auto-detects UTF-8 / UTF-16 BOM and falls back cleanly to GB18030 for legacy Chinese files.
 * - ASS/SSA preserves text, `\N`/`\n` line breaks, bold/italic, and basic colors while safely
 *   ignoring complex positioning/animation/clip/karaoke tags and skipping `\p1` vector drawings.
 */
object SubtitleParsers {
    const val MAX_SUBTITLE_BYTES = 10 * 1024 * 1024
    const val MAX_CUE_COUNT = 25_000

    private val SRT_TIME_RE = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""",
    )
    private val VTT_TIME_RE = Regex(
        """(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})""",
    )
    private val ASS_TIME_RE = Regex("""(\d{1,2}):(\d{2}):(\d{2})[.:](\d{1,3})""")
    private val FONT_COLOR_RE = Regex("""color\s*=\s*["']?#?([0-9a-fA-F]{6})["']?""", RegexOption.IGNORE_CASE)

    // Pure-Kotlin strictly-disjoint character frequency sets used by detectCharset() (T7):
    // - CJK_SHARED_COMMON: identical in Simplified & Traditional (equal weight for both GB18030 & Big5)
    // - CJK_SIMP_ONLY: strictly Simplified-only forms not encodable in Big5 (never penalizes Big5 on shared chars)
    // - CJK_TRAD_ONLY: strictly Traditional-only forms distinct from Simplified
    private val CJK_COMMON_PUNCT: Set<Char> = setOf(
        '，', '。', '！', '？', '；', '：', '、', '（', '）', '《', '》', '「', '」', '『', '』',
        '“', '”', '—', '…', '·', '【', '】',
    )
    private val CJK_SHARED_COMMON: Set<Char> = (
        "的一是在不了有人大中上我他她你那去都到就也和要可出好天年下子生能多自小面心想看做知如前以成家方手目水火山月日明高老新正非真很太再已把被向比跟但而或因所果只什么道今昨候地西事情世界音字幕影故始物怎己里回起得忘相信希望感化理解助保定星船后体云听离斗机器准与于并么气"
    ).toSet()
    private val CJK_SIMP_ONLY: Set<Char> = (
        "这为们说时来会对发个国过还进没关动头点经电开见问觉样无实话应请谢欢爱学车门马长张东风书写画乐让给从着连运远边选达谁读认记讲许论设试该语误课调谈难虽现视频弹观剧节场战飞舰际历纪专终决继结释择帮护简编检将当则却吗"
    ).toSet()
    private val CJK_TRAD_ONLY: Set<Char> = (
        "這為們說時來會對裡發後個國過還進沒關動頭點經電開見問覺體樣無實話應請謝歡愛學車門馬長張東風雲書聽寫畫樂讓給從著連運遠邊選達誰讀認記講許論設試該語誤課調談離難雖現視頻彈觀劇節場戰鬥機飛艦際歷紀專終決準繼結釋擇幫護繁編偵與於將當並則卻麼嗎囉氣"
    ).toSet()

    /**
     * Detects subtitle text encoding (pure Kotlin, JVM-testable — S6 / T7):
     * 1. Explicit UTF-8 / UTF-16LE / UTF-16BE BOM.
     * 2. BOM-less UTF-16LE / UTF-16BE via even/odd null-byte distribution on ASCII timestamps/tags.
     * 3. UTF-8 byte validation tolerating a small invalid ratio (<= 2% vs valid multi-byte UTF-8
     *    sequences, or <= 2 stray bytes with >= 8 valid multi-byte chars) so one corrupt byte never
     *    sends a UTF-8 file to GB18030.
     * 4. Pure-Kotlin Big5 vs GB18030/GBK scoring heuristic using strictly disjoint frequency sets.
     */
    @JvmStatic
    fun detectCharset(bytes: ByteArray): Charset {
        if (bytes.isEmpty()) return StandardCharsets.UTF_8
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return StandardCharsets.UTF_8
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return StandardCharsets.UTF_16LE
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return StandardCharsets.UTF_16BE
        }

        // Check BOM-less UTF-16LE / UTF-16BE BEFORE UTF-8 because NUL (0x00) is valid UTF-8.
        detectBomlessUtf16(bytes)?.let { return it }

        // T7: Tolerant UTF-8 scan (pure UTF-8 OR valid UTF-8 with a tiny fraction of stray bad bytes)
        val (validMultiSeqs, invalidUtf8Bytes) = analyzeUtf8(bytes)
        if (invalidUtf8Bytes == 0) return StandardCharsets.UTF_8
        if (validMultiSeqs > 0 && (
                invalidUtf8Bytes * 50 <= validMultiSeqs ||
                    (invalidUtf8Bytes <= 2 && validMultiSeqs >= 8 && invalidUtf8Bytes * 8 <= validMultiSeqs)
                )
        ) {
            return StandardCharsets.UTF_8
        }

        return detectLegacyCjkCharset(bytes)
    }

    /** Scans up to 32 KB counting valid multi-byte UTF-8 sequences and invalid bytes (T7). */
    private fun analyzeUtf8(bytes: ByteArray): Pair<Int, Int> {
        val limit = minOf(bytes.size, 32768)
        var i = 0
        var validMulti = 0
        var invalid = 0
        while (i < limit) {
            val b0 = bytes[i].toInt() and 0xFF
            when {
                b0 <= 0x7F -> {
                    i++
                }
                b0 in 0xC2..0xDF -> {
                    if (i + 1 >= limit) {
                        if (limit < bytes.size) break // truncated by 32KB sample boundary
                        invalid++
                        break
                    }
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    if ((b1 and 0xC0) == 0x80) {
                        validMulti++
                        i += 2
                    } else {
                        invalid++
                        i++
                    }
                }
                b0 in 0xE0..0xEF -> {
                    if (i + 2 >= limit) {
                        if (limit < bytes.size) break
                        invalid++
                        break
                    }
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val valid3 = ((b1 and 0xC0) == 0x80 && (b2 and 0xC0) == 0x80) &&
                        !(b0 == 0xE0 && b1 < 0xA0) && // overlong
                        !(b0 == 0xED && b1 >= 0xA0)   // UTF-16 surrogate half
                    if (valid3) {
                        validMulti++
                        i += 3
                    } else {
                        invalid++
                        i++
                    }
                }
                b0 in 0xF0..0xF4 -> {
                    if (i + 3 >= limit) {
                        if (limit < bytes.size) break
                        invalid++
                        break
                    }
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val b3 = bytes[i + 3].toInt() and 0xFF
                    val valid4 = ((b1 and 0xC0) == 0x80 && (b2 and 0xC0) == 0x80 && (b3 and 0xC0) == 0x80) &&
                        !(b0 == 0xF0 && b1 < 0x90) && // overlong
                        !(b0 == 0xF4 && b1 > 0x8F)    // > U+10FFFF
                    if (valid4) {
                        validMulti++
                        i += 4
                    } else {
                        invalid++
                        i++
                    }
                }
                else -> {
                    invalid++
                    i++
                }
            }
        }
        return validMulti to invalid
    }

    private fun detectBomlessUtf16(bytes: ByteArray): Charset? {
        val sampleLen = minOf(bytes.size, 8192) and 1.inv()
        val pairs = sampleLen / 2
        if (pairs < 2) return null

        var evenZeros = 0
        var oddZeros = 0
        var leAsciiPairs = 0
        var beAsciiPairs = 0
        var i = 0
        while (i < sampleLen) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b0 == 0) {
                evenZeros++
                if (b1 == 0x09 || b1 == 0x0A || b1 == 0x0D || b1 in 0x20..0x7E) {
                    beAsciiPairs++
                }
            }
            if (b1 == 0) {
                oddZeros++
                if (b0 == 0x09 || b0 == 0x0A || b0 == 0x0D || b0 in 0x20..0x7E) {
                    leAsciiPairs++
                }
            }
            i += 2
        }

        val isLe = (oddZeros >= 4 && oddZeros >= evenZeros * 4 && leAsciiPairs * 2 >= oddZeros) ||
            (bytes.size % 2 == 0 && oddZeros >= 2 && evenZeros == 0 && leAsciiPairs == oddZeros && oddZeros * 4 >= pairs)
        if (isLe) return StandardCharsets.UTF_16LE

        val isBe = (evenZeros >= 4 && evenZeros >= oddZeros * 4 && beAsciiPairs * 2 >= evenZeros) ||
            (bytes.size % 2 == 0 && evenZeros >= 2 && oddZeros == 0 && beAsciiPairs == evenZeros && evenZeros * 4 >= pairs)
        if (isBe) return StandardCharsets.UTF_16BE

        return null
    }

    private fun detectLegacyCjkCharset(bytes: ByteArray): Charset {
        val gb = runCatching { Charset.forName("GB18030") }
            .recoverCatching { Charset.forName("GBK") }
            .getOrDefault(StandardCharsets.UTF_8)
        val big5 = runCatching { Charset.forName("Big5") }
            .recoverCatching { Charset.forName("Big5-HKSCS") }
            .recoverCatching { Charset.forName("MS950") }
            .getOrNull() ?: return gb

        val sampleLen = minOf(bytes.size, 32768)
        val gbText = String(bytes, 0, sampleLen, gb)
        val big5Text = String(bytes, 0, sampleLen, big5)
        val gbScore = scoreCjkDecoding(gbText, isBig5 = false)
        val big5Score = scoreCjkDecoding(big5Text, isBig5 = true)
        return if (big5Score > gbScore) big5 else gb
    }

    private fun scoreCjkDecoding(text: String, isBig5: Boolean): Int {
        var score = 0
        for (ch in text) {
            val code = ch.code
            when {
                ch == '\uFFFD' -> score -= 30
                code < 0x20 -> {
                    if (ch != '\n' && ch != '\r' && ch != '\t') score -= 20
                }
                code in 0x7F..0x9F -> score -= 20
                code < 0x7F -> Unit // ASCII neutral
                ch in CJK_COMMON_PUNCT -> score += 8
                ch in CJK_SHARED_COMMON -> score += 5
                ch in CJK_SIMP_ONLY -> score += if (isBig5) 0 else 7
                ch in CJK_TRAD_ONLY -> score += if (isBig5) 7 else 1
                code in 0x4E00..0x9FFF -> score += 1
                code in 0xE000..0xF8FF -> score -= 15 // Private Use Area
                code in 0x00A0..0x024F || code in 0x0370..0x04FF ||
                    code in 0x2100..0x27FF || code in 0x2E80..0x2FFF ||
                    code in 0x3100..0x312F || code in 0x3200..0x33FF ||
                    code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF -> score -= 8
            }
        }
        return score
    }

    /** Decodes raw subtitle bytes supporting UTF-8/UTF-16 BOM, BOM-less UTF-16LE/BE, UTF-8, GB18030, and Big5. */
    @JvmStatic
    fun decodeBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        }
        val charset = detectCharset(bytes)
        return String(bytes, charset)
    }

    /** Parses raw subtitle bytes using format/filename hints plus content sniffing. */
    @JvmStatic
    fun parse(
        bytes: ByteArray,
        formatHint: String? = null,
        fileNameHint: String? = null,
    ): List<SubtitleCue> {
        if (bytes.isEmpty() || bytes.size > MAX_SUBTITLE_BYTES) {
            throw IllegalArgumentException("Subtitle payload empty or exceeds size limit")
        }
        val text = decodeBytes(bytes)
        return parseText(text, formatHint, fileNameHint)
    }

    private val JSON_PARSER = Json { ignoreUnknownKeys = true }

    @JvmStatic
    fun parseText(
        text: String,
        formatHint: String? = null,
        fileNameHint: String? = null,
    ): List<SubtitleCue> {
        val hint = (formatHint ?: "").trim().lowercase(Locale.US)
        val ext = fileNameHint?.substringBefore('?')?.substringAfterLast('.', "")
            ?.trim()?.lowercase(Locale.US).orEmpty()
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.isEmpty()) return emptyList()

        // Explicit format/extension hints take precedence before content sniffing so ASS files
        // starting with "[Script Info]" are NEVER misclassified as JSON arrays!
        return when {
            hint == "ass" || hint == "ssa" || ext == "ass" || ext == "ssa" -> parseAss(trimmed)
            hint == "vtt" || ext == "vtt" -> parseVtt(trimmed)
            hint == "srt" || ext == "srt" -> parseSrt(trimmed)
            hint == "json" || ext == "json" -> parsePluginJson(trimmed)
            trimmed.startsWith("[Script Info]", ignoreCase = true)
                || trimmed.contains("\nDialogue:", ignoreCase = true)
                || trimmed.startsWith("Dialogue:", ignoreCase = true) -> parseAss(trimmed)
            trimmed.startsWith("WEBVTT", ignoreCase = true) -> parseVtt(trimmed)
            trimmed.startsWith("{") || trimmed.startsWith("[") -> parsePluginJson(trimmed)
            else -> parseSrt(trimmed)
        }
    }

    /** Parses SubRip (`.srt`) cues with basic `<b>`, `<i>`, and `<font color="#RRGGBB">` tags. */
    @JvmStatic
    fun parseSrt(text: String): List<SubtitleCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\n\\s*\n"))
        val cues = ArrayList<SubtitleCue>(minOf(blocks.size, 256))
        for (block in blocks) {
            if (cues.size >= MAX_CUE_COUNT) break
            val rawLines = block.split('\n')
            var timeLineIdx = -1
            var match: MatchResult? = null
            for (i in rawLines.indices) {
                val m = SRT_TIME_RE.find(rawLines[i])
                if (m != null) {
                    timeLineIdx = i
                    match = m
                    break
                }
            }
            if (timeLineIdx < 0 || match == null) continue
            val startMs = toMs(match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4])
            val endMs = toMs(match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8])
            if (endMs <= startMs) continue
            val payloadLines = rawLines.subList(timeLineIdx + 1, rawLines.size)
            val styled = parseMarkupLines(payloadLines)
            if (styled.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, endMs, SubtitleTextLayout.layoutLines(styled)))
            }
        }
        return cues
    }

    /** Parses WebVTT (`.vtt`) cues skipping `NOTE`/`STYLE`/`REGION` blocks and cue settings. */
    @JvmStatic
    fun parseVtt(text: String): List<SubtitleCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\n\\s*\n"))
        val cues = ArrayList<SubtitleCue>(minOf(blocks.size, 256))
        for (block in blocks) {
            if (cues.size >= MAX_CUE_COUNT) break
            val trimmed = block.trim()
            if (trimmed.isEmpty()
                || trimmed.startsWith("WEBVTT", ignoreCase = true)
                || trimmed.startsWith("NOTE", ignoreCase = true)
                || trimmed.startsWith("STYLE", ignoreCase = true)
                || trimmed.startsWith("REGION", ignoreCase = true)
            ) {
                continue
            }
            val rawLines = trimmed.split('\n')
            var timeLineIdx = -1
            var match: MatchResult? = null
            for (i in rawLines.indices) {
                val m = VTT_TIME_RE.find(rawLines[i])
                if (m != null) {
                    timeLineIdx = i
                    match = m
                    break
                }
            }
            if (timeLineIdx < 0 || match == null) continue
            val startMs = toMs(
                match.groupValues[1].ifEmpty { "0" },
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4],
            )
            val endMs = toMs(
                match.groupValues[5].ifEmpty { "0" },
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8],
            )
            if (endMs <= startMs) continue
            val settingsSuffix = rawLines[timeLineIdx].substring(match.range.last + 1)
            val vttTopAligned = parseVttLineIsTop(settingsSuffix)
            val payloadLines = rawLines.subList(timeLineIdx + 1, rawLines.size)
            val styled = parseMarkupLines(payloadLines)
            if (styled.isNotEmpty()) {
                cues.add(
                    SubtitleCue(
                        startMs = startMs,
                        endMs = endMs,
                        lines = SubtitleTextLayout.layoutLines(styled),
                        category = if (vttTopAligned) SubtitleCueCategory.TOP else SubtitleCueCategory.DIALOGUE,
                        authoredTopAligned = vttTopAligned,
                    ),
                )
            }
        }
        return cues
    }

    private data class AssStyleDef(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val colorRgb: Int? = null,
        val topAligned: Boolean = false,
    )

    private data class ParsedAssText(
        val lines: List<StyledSubtitleLine>,
        val hasPos: Boolean,
        val hasMoveOrOrg: Boolean,
        val isTopAlign: Boolean,
        val hasTypesetMarkers: Boolean,
        val hasKaraoke: Boolean,
        val hasFad: Boolean,
    )

    private data class RawAssEvent(
        val startMs: Long,
        val endMs: Long,
        val styleName: String,
        val parsed: ParsedAssText,
    )

    /**
     * Parses ASS / SSA subtitles with graceful G3 downgrade & two-pass cue tagging (N2):
     * - Keeps bottom-band dialogue (`DIALOGUE`), top-aligned dialogue (`TOP` — e.g. `{\an8}` when
     *   burned-in text covers bottom, Netflix ASS, bilingual top tracks — rendered in the normal
     *   subtitle band), and dominant-style speaker placement (`POSITIONED`, ranked below dialogue).
     * - Tags & drops true typeset signs (`SIGN`): `\move`/`\org`, `\p1+` vector drawings, scrolling
     *   credit effects (`Banner`/`Scroll up`/`Scroll down`), positioned cues accompanied by
     *   typesetting markers (`\fs`, `\fn`, `\frz`, `\clip`, `\t`, `\blur`, `\bord`, `\fad` on long
     *   lines) or non-dominant styles, and karaoke FX before applying [MAX_CUE_COUNT] so heavy
     *   karaoke/typesetting never truncates late dialogue.
     */
    @JvmStatic
    fun parseAss(text: String): List<SubtitleCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val styles = HashMap<String, AssStyleDef>()
        val rawEvents = ArrayList<RawAssEvent>()
        val rawFilteredLimit = MAX_CUE_COUNT * 6

        var section = ""
        var styleNameIdx = 0
        var styleColorIdx = -1
        var styleBoldIdx = -1
        var styleItalicIdx = -1
        var styleAlignIdx = -1

        var evStartIdx = 1
        var evEndIdx = 2
        var evStyleIdx = 3
        var evEffectIdx = 8
        var evTextIdx = 9
        var evFieldCount = 10

        for (rawLine in normalized.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.lowercase(Locale.US)
                continue
            }
            if (section == "[v4+ styles]" || section == "[v4 styles]") {
                val isV4Plus = section == "[v4+ styles]"
                if (line.startsWith("Format:", ignoreCase = true)) {
                    val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.US) }
                    styleNameIdx = cols.indexOf("name").coerceAtLeast(0)
                    styleColorIdx = cols.indexOf("primarycolour")
                    styleBoldIdx = cols.indexOf("bold")
                    styleItalicIdx = cols.indexOf("italic")
                    styleAlignIdx = cols.indexOf("alignment")
                } else if (line.startsWith("Style:", ignoreCase = true)) {
                    val vals = line.substringAfter(':').split(',').map { it.trim() }
                    val name = vals.getOrNull(styleNameIdx)?.lowercase(Locale.US) ?: continue
                    val boldVal = vals.getOrNull(styleBoldIdx)?.toIntOrNull() ?: 0
                    val italicVal = vals.getOrNull(styleItalicIdx)?.toIntOrNull() ?: 0
                    val colorRgb = vals.getOrNull(styleColorIdx)?.let(::parseAssBgrColor)
                    val alignVal = vals.getOrNull(styleAlignIdx)?.toIntOrNull()
                    val isTop = if (alignVal == null) {
                        false
                    } else if (isV4Plus) {
                        alignVal in 7..9
                    } else {
                        alignVal in 5..7
                    }
                    styles[name] = AssStyleDef(
                        bold = boldVal != 0,
                        italic = italicVal != 0,
                        colorRgb = colorRgb,
                        topAligned = isTop,
                    )
                }
            } else if (section == "[events]" || section.isEmpty()) {
                if (line.startsWith("Format:", ignoreCase = true)) {
                    val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.US) }
                    evFieldCount = cols.size
                    evStartIdx = cols.indexOf("start").takeIf { it >= 0 } ?: 1
                    evEndIdx = cols.indexOf("end").takeIf { it >= 0 } ?: 2
                    evStyleIdx = cols.indexOf("style").takeIf { it >= 0 } ?: 3
                    evEffectIdx = cols.indexOf("effect")
                    evTextIdx = cols.indexOf("text").takeIf { it >= 0 } ?: (cols.size - 1)
                } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                    val payload = line.substringAfter(':').trimStart()
                    val parts = splitAssDialogue(payload, evFieldCount)
                    if (parts.size <= maxOf(evStartIdx, evEndIdx, evTextIdx)) continue
                    val effect = if (evEffectIdx >= 0) parts.getOrNull(evEffectIdx)?.trim()?.lowercase(Locale.US).orEmpty() else ""
                    if (effect.startsWith("banner") || effect.startsWith("scroll up") || effect.startsWith("scroll down")) {
                        continue
                    }
                    val startMs = parseAssTimeMs(parts[evStartIdx]) ?: continue
                    val endMs = parseAssTimeMs(parts[evEndIdx]) ?: continue
                    if (endMs <= startMs) continue
                    val styleName = parts.getOrNull(evStyleIdx)?.trim()?.lowercase(Locale.US).orEmpty()
                    val baseStyle = styles[styleName] ?: AssStyleDef()
                    val parsed = parseAssDialogueText(parts[evTextIdx], baseStyle)
                    if (parsed.lines.isEmpty()) continue
                    // Drop unconditional signs/moving FX immediately so 30k karaoke/typeset lines
                    // never push late dialogue past rawFilteredLimit!
                    val longFad = parsed.hasFad && (endMs - startMs) >= LONG_SIGN_FAD_MS
                    if (parsed.hasMoveOrOrg || longFad || (parsed.hasPos && (parsed.hasTypesetMarkers || parsed.hasKaraoke))) {
                        continue
                    }
                    if (rawEvents.size < rawFilteredLimit) {
                        rawEvents.add(RawAssEvent(startMs, endMs, styleName, parsed))
                    }
                }
            }
        }

        if (rawEvents.isEmpty()) return emptyList()

        // Pass 2: identify dominant dialogue style(s) by plain-dialogue event count & duration.
        // Separate non-top plain dialogue counts from all plain counts so a minor top-only
        // Signs/Notes style (whose plain {\an8} lines are classified as SIGN below) cannot
        // promote itself into dominantStyles and keep its \pos signs.
        val plainCount = HashMap<String, Int>()
        val nonTopPlainCount = HashMap<String, Int>()
        val nonTopPlainDur = HashMap<String, Long>()
        for (ev in rawEvents) {
            val p = ev.parsed
            val longFad = p.hasFad && (ev.endMs - ev.startMs) >= LONG_SIGN_FAD_MS
            if (!p.hasPos && !p.hasTypesetMarkers && !p.hasKaraoke && !longFad) {
                plainCount[ev.styleName] = (plainCount[ev.styleName] ?: 0) + 1
                if (!p.isTopAlign) {
                    nonTopPlainCount[ev.styleName] = (nonTopPlainCount[ev.styleName] ?: 0) + 1
                    nonTopPlainDur[ev.styleName] = (nonTopPlainDur[ev.styleName] ?: 0L) + (ev.endMs - ev.startMs)
                }
            }
        }
        val maxPlainCount = plainCount.values.maxOrNull() ?: 0
        val maxNonTopCount = nonTopPlainCount.values.maxOrNull() ?: 0
        val maxNonTopDur = nonTopPlainDur.values.maxOrNull() ?: 0L
        val dominantStyles = HashSet<String>()
        if (maxPlainCount > 0) {
            for ((style, cnt) in plainCount) {
                val isTopPeer = cnt * 2 >= maxPlainCount
                val nonTopCnt = nonTopPlainCount[style] ?: 0
                val nonTopDur = nonTopPlainDur[style] ?: 0L
                val meetsNonTopFloor = maxNonTopCount > 0 &&
                    (nonTopCnt * 100 >= maxNonTopCount * 15 || nonTopDur * 100L >= maxNonTopDur * 15L)
                if (isTopPeer || meetsNonTopFloor) {
                    dominantStyles.add(style)
                }
            }
        }

        val cues = ArrayList<SubtitleCue>(minOf(rawEvents.size, MAX_CUE_COUNT))
        for (ev in rawEvents) {
            val p = ev.parsed
            val isDominant = dominantStyles.isEmpty() || ev.styleName in dominantStyles
            // F1: non-dominant top-aligned styles (e.g. fansub Signs/Notes/Credits with plain {\an8})
            // are classified as SIGN unless the style is a near-peer of the dominant style (>= 50%
            // of its plain-event count), keeping bilingual top dialogue tracks intact.
            val isTopPeerStyle = maxPlainCount == 0 || (plainCount[ev.styleName] ?: 0) * 2 >= maxPlainCount
            val longFad = p.hasFad && (ev.endMs - ev.startMs) >= LONG_SIGN_FAD_MS
            val hasSignMarker = p.hasTypesetMarkers || longFad
            val category = when {
                longFad -> SubtitleCueCategory.SIGN
                p.hasPos && (hasSignMarker || p.hasKaraoke || !isDominant) -> SubtitleCueCategory.SIGN
                p.hasKaraoke && (hasSignMarker || !isDominant) -> SubtitleCueCategory.SIGN
                p.hasPos -> SubtitleCueCategory.POSITIONED
                // Keep non-dominant top-aligned readable notes/signs as TOP_NOTE so BELOW mode
                // normalizes dialogue + top signs/notes together into the below panel (max 3 lines),
                // while INSIDE mode omits TOP_NOTE to preserve legacy F1 filtering.
                p.isTopAlign && !(isDominant || isTopPeerStyle) ->
                    if (hasSignMarker) SubtitleCueCategory.SIGN else SubtitleCueCategory.TOP_NOTE
                p.isTopAlign -> SubtitleCueCategory.TOP
                else -> SubtitleCueCategory.DIALOGUE
            }
            if (category == SubtitleCueCategory.SIGN) continue
            cues.add(
                SubtitleCue(
                    startMs = ev.startMs,
                    endMs = ev.endMs,
                    lines = SubtitleTextLayout.layoutLines(p.lines),
                    category = category,
                    authoredTopAligned = p.isTopAlign,
                ),
            )
        }
        if (cues.size <= MAX_CUE_COUNT) {
            return cues
        }
        // Apply 25k cap AFTER filtering, prioritizing dialogue over top/positioned cues
        return cues.sortedWith(
            compareBy<SubtitleCue> { it.category.priority }
                .thenBy { it.startMs }
                .thenBy { it.endMs },
        ).take(MAX_CUE_COUNT)
    }

    /** Parses plugin JSON subtitle payloads (`{"body":[...]}` / `{"cues":[...]}` / array). */
    @JvmStatic
    fun parsePluginJson(text: String): List<SubtitleCue> {
        val root = try {
            JSON_PARSER.parseToJsonElement(text)
        } catch (_: Exception) {
            throw IllegalArgumentException("Malformed JSON subtitle payload")
        }
        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["body"] as? JsonArray) ?: (root["cues"] as? JsonArray) ?: return emptyList()
            else -> throw IllegalArgumentException("Malformed JSON subtitle payload")
        }
        val cues = ArrayList<SubtitleCue>(minOf(array.size, 256))
        for (i in array.indices) {
            if (cues.size >= MAX_CUE_COUNT) break
            val item = array[i] as? JsonObject ?: continue
            val content = (item["content"] as? JsonPrimitive)?.content
                ?: (item["text"] as? JsonPrimitive)?.content
                ?: continue
            if (content.isBlank()) continue
            val startMs = (item["startMs"] as? JsonPrimitive)?.longOrNull
                ?: ((item["from"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }?.times(1000.0)?.toLong())
                ?: continue
            val endMs = (item["endMs"] as? JsonPrimitive)?.longOrNull
                ?: ((item["to"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }?.times(1000.0)?.toLong())
                ?: continue
            val clampedStart = startMs.coerceAtLeast(0L)
            if (endMs <= clampedStart) continue
            val lines = content.replace("\r\n", "\n").replace('\r', '\n').split('\n')
                .mapNotNull { ln ->
                    val clean = SubtitleTextLayout.sanitizeInline(ln).trim()
                    if (clean.isEmpty()) null else StyledSubtitleLine(listOf(StyledTextSpan(clean)))
                }
            if (lines.isNotEmpty()) {
                cues.add(SubtitleCue(clampedStart, endMs, SubtitleTextLayout.layoutLines(lines)))
            }
        }
        return cues
    }

    /** Derives candidate sibling subtitle URLs (`basename.srt`, `.ass`, `.ssa`, `.vtt`) preserving query params. */
    @JvmStatic
    fun sidecarCandidateUrlsFor(videoUrl: String?): List<Pair<String, String>> {
        if (videoUrl.isNullOrBlank()) return emptyList()
        val qIdx = videoUrl.indexOf('?')
        val pathPart = if (qIdx >= 0) videoUrl.substring(0, qIdx) else videoUrl
        val queryPart = if (qIdx >= 0) videoUrl.substring(qIdx) else ""
        val slash = pathPart.lastIndexOf('/')
        val dot = pathPart.lastIndexOf('.')
        if (dot <= slash || dot <= 0) return emptyList()
        val ext = pathPart.substring(dot + 1).lowercase(Locale.US)
        if (ext == "srt" || ext == "ass" || ext == "ssa" || ext == "vtt") return emptyList()
        val stem = pathPart.substring(0, dot)
        return listOf(
            "srt" to "$stem.srt$queryPart",
            "ass" to "$stem.ass$queryPart",
            "ssa" to "$stem.ssa$queryPart",
            "vtt" to "$stem.vtt$queryPart",
        )
    }

    // ---- Internal parsing helpers ----

    private fun toMs(h: String, m: String, s: String, msStr: String): Long {
        val hh = h.toLongOrNull() ?: 0L
        val mm = m.toLongOrNull() ?: 0L
        val ss = s.toLongOrNull() ?: 0L
        val ms = when (msStr.length) {
            1 -> (msStr.toLongOrNull() ?: 0L) * 100L
            2 -> (msStr.toLongOrNull() ?: 0L) * 10L
            else -> (msStr.take(3).toLongOrNull() ?: 0L)
        }
        return ((hh * 60L + mm) * 60L + ss) * 1000L + ms
    }

    private fun parseAssTimeMs(raw: String): Long? {
        val m = ASS_TIME_RE.find(raw.trim()) ?: return null
        val hh = m.groupValues[1].toLongOrNull() ?: return null
        val mm = m.groupValues[2].toLongOrNull() ?: return null
        val ss = m.groupValues[3].toLongOrNull() ?: return null
        val frac = m.groupValues[4]
        val ms = when (frac.length) {
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> (frac.take(3).toLongOrNull() ?: 0L)
        }
        return ((hh * 60L + mm) * 60L + ss) * 1000L + ms
    }

    private fun splitAssDialogue(payload: String, fieldCount: Int): List<String> {
        val limit = fieldCount.coerceAtLeast(10)
        val out = ArrayList<String>(limit)
        var start = 0
        for (i in 0 until limit - 1) {
            val comma = payload.indexOf(',', start)
            if (comma < 0) break
            out.add(payload.substring(start, comma))
            start = comma + 1
        }
        out.add(payload.substring(start))
        return out
    }

    /** Parses ASS `&HBBGGRR&` or `&HAABBGGRR` into `0x00RRGGBB` (returns null for white/invalid). */
    internal fun parseAssBgrColor(raw: String): Int? {
        val clean = raw.trim().removePrefix("&H").removePrefix("&h").removeSuffix("&")
        if (clean.length < 6) return null
        val hex = clean.takeLast(6)
        val bgr = hex.toIntOrNull(16) ?: return null
        val b = (bgr ushr 16) and 0xFF
        val g = (bgr ushr 8) and 0xFF
        val r = bgr and 0xFF
        val rgb = (r shl 16) or (g shl 8) or b
        return if (rgb == 0xFFFFFF) null else rgb
    }

    private const val LONG_SIGN_FAD_MS = 8_000L

    private fun parseAssDialogueText(rawText: String, baseStyle: AssStyleDef): ParsedAssText {
        val lines = ArrayList<StyledSubtitleLine>()
        var curSpans = ArrayList<StyledTextSpan>()
        val buf = StringBuilder()

        var bold = baseStyle.bold
        var italic = baseStyle.italic
        var colorRgb = baseStyle.colorRgb
        var drawingMode = false
        var explicitBottomAlign = false
        var explicitTopAlign = false
        var hasPos = false
        var hasMoveOrOrg = false
        var hasTypesetMarkers = false
        var hasKaraoke = false
        var hasFad = false

        fun flushBuf() {
            if (buf.isNotEmpty()) {
                val txt = SubtitleTextLayout.sanitizeInline(buf.toString())
                if (txt.isNotEmpty() && !drawingMode) {
                    curSpans.add(StyledTextSpan(txt, bold, italic, colorRgb))
                }
                buf.setLength(0)
            }
        }

        fun finishLine() {
            flushBuf()
            if (curSpans.isNotEmpty()) {
                lines.add(StyledSubtitleLine(curSpans))
                curSpans = ArrayList()
            }
        }

        var i = 0
        val n = rawText.length
        while (i < n) {
            val ch = rawText[i]
            if (ch == '{') {
                val close = rawText.indexOf('}', i + 1)
                if (close < 0) {
                    // Unclosed override block: ignore safely without crashing or leaking raw tag
                    break
                }
                flushBuf()
                val tagBlock = rawText.substring(i + 1, close)
                // Parse backslash override tokens inside { ... } (strip nested \t(...) safely)
                var j = 0
                while (j < tagBlock.length) {
                    val slash = tagBlock.indexOf('\\', j)
                    if (slash < 0) break
                    var end = slash + 1
                    var parenDepth = 0
                    while (end < tagBlock.length) {
                        val c = tagBlock[end]
                        if (c == '(') parenDepth++
                        else if (c == ')' && parenDepth > 0) parenDepth--
                        else if (c == '\\' && parenDepth == 0) break
                        end++
                    }
                    val token = tagBlock.substring(slash + 1, end).trim()
                    val lowerToken = token.lowercase(Locale.US)
                    when {
                        // N2: Tag positioning, alignment, and typesetting markers without discarding real dialogue
                        lowerToken.startsWith("pos(") -> hasPos = true
                        lowerToken.startsWith("move(") || lowerToken.startsWith("org(") -> {
                            hasMoveOrOrg = true
                            hasTypesetMarkers = true
                        }
                        lowerToken.startsWith("an") && lowerToken.length >= 3 && lowerToken[2].isDigit() -> {
                            val an = lowerToken.substring(2).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            if (an in 7..9) explicitTopAlign = true
                            else if (an in 1..3) explicitBottomAlign = true
                        }
                        lowerToken.startsWith("a") && lowerToken.length >= 2 && lowerToken[1].isDigit() -> {
                            val a = lowerToken.substring(1).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            if (a in 5..7) explicitTopAlign = true
                            else if (a in 1..3) explicitBottomAlign = true
                        }
                        lowerToken.startsWith("fad(") || lowerToken.startsWith("fade(") -> hasFad = true
                        (lowerToken.startsWith("kf") && lowerToken.length >= 3 && lowerToken[2].isDigit()) ||
                            (lowerToken.startsWith("ko") && lowerToken.length >= 3 && lowerToken[2].isDigit()) ||
                            (lowerToken.startsWith("k") && lowerToken.length >= 2 && lowerToken[1].isDigit()) -> {
                            hasKaraoke = true
                        }
                        (lowerToken.startsWith("fs") && lowerToken.length >= 3 && (lowerToken[2].isDigit() || lowerToken[2] == '.')) ||
                            (lowerToken.startsWith("fn") && lowerToken.length >= 3) ||
                            lowerToken.startsWith("frz") || lowerToken.startsWith("frx") || lowerToken.startsWith("fry") ||
                            lowerToken.startsWith("fscx") || lowerToken.startsWith("fscy") ||
                            lowerToken.startsWith("clip(") || lowerToken.startsWith("iclip(") ||
                            lowerToken.startsWith("t(") ||
                            lowerToken.startsWith("blur") ||
                            lowerToken.startsWith("bord") || lowerToken.startsWith("xbord") || lowerToken.startsWith("ybord") -> {
                            hasTypesetMarkers = true
                        }
                        token.startsWith("p", ignoreCase = false) && token.length >= 2 && token[1].isDigit() -> {
                            val level = token.substring(1).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            drawingMode = level > 0
                            if (level > 0) hasTypesetMarkers = true
                        }
                        token == "r" || token.startsWith("r") && token.length > 1 && !token[1].isLowerCase() -> {
                            bold = baseStyle.bold
                            italic = baseStyle.italic
                            colorRgb = baseStyle.colorRgb
                        }
                        token.startsWith("b") && token.length >= 2 && token[1].isDigit() -> {
                            val v = token.substring(1).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            bold = v == 1 || v >= 600
                        }
                        token.startsWith("i") && token.length >= 2 && token[1].isDigit() -> {
                            val v = token.substring(1).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            italic = v != 0
                        }
                        token.startsWith("1c&H", ignoreCase = true) -> {
                            colorRgb = parseAssBgrColor(token.substring(2))
                        }
                        token.startsWith("c&H", ignoreCase = true) -> {
                            colorRgb = parseAssBgrColor(token.substring(1))
                        }
                    }
                    j = end
                }
                i = close + 1
            } else if (ch == '\\' && i + 1 < n) {
                when (rawText[i + 1]) {
                    'N', 'n' -> {
                        finishLine()
                        i += 2
                    }
                    'h' -> {
                        if (!drawingMode) buf.append(' ')
                        i += 2
                    }
                    else -> {
                        if (!drawingMode) buf.append(ch)
                        i++
                    }
                }
            } else {
                if (!drawingMode) buf.append(ch)
                i++
            }
        }
        finishLine()
        val effectiveTop = explicitTopAlign || (baseStyle.topAligned && !explicitBottomAlign)
        return ParsedAssText(
            lines = lines,
            hasPos = hasPos,
            hasMoveOrOrg = hasMoveOrOrg,
            isTopAlign = effectiveTop,
            hasTypesetMarkers = hasTypesetMarkers,
            hasKaraoke = hasKaraoke,
            hasFad = hasFad,
        )
    }

    private fun parseMarkupLines(rawLines: List<String>): List<StyledSubtitleLine> {
        val out = ArrayList<StyledSubtitleLine>(rawLines.size)
        var boldDepth = 0
        var italicDepth = 0
        val colorStack = ArrayDeque<Int?>()

        for (rawLine in rawLines) {
            val spans = ArrayList<StyledTextSpan>()
            val buf = StringBuilder()

            fun flush() {
                if (buf.isNotEmpty()) {
                    val txt = decodeBasicHtmlEntities(buf.toString())
                    val clean = SubtitleTextLayout.sanitizeInline(txt)
                    if (clean.isNotEmpty()) {
                        spans.add(
                            StyledTextSpan(
                                text = clean,
                                bold = boldDepth > 0,
                                italic = italicDepth > 0,
                                colorRgb = colorStack.lastOrNull(),
                            ),
                        )
                    }
                    buf.setLength(0)
                }
            }

            var i = 0
            val n = rawLine.length
            while (i < n) {
                val ch = rawLine[i]
                if (ch == '<') {
                    val close = rawLine.indexOf('>', i + 1)
                    if (close > i) {
                        val tag = rawLine.substring(i + 1, close).trim()
                        val lower = tag.lowercase(Locale.US)
                        flush()
                        when {
                            lower == "b" -> boldDepth++
                            lower == "/b" -> if (boldDepth > 0) boldDepth--
                            lower == "i" -> italicDepth++
                            lower == "/i" -> if (italicDepth > 0) italicDepth--
                            lower.startsWith("font") -> {
                                val cm = FONT_COLOR_RE.find(tag)
                                val rgb = cm?.groupValues?.get(1)?.toIntOrNull(16)
                                colorStack.addLast(if (rgb == 0xFFFFFF) null else rgb)
                            }
                            lower == "/font" -> if (colorStack.isNotEmpty()) colorStack.removeLast()
                            // Unknown/VTT tags (<c.xxx>, <v Speaker>, timestamps, <u>) stripped cleanly
                        }
                        i = close + 1
                        continue
                    }
                } else if (ch == '{' && i + 1 < n && rawLine[i + 1] == '\\') {
                    // Some SRT files embed ASS-style {\an8} positioning tags: strip safely
                    val close = rawLine.indexOf('}', i + 1)
                    if (close > i) {
                        i = close + 1
                        continue
                    }
                }
                buf.append(ch)
                i++
            }
            flush()
            if (spans.isNotEmpty()) {
                out.add(StyledSubtitleLine(spans))
            }
        }
        return out
    }

    private fun parseVttLineIsTop(settingsSuffix: String): Boolean {
        if (settingsSuffix.isBlank()) return false
        for (tok in settingsSuffix.trim().split(Regex("\\s+"))) {
            if (!tok.startsWith("line:", ignoreCase = true)) continue
            val raw = tok.substring(5).substringBefore(',').trim()
            if (raw.endsWith("%")) {
                val pct = raw.dropLast(1).toFloatOrNull() ?: continue
                return pct in 0f..34.9f
            }
            val lineNum = raw.toFloatOrNull() ?: continue
            return lineNum in 0f..3f
        }
        return false
    }

    private fun decodeBasicHtmlEntities(s: String): String =
        if (!s.contains('&')) s
        else s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
}

/**
 * Sorted timeline index for O(log N) lookup of active subtitle cues at any media timestamp,
 * supporting overlapping / bilingual cues without scanning the entire file.
 */
class SubtitleTimelineIndex(cues: List<SubtitleCue>) {
    private val sorted: List<SubtitleCue> = cues.sortedWith(
        compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs },
    )
    private val prefixMaxEnd: LongArray = LongArray(sorted.size).also { arr ->
        var maxEnd = Long.MIN_VALUE
        for (i in sorted.indices) {
            if (sorted[i].endMs > maxEnd) maxEnd = sorted[i].endMs
            arr[i] = maxEnd
        }
    }

    val size: Int get() = sorted.size

    fun activeCuesAt(queryTimeMs: Long): List<SubtitleCue> {
        if (sorted.isEmpty() || queryTimeMs < 0L) return emptyList()
        // Upper bound: last index with startMs <= queryTimeMs
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid].startMs <= queryTimeMs) lo = mid + 1 else hi = mid
        }
        val endIdx = lo - 1
        if (endIdx < 0) return emptyList()

        val matches = ArrayList<SubtitleCue>(2)
        var i = endIdx
        while (i >= 0 && prefixMaxEnd[i] > queryTimeMs) {
            val c = sorted[i]
            if (c.endMs > queryTimeMs) {
                matches.add(c)
            }
            i--
        }
        if (matches.size > 1) {
            matches.reverse()
        }
        return matches
    }

    private data class SelectedLine(
        val cueStartMs: Long,
        val cueOrder: Int,
        val lineIdx: Int,
        val line: StyledSubtitleLine,
    )

    /**
     * Combines active overlapping cues into up to 3 deduplicated display lines (N2 / S7):
     * - Ranks `DIALOGUE` ahead of `TOP` and `POSITIONED` cues (`category.priority ASC`).
     * - Within the same category, prioritizes most recently started cues (`startMs DESC`),
     *   breaking ties by shorter cue duration so whole-episode credit/watermark lines never steal
     *   slots from active dialogue.
     * - `TOP`-tagged dialogue is rendered in the normal subtitle band rather than dropped.
     * - Returns the chosen lines in natural reading order (`cueStartMs ASC`, then original line order).
     */
    @JvmOverloads
    fun combinedLinesAt(queryTimeMs: Long, includeTopNotes: Boolean = false): List<StyledSubtitleLine> =
        combinedCueBlockAt(queryTimeMs, includeTopNotes).first

    /**
     * Combines active overlapping cues into up to 3 deduplicated display lines plus whether the
     * selected block was authored top-aligned (for INSIDE mode).
     * When [includeTopNotes] is true (BELOW mode), dialogue AND top-positioned signs/notes all
     * stack into the below panel (dialogue prioritized, max 3 lines visible).
     */
    @JvmOverloads
    fun combinedCueBlockAt(
        queryTimeMs: Long,
        includeTopNotes: Boolean = false,
    ): Pair<List<StyledSubtitleLine>, Boolean> {
        val rawActive = activeCuesAt(queryTimeMs)
        if (rawActive.isEmpty()) return emptyList<StyledSubtitleLine>() to false
        val active = if (includeTopNotes) {
            rawActive
        } else {
            rawActive.filter { it.category != SubtitleCueCategory.TOP_NOTE }
        }
        if (active.isEmpty()) return emptyList<StyledSubtitleLine>() to false
        if (active.size == 1) {
            val c = active[0]
            return c.lines to (!includeTopNotes && c.authoredTopAligned)
        }

        val indexed = active.mapIndexed { idx, cue -> idx to cue }
        val prioritized = indexed.sortedWith(
            compareBy<Pair<Int, SubtitleCue>> { it.second.category.priority }
                .thenByDescending { it.second.startMs }
                .thenBy { it.second.endMs - it.second.startMs }
                .thenBy { it.first },
        )

        val chosen = ArrayList<SelectedLine>(3)
        val seenText = HashSet<String>(4)
        var allTopAuthored = true
        for ((origIdx, cue) in prioritized) {
            for (lineIdx in cue.lines.indices) {
                if (chosen.size >= 3) break
                val line = cue.lines[lineIdx]
                val key = line.plainText
                if (key.isNotEmpty() && seenText.add(key)) {
                    chosen.add(SelectedLine(cue.startMs, origIdx, lineIdx, line))
                    if (!cue.authoredTopAligned) {
                        allTopAuthored = false
                    }
                }
            }
            if (chosen.size >= 3) break
        }
        if (chosen.size > 1) {
            chosen.sortWith(
                compareBy<SelectedLine> { it.cueStartMs }
                    .thenBy { it.cueOrder }
                    .thenBy { it.lineIdx },
            )
        }
        return chosen.map { it.line } to (!includeTopNotes && chosen.isNotEmpty() && allTopAuthored)
    }
}
