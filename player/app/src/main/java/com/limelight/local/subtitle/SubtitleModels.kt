package com.limelight.local.subtitle

import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.media3.common.text.Cue
import com.limelight.binding.video.XrShared
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.TextSizeTier
import com.limelight.local.danmaku.DanmakuCurvatureMode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Subtitle placement mode: default BELOW screen (0.6° gap, zero pop-out) or legacy INSIDE picture. */
enum class SubtitlePosition(val nativeCode: Int) {
    BELOW(XrShared.SUBTITLE_POS_BELOW),
    INSIDE(XrShared.SUBTITLE_POS_INSIDE);

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): SubtitlePosition =
            entries.getOrElse(ord) { BELOW }
    }
}

/** Subtitle background style per ux-spec.md §3.8 & §6.11 (default NONE). */
enum class SubtitleBackgroundMode {
    NONE,
    SEMI_TRANSPARENT;

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): SubtitleBackgroundMode =
            entries.getOrElse(ord) { NONE }
    }
}

/** Default preferred subtitle language in 2D Settings (§3.8). */
enum class SubtitleDefaultLang(val isoCode: String?) {
    SYSTEM(null),
    ZH_HANS("zh"),
    ZH_HANT("zh-Hant"),
    EN("en"),
    JA("ja"),
    OFF("off");

    fun resolvedExoLanguage(): String? = when (this) {
        SYSTEM -> Locale.getDefault().language.takeIf { it.isNotBlank() } ?: "zh"
        OFF -> null
        else -> isoCode
    }

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): SubtitleDefaultLang =
            entries.getOrElse(ord) { SYSTEM }
    }
}

/** Origin of a subtitle track shown in the VR Quick Palette. */
enum class SubtitleTrackOrigin {
    EMBEDDED,
    EXTERNAL_PLUGIN,
    EXTERNAL_SIDECAR,
}

/** Unified G3 subtitle settings consumed by [SubtitleTimelineController], [SubtitleRasterizer], and native XR. */
data class SubtitleSettings(
    val sizeTier: TextSizeTier = TextSizeTier.MEDIUM,
    val bitmapScalePct: Int = 100,
    val posDeg: Float = 2.0f,
    val position: SubtitlePosition = SubtitlePosition.BELOW,
    val background: SubtitleBackgroundMode = SubtitleBackgroundMode.NONE,
    val curvatureMode: DanmakuCurvatureMode = DanmakuCurvatureMode.FOLLOW_SCREEN,
    val customCurvaturePct: Int = 0,
    val offsetMs: Long = 0L,
    val floatAuto: Boolean = true,
    val floatAutoOffsetSteps: Int = 0,
    val floatFixedSteps: Int = 0,
) {
    /** Angular font height in degrees per §6.11 (Small 1.3°, Medium 1.6°, Large 2.0°, min 1.2°). */
    fun fontAngularDeg(): Float = when (sizeTier) {
        TextSizeTier.SMALL -> FONT_DEG_SMALL
        TextSizeTier.MEDIUM -> FONT_DEG_MEDIUM
        TextSizeTier.LARGE -> FONT_DEG_LARGE
    }.coerceAtLeast(MIN_FONT_DEG)

    companion object {
        const val MIN_FONT_DEG = 1.2f
        const val FONT_DEG_SMALL = 1.3f
        const val FONT_DEG_MEDIUM = 1.6f
        const val FONT_DEG_LARGE = 2.0f
        const val MIN_OFFSET_MS = -10_000L
        const val MAX_OFFSET_MS = 10_000L
        const val OFFSET_STEP_MS = 500L

        @JvmStatic
        fun clampOffsetMs(rawMs: Long): Long {
            val clamped = rawMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
            val steps = Math.round(clamped.toDouble() / OFFSET_STEP_MS.toDouble())
            return (steps * OFFSET_STEP_MS).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        }

        @JvmStatic
        fun fromGlobalPalette(g: GlobalPaletteSettings, offsetMs: Long = 0L): SubtitleSettings =
            SubtitleSettings(
                sizeTier = g.subtitleTextSize,
                bitmapScalePct = g.subtitleBitmapScalePct.coerceIn(70, 150),
                posDeg = g.subtitlePosDeg.coerceIn(1.0f, 12.0f),
                position = g.subtitlePosition,
                background = g.subtitleBackground,
                curvatureMode = g.subtitleCurvatureMode,
                customCurvaturePct = g.subtitleCustomCurvaturePct.coerceIn(0, 100),
                offsetMs = clampOffsetMs(offsetMs),
                floatAuto = g.floatAuto,
                floatAutoOffsetSteps = g.floatAutoOffsetSteps,
                floatFixedSteps = g.floatFixedSteps,
            )
    }
}

