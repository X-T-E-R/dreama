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

    // Pure-Kotlin character frequency sets used strictly by detectCharset() to distinguish
    // Big5 (Traditional Chinese) from GB18030/GBK (Simplified Chinese) without external libraries.
    private val CJK_COMMON_PUNCT: Set<Char> = setOf(
        '，', '。', '！', '？', '；', '：', '、', '（', '）', '《', '》', '「', '」', '『', '』',
        '“', '”', '—', '…', '·', '【', '】',
    )
    private val CJK_SHARED_COMMON: Set<Char> = (
        "的一是在不了有人大中上我他她你那去都到就也和要可出好天年下子生能多自小面心想看做知如前以成家方手目水火风山月日明高老新正非真很太再已把被向比跟但而或因所以如果只是什么可以不是知道现在今天明天昨天时候地方东西事情问题世界声音字幕电影故事开始人物时间大家怎么为什么没有自己不要已经可以这样那样这里那里出来下去回来过去起来"
    ).toSet()
    private val CJK_SIMP_COMMON: Set<Char> = (
        "这为们说时来会对里发后个国过还进没关动头点经电开见问觉体样无实话应该请谢欢爱学车门马长张东风云书听写画乐让给从着连运远边选达谁读认记讲许论设试该语误课调谈离难虽现视频弹幕观剧影节场战斗机器飞船舰星际历史纪录专业终于决定准备继续结束记得忘记相信希望感觉变化发现处理解释选择帮助保护离开简体编码检测"
    ).toSet()
    private val CJK_TRAD_COMMON: Set<Char> = (
        "這為們說時來會對裡發後個國過還進沒關動頭點經電開見問覺體樣無實話應該請謝歡愛學車門馬長張東風雲書聽寫畫樂讓給從著連運遠邊選達誰讀認記講許論設試該語誤課調談離難雖現視頻彈幕觀劇影節場戰鬥機器飛船艦星際歷史紀錄專業終於決定準備繼續結束記得忘記相信希望感覺變化發現處理解釋選擇幫助保護離開繁體編碼偵測與於將當並則卻麼嗎呢吧喔嘛囉氣點樣"
    ).toSet()

    /**
     * Detects subtitle text encoding (pure Kotlin, JVM-testable — S6):
     * 1. Explicit UTF-8 / UTF-16LE / UTF-16BE BOM.
     * 2. BOM-less UTF-16LE / UTF-16BE via even/odd null-byte distribution on ASCII timestamps/tags.
     * 3. Strict UTF-8 validation.
     * 4. Pure-Kotlin Big5 vs GB18030/GBK scoring heuristic for legacy Chinese files.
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

        // Check BOM-less UTF-16LE / UTF-16BE BEFORE strict UTF-8 because NUL (0x00) is valid UTF-8.
        detectBomlessUtf16(bytes)?.let { return it }

        // Strict UTF-8 check
        val isUtf8 = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: Exception) {
            false
        }
        if (isUtf8) return StandardCharsets.UTF_8

        return detectLegacyCjkCharset(bytes)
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
                ch in CJK_SIMP_COMMON -> score += if (isBig5) 1 else 7
                ch in CJK_TRAD_COMMON -> score += if (isBig5) 7 else 1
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
            val payloadLines = rawLines.subList(timeLineIdx + 1, rawLines.size)
            val styled = parseMarkupLines(payloadLines)
            if (styled.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, endMs, SubtitleTextLayout.layoutLines(styled)))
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

    /**
     * Parses ASS / SSA subtitles with graceful G3 downgrade (S7):
     * - Keeps bottom-band dialogue text, `\N`/`\n` line breaks, `\h` spaces, basic bold (`\b`),
     *   italic (`\i`), and color (`\c` / `\1c` / style `PrimaryColour`).
     * - Drops positioned signs (`\pos`, `\move`, `\org`), top-aligned notes/credits (`\an7`–`\an9`,
     *   legacy `\a5`–`\a7`, or top-aligned styles without bottom override), scrolling credit effects
     *   (`Banner` / `Scroll up` / `Scroll down`), vector drawings (`\p1`..`\p9`), and non-Dialogue
     *   events BEFORE applying [MAX_CUE_COUNT] so heavy typesetting never truncates dialogue.
     */
    @JvmStatic
    fun parseAss(text: String): List<SubtitleCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val styles = HashMap<String, AssStyleDef>()
        val cues = ArrayList<SubtitleCue>()
        val rawFilteredLimit = MAX_CUE_COUNT * 4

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
                    if (cues.size >= rawFilteredLimit) continue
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
                    val styledLines = parseAssDialogueText(parts[evTextIdx], baseStyle)
                    if (styledLines.isNotEmpty()) {
                        cues.add(SubtitleCue(startMs, endMs, SubtitleTextLayout.layoutLines(styledLines)))
                    }
                }
            }
        }
        if (cues.size <= MAX_CUE_COUNT) {
            return cues
        }
        return cues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs }).take(MAX_CUE_COUNT)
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

    private fun parseAssDialogueText(rawText: String, baseStyle: AssStyleDef): List<StyledSubtitleLine> {
        val lines = ArrayList<StyledSubtitleLine>()
        var curSpans = ArrayList<StyledTextSpan>()
        val buf = StringBuilder()

        var bold = baseStyle.bold
        var italic = baseStyle.italic
        var colorRgb = baseStyle.colorRgb
        var drawingMode = false
        var explicitBottomAlign = false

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
                        // S7: Drop positioned signs (\pos, \move, \org) and top-aligned notes/credits (\an7-9, \a5-7)
                        lowerToken.startsWith("pos(") ||
                            lowerToken.startsWith("move(") ||
                            lowerToken.startsWith("org(") -> return emptyList()
                        lowerToken.startsWith("an") && lowerToken.length >= 3 && lowerToken[2].isDigit() -> {
                            val an = lowerToken.substring(2).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            if (an in 7..9) return emptyList()
                            if (an in 1..3) explicitBottomAlign = true
                        }
                        lowerToken.startsWith("a") && lowerToken.length >= 2 && lowerToken[1].isDigit() -> {
                            val a = lowerToken.substring(1).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            if (a in 5..7) return emptyList()
                            if (a in 1..3) explicitBottomAlign = true
                        }
                        token.startsWith("p", ignoreCase = false) && token.length >= 2 && token[1].isDigit() -> {
                            val level = token.substring(1).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                            drawingMode = level > 0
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
                        // Other complex tags (\frz, \t, \clip, \fad, \k, \fn, \fs, \blur, ...)
                        // are ignored cleanly as part of G3 ASS downgrade.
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
        if (baseStyle.topAligned && !explicitBottomAlign) {
            return emptyList()
        }
        finishLine()
        return lines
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
     * Combines active overlapping cues into up to 3 deduplicated display lines (S7):
     * - Prioritizes most recently started cues (`startMs DESC`), breaking ties by shorter cue
     *   duration so whole-episode credit/watermark lines never steal slots from active dialogue.
     * - Returns the chosen lines in natural reading order (`cueStartMs ASC`, then original line order).
     */
    fun combinedLinesAt(queryTimeMs: Long): List<StyledSubtitleLine> {
        val active = activeCuesAt(queryTimeMs)
        if (active.isEmpty()) return emptyList()
        if (active.size == 1) return active[0].lines

        val indexed = active.mapIndexed { idx, cue -> idx to cue }
        val prioritized = indexed.sortedWith(
            compareByDescending<Pair<Int, SubtitleCue>> { it.second.startMs }
                .thenBy { it.second.endMs - it.second.startMs }
                .thenBy { it.first },
        )

        val chosen = ArrayList<SelectedLine>(3)
        val seenText = HashSet<String>(4)
        for ((origIdx, cue) in prioritized) {
            for (lineIdx in cue.lines.indices) {
                if (chosen.size >= 3) break
                val line = cue.lines[lineIdx]
                val key = line.plainText
                if (key.isNotEmpty() && seenText.add(key)) {
                    chosen.add(SelectedLine(cue.startMs, origIdx, lineIdx, line))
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
        return chosen.map { it.line }
    }
}
