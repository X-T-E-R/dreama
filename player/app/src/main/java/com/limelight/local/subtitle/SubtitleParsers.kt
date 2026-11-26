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

    /** Decodes raw subtitle bytes supporting UTF-8 BOM, UTF-16 LE/BE BOM, UTF-8, and GB18030 fallback. */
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
        // Try strict UTF-8 first; if invalid sequences exist, fall back to GB18030 for legacy Chinese SRT/ASS
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            val gb = runCatching { Charset.forName("GB18030") }.getOrDefault(StandardCharsets.UTF_8)
            String(bytes, gb)
        }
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
    )

    /**
     * Parses ASS / SSA subtitles with graceful G3 downgrade:
     * - Keeps text, `\N`/`\n` line breaks, `\h` spaces, basic bold (`\b`), italic (`\i`), and
     *   color (`\c` / `\1c` / style `PrimaryColour`).
     * - Ignores complex positioning/animation/clip/karaoke tags (`\pos`, `\move`, `\an`, `\t`,
     *   `\clip`, `\fad`, `\k`, `\frz`, etc.) cleanly.
     * - Drops vector drawing commands (`\p1`..`\p9`) so raw path coordinates never render as text.
     */
    @JvmStatic
    fun parseAss(text: String): List<SubtitleCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val styles = HashMap<String, AssStyleDef>()
        val cues = ArrayList<SubtitleCue>()

        var section = ""
        var styleNameIdx = 0
        var styleColorIdx = -1
        var styleBoldIdx = -1
        var styleItalicIdx = -1

        var evStartIdx = 1
        var evEndIdx = 2
        var evStyleIdx = 3
        var evTextIdx = 9
        var evFieldCount = 10

        for (rawLine in normalized.split('\n')) {
            if (cues.size >= MAX_CUE_COUNT) break
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.lowercase(Locale.US)
                continue
            }
            if (section == "[v4+ styles]" || section == "[v4 styles]") {
                if (line.startsWith("Format:", ignoreCase = true)) {
                    val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.US) }
                    styleNameIdx = cols.indexOf("name").coerceAtLeast(0)
                    styleColorIdx = cols.indexOf("primarycolour")
                    styleBoldIdx = cols.indexOf("bold")
                    styleItalicIdx = cols.indexOf("italic")
                } else if (line.startsWith("Style:", ignoreCase = true)) {
                    val vals = line.substringAfter(':').split(',').map { it.trim() }
                    val name = vals.getOrNull(styleNameIdx)?.lowercase(Locale.US) ?: continue
                    val boldVal = vals.getOrNull(styleBoldIdx)?.toIntOrNull() ?: 0
                    val italicVal = vals.getOrNull(styleItalicIdx)?.toIntOrNull() ?: 0
                    val colorRgb = vals.getOrNull(styleColorIdx)?.let(::parseAssBgrColor)
                    styles[name] = AssStyleDef(
                        bold = boldVal != 0,
                        italic = italicVal != 0,
                        colorRgb = colorRgb,
                    )
                }
            } else if (section == "[events]" || section.isEmpty()) {
                if (line.startsWith("Format:", ignoreCase = true)) {
                    val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.US) }
                    evFieldCount = cols.size
                    evStartIdx = cols.indexOf("start").takeIf { it >= 0 } ?: 1
                    evEndIdx = cols.indexOf("end").takeIf { it >= 0 } ?: 2
                    evStyleIdx = cols.indexOf("style").takeIf { it >= 0 } ?: 3
                    evTextIdx = cols.indexOf("text").takeIf { it >= 0 } ?: (cols.size - 1)
                } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                    val payload = line.substringAfter(':').trimStart()
                    val parts = splitAssDialogue(payload, evFieldCount)
                    if (parts.size <= maxOf(evStartIdx, evEndIdx, evTextIdx)) continue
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
        return cues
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
        for (i in 0 until minOf(array.size, MAX_CUE_COUNT)) {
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
                    when {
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
                        // All complex tags (\pos, \move, \an, \org, \frz, \t, \clip, \fad, \k, \fn, \fs, \blur, ...)
                        // are intentionally ignored as part of G3 ASS downgrade!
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

    /** Combines all active overlapping cues into up to 3 deduplicated display lines. */
    fun combinedLinesAt(queryTimeMs: Long): List<StyledSubtitleLine> {
        val active = activeCuesAt(queryTimeMs)
        if (active.isEmpty()) return emptyList()
        if (active.size == 1) return active[0].lines
        val merged = ArrayList<StyledSubtitleLine>(3)
        val seenText = HashSet<String>(4)
        for (cue in active) {
            for (line in cue.lines) {
                if (merged.size >= 3) break
                val key = line.plainText
                if (key.isNotEmpty() && seenText.add(key)) {
                    merged.add(line)
                }
            }
            if (merged.size >= 3) break
        }
        return merged
    }
}