/** Single styled text run inside a subtitle line (supports basic bold, italic, RGB color). */
data class StyledTextSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val colorRgb: Int? = null,
)

/** One visual line of styled subtitle text. */
data class StyledSubtitleLine(
    val spans: List<StyledTextSpan>,
) {
    val plainText: String
        get() = buildString { for (s in spans) append(s.text) }

    fun isBlank(): Boolean = spans.all { it.text.isBlank() }
}

/** Semantic priority category for parsed subtitle cues (N2). */
enum class SubtitleCueCategory(val priority: Int) {
    /** Standard dialogue (highest display priority). */
    DIALOGUE(0),
    /** Top-aligned dialogue (`\an7–9`, `\a5–7`, or top-aligned style without sign typesetting). */
    TOP(1),
    /** Non-dominant top-aligned note/sign (`\an8` translator notes/signs normalized into BELOW panel). */
    TOP_NOTE(2),
    /** Positioned dialogue (`\pos` in dominant dialogue style without sign typesetting). */
    POSITIONED(3),
    /** Typeset sign / moving title / karaoke FX (filtered out of subtitle band). */
    SIGN(4),
}

/** Parsed timed subtitle cue from SRT, WebVTT, ASS/SSA, or plugin JSON. */
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val lines: List<StyledSubtitleLine>,
    val category: SubtitleCueCategory = SubtitleCueCategory.DIALOGUE,
    val authoredTopAligned: Boolean = false,
) {
    val plainText: String
        get() = lines.joinToString("\n") { it.plainText }
}

/** Non-sensitive metadata + policy-enforced byte loader for an external subtitle track. */
data class ExternalSubtitleSpec(
    val id: String,
    val label: String,
    val language: String?,
    val formatHint: String?,
    val fileNameHint: String?,
    val isDefault: Boolean,
    val origin: SubtitleTrackOrigin,
    val loader: suspend () -> ByteArray,
)

/** Lightweight descriptor exposed to UI / Palette track merging (no loader closure). */
data class ExternalSubtitleDescriptor(
    val id: String,
    val label: String,
    val language: String?,
    val isDefault: Boolean,
    val origin: SubtitleTrackOrigin,
)

/**
 * One graphic subtitle bitmap object (PGS / VobSub / DVB) with its Media3 normalized video-frame
 * geometry (`0..1` fractions; `< 0f` means unset).
 */
data class BitmapCueObject(
    val bitmap: Bitmap,
    val widthFraction: Float = -1.0f,
    val heightFraction: Float = -1.0f,
    val positionFraction: Float = -1.0f,
    val lineFraction: Float = -1.0f,
    val positionAnchor: Int = Cue.ANCHOR_TYPE_START,
    val lineAnchor: Int = Cue.ANCHOR_TYPE_START,
)

/** Immutable snapshot of embedded ExoPlayer cues forwarded off the main thread. */
data class EmbeddedCueSnapshot(
    val lines: List<StyledSubtitleLine> = emptyList(),
    val bitmaps: List<BitmapCueObject> = emptyList(),
    val authoredTopAligned: Boolean = false,
) {
    val isEmpty: Boolean get() = lines.isEmpty() && bitmaps.isEmpty()
    val isBitmap: Boolean get() = bitmaps.isNotEmpty()

    /**
     * Converts any non-ARGB_8888 or mutable cue bitmaps to immutable software ARGB_8888 copies on
     * the subtitle worker thread so `onEmbeddedCues` NEVER allocates or copies on the main thread (T5).
     */
    fun ensureWorkerSafeBitmaps(): EmbeddedCueSnapshot {
        if (bitmaps.isEmpty()) return this
        val safe = ArrayList<BitmapCueObject>(bitmaps.size)
        for (obj in bitmaps) {
            val bmp = obj.bitmap
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) continue
            val resolved = if (bmp.config != Bitmap.Config.ARGB_8888 || bmp.isMutable) {
                runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: bmp
            } else {
                bmp
            }
            safe.add(if (resolved === bmp) obj else obj.copy(bitmap = resolved))
        }
        return copy(bitmaps = safe)
    }
}

/**
 * Pure-Kotlin subtitle text sanitizer & §6.11 balanced line-wrapper.
 * - Preserves explicit source line breaks (up to 3 lines per §6.11).
 * - Wraps single over-length lines (> 16 CJK chars or > 42 Latin chars) into 2 balanced lines
 *   breaking preferentially at punctuation or whitespace near the visual midpoint.
 * - Preserves U+200C (ZWNJ) while stripping C0/C1/BiDi override/ZWSP/BOM/U+FFFC.
 */
object SubtitleTextLayout {
    const val MAX_LINE_WEIGHT = 16.0f // 16 CJK chars (1.0 each) == ~42 Latin chars (0.38 each)
    private const val LATIN_CHAR_WEIGHT = 16.0f / 42.0f
    private const val MAX_DISPLAY_LINES = 3

    private val BREAK_PUNCT = setOf(
        '，', '。', '！', '？', '；', '：', '、', '—', '…', '》', '」', '』', '）',
        ',', '.', '!', '?', ';', ':', ')', ']',
    )

    @JvmStatic
    fun sanitizeInline(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var lastWasSpace = false
        for (ch in raw) {
            val code = ch.code
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch == ' ') {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                continue
            }
            if (isDisallowedControl(code)) continue
            sb.append(ch)
            lastWasSpace = false
        }
        return sb.toString()
    }

    private fun isDisallowedControl(code: Int): Boolean =
        code in 0x0000..0x001F ||
            code == 0x007F ||
            code in 0x0080..0x009F ||
            code in 0x202A..0x202E ||
            code in 0x2066..0x2069 ||
            code == 0x200E || code == 0x200F || code == 0x061C ||
            code == 0x200B || code == 0xFEFF ||
            code == 0xFFFC

    @JvmStatic
    fun charWeight(ch: Char): Float = when {
        ch.code <= 0x7F -> LATIN_CHAR_WEIGHT
        ch.code in 0x0080..0x024F -> LATIN_CHAR_WEIGHT * 1.05f
        else -> 1.0f
    }

    @JvmStatic
    fun lineWeight(text: String): Float {
        var w = 0.0f
        for (ch in text) w += charWeight(ch)
        return w
    }

    /** Formats styled lines per §6.11 (up to 3 explicit lines; balanced 2-line punctuation break). */
    @JvmStatic
    fun layoutLines(rawLines: List<StyledSubtitleLine>): List<StyledSubtitleLine> {
        val cleaned = ArrayList<StyledSubtitleLine>(rawLines.size)
        for (line in rawLines) {
            val spans = ArrayList<StyledTextSpan>(line.spans.size)
            for (sp in line.spans) {
                val txt = sanitizeInline(sp.text)
                if (txt.isNotEmpty()) {
                    spans.add(sp.copy(text = txt))
                }
            }
            val trimmed = trimLineSpans(spans)
            if (trimmed.isNotEmpty()) {
                cleaned.add(StyledSubtitleLine(trimmed))
            }
        }
        if (cleaned.isEmpty()) return emptyList()

        val out = ArrayList<StyledSubtitleLine>(MAX_DISPLAY_LINES)
        for (line in cleaned) {
            if (out.size >= MAX_DISPLAY_LINES) break
            val plain = line.plainText
            val w = lineWeight(plain)
            if (w <= MAX_LINE_WEIGHT + 0.01f || out.size >= MAX_DISPLAY_LINES - 1) {
                out.add(line)
            } else {
                val splitIdx = findBalancedBreakIndex(plain, w)
                if (splitIdx in 1 until plain.length) {
                    val (left, right) = splitStyledLineAt(line, splitIdx)
                    if (!left.isBlank()) out.add(left)
                    if (!right.isBlank() && out.size < MAX_DISPLAY_LINES) out.add(right)
                } else {
                    out.add(line)
                }
            }
        }
        return out
    }

    private fun findBalancedBreakIndex(text: String, totalWeight: Float): Int {
        val halfW = totalWeight * 0.5f
        var bestPunctIdx = -1
        var bestPunctScore = Float.MAX_VALUE
        var bestSpaceIdx = -1
        var bestSpaceScore = Float.MAX_VALUE
        var bestAnyIdx = text.length / 2
        var bestAnyScore = Float.MAX_VALUE

        var accum = 0.0f
        for (i in 0 until text.length - 1) {
            val ch = text[i]
            accum += charWeight(ch)
            val dist = abs(accum - halfW)
            // Avoid splitting inside a surrogate pair
            if (Character.isHighSurrogate(ch)) continue

            val splitAfter = i + 1
            if (ch in BREAK_PUNCT && dist < bestPunctScore && accum >= totalWeight * 0.25f && accum <= totalWeight * 0.78f) {
                bestPunctScore = dist
                bestPunctIdx = splitAfter
            } else if (ch == ' ' && dist < bestSpaceScore && accum >= totalWeight * 0.22f && accum <= totalWeight * 0.80f) {
                bestSpaceScore = dist
                bestSpaceIdx = splitAfter
            }
            if (dist < bestAnyScore) {
                bestAnyScore = dist
                bestAnyIdx = splitAfter
            }
        }
        return when {
            bestPunctIdx > 0 -> bestPunctIdx
            bestSpaceIdx > 0 -> bestSpaceIdx
            else -> bestAnyIdx
        }
    }

    private fun splitStyledLineAt(line: StyledSubtitleLine, charIndex: Int): Pair<StyledSubtitleLine, StyledSubtitleLine> {
        val left = ArrayList<StyledTextSpan>()
        val right = ArrayList<StyledTextSpan>()
        var offset = 0
        for (sp in line.spans) {
            val len = sp.text.length
            val end = offset + len
            when {
                end <= charIndex -> left.add(sp)
                offset >= charIndex -> right.add(sp)
                else -> {
                    val cut = charIndex - offset
                    val lTxt = sp.text.substring(0, cut)
                    val rTxt = sp.text.substring(cut)
                    if (lTxt.isNotEmpty()) left.add(sp.copy(text = lTxt))
                    if (rTxt.isNotEmpty()) right.add(sp.copy(text = rTxt))
                }
            }
            offset = end
        }
        return StyledSubtitleLine(trimLineSpans(left)) to StyledSubtitleLine(trimLineSpans(right))
    }

    private fun trimLineSpans(spans: List<StyledTextSpan>): List<StyledTextSpan> {
        if (spans.isEmpty()) return emptyList()
        val res = ArrayList(spans)
        while (res.isNotEmpty()) {
            val first = res[0]
            val t = first.text.trimStart(' ')
            if (t.isEmpty()) {
                res.removeAt(0)
            } else {
                res[0] = first.copy(text = t)
                break
            }
        }
        while (res.isNotEmpty()) {
            val lastIdx = res.size - 1
            val last = res[lastIdx]
            val t = last.text.trimEnd(' ')
            if (t.isEmpty()) {
                res.removeAt(lastIdx)
            } else {
                res[lastIdx] = last.copy(text = t)
                break
            }
        }
        return res
    }

    /**
     * Converts Media3 embedded [Cue] list into an [EmbeddedCueSnapshot].
     * T5: defaults `copyBitmaps = false` so calling from ExoPlayer's main-thread `onCues` does zero
     * `Bitmap.copy()` allocations; the worker thread calls [EmbeddedCueSnapshot.ensureWorkerSafeBitmaps].
     */
    @JvmStatic
    @JvmOverloads
    fun fromMedia3Cues(cues: List<Cue>, copyBitmaps: Boolean = false): EmbeddedCueSnapshot {
        if (cues.isEmpty()) return EmbeddedCueSnapshot()
        // Collect ALL bitmap objects of a graphic subtitle cue (PGS / VobSub / DVB) preserving
        // their normalized video-frame size and relative position fractions (M1 / T5).
        val bmpObjects = ArrayList<BitmapCueObject>()
        for (cue in cues) {
            val bmp = cue.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val targetBmp = if (copyBitmaps) {
                    runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: bmp
                } else {
                    bmp
                }
                val wFrac = if (cue.size != Cue.DIMEN_UNSET && cue.size > 0f && cue.size.isFinite()) cue.size else -1f
                val hFrac = if (cue.bitmapHeight != Cue.DIMEN_UNSET && cue.bitmapHeight > 0f && cue.bitmapHeight.isFinite()) {
                    cue.bitmapHeight
                } else {
                    -1f
                }
                val posFrac = if (cue.position != Cue.DIMEN_UNSET && cue.position.isFinite()) cue.position else -1f
                val lineFrac = if (cue.line != Cue.DIMEN_UNSET && cue.line.isFinite() &&
                    cue.lineType != Cue.LINE_TYPE_NUMBER
                ) {
                    cue.line
                } else {
                    -1f
                }
                val posAnchor = if (cue.positionAnchor != Cue.TYPE_UNSET) cue.positionAnchor else Cue.ANCHOR_TYPE_START
                val lineAnchor = if (cue.lineAnchor != Cue.TYPE_UNSET) cue.lineAnchor else Cue.ANCHOR_TYPE_START
                bmpObjects.add(
                    BitmapCueObject(
                        bitmap = targetBmp,
                        widthFraction = wFrac,
                        heightFraction = hFrac,
                        positionFraction = posFrac,
                        lineFraction = lineFrac,
                        positionAnchor = posAnchor,
                        lineAnchor = lineAnchor,
                    ),
                )
            }
        }
        if (bmpObjects.isNotEmpty()) {
            return EmbeddedCueSnapshot(bitmaps = bmpObjects)
        }
        val rawLines = ArrayList<StyledSubtitleLine>()
        var textCueCount = 0
        var topCueCount = 0
        for (cue in cues) {
            val cs = cue.text ?: continue
            if (cs.isBlank()) continue
            textCueCount++
            val isTop = cue.line != Cue.DIMEN_UNSET && cue.line.isFinite() && (
                (cue.lineType == Cue.LINE_TYPE_FRACTION && cue.line < 0.35f) ||
                    (cue.lineType == Cue.LINE_TYPE_NUMBER && cue.line >= 0f && cue.line <= 3f)
                )
            if (isTop) topCueCount++
            extractLinesFromCharSequence(cs, rawLines)
        }
        return EmbeddedCueSnapshot(
            lines = layoutLines(rawLines),
            authoredTopAligned = textCueCount > 0 && topCueCount == textCueCount,
        )
    }

    private fun extractLinesFromCharSequence(cs: CharSequence, out: MutableList<StyledSubtitleLine>) {
        if (cs !is Spanned) {
            for (part in cs.toString().split('\n')) {
                val clean = sanitizeInline(part).trim()
                if (clean.isNotEmpty()) {
                    out.add(StyledSubtitleLine(listOf(StyledTextSpan(clean))))
                }
            }
            return
        }
        val str = cs.toString()
        var lineStart = 0
        while (lineStart <= str.length) {
            val nl = str.indexOf('\n', lineStart)
            val lineEnd = if (nl >= 0) nl else str.length
            if (lineEnd > lineStart) {
                val spans = ArrayList<StyledTextSpan>()
                var pos = lineStart
                while (pos < lineEnd) {
                    val next = minOf(lineEnd, cs.nextSpanTransition(pos, lineEnd, Any::class.java))
                    val seg = sanitizeInline(str.substring(pos, next))
                    if (seg.isNotEmpty()) {
                        var bold = false
                        var italic = false
                        var rgb: Int? = null
                        for (st in cs.getSpans(pos, next, StyleSpan::class.java)) {
                            if (st.style == Typeface.BOLD || st.style == Typeface.BOLD_ITALIC) bold = true
                            if (st.style == Typeface.ITALIC || st.style == Typeface.BOLD_ITALIC) italic = true
                        }
                        val fg = cs.getSpans(pos, next, ForegroundColorSpan::class.java).lastOrNull()
                        if (fg != null) {
                            rgb = fg.foregroundColor and 0xFFFFFF
                        }
                        spans.add(StyledTextSpan(seg, bold, italic, rgb))
                    }
                    pos = max(pos + 1, next)
                }
                val trimmed = trimLineSpans(spans)
                if (trimmed.isNotEmpty()) {
                    out.add(StyledSubtitleLine(trimmed))
                }
            }
            if (nl < 0) break
            lineStart = nl + 1
        }
    }
}
