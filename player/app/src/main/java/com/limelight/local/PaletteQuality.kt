package com.limelight.local

import com.limelight.local.media.QualityOption
import java.text.BreakIterator
import java.util.Locale

/**
 * Row layout of the palette's 字幕音轨 tab.
 *
 * Local and other non-plugin playback keeps the original two pages. Plugin playback
 * adds a 清晰度 row, so the tab grows to three pages, the same shape as the danmaku
 * tab (main page → 更多 → split nav → last page):
 *
 * ```
 *            row 0        row 1        row 2        row 3
 * legacy P0  字幕         音轨         字号/缩放    字幕位置 (+ 更多 footer)
 * legacy P1  背景         偏移         画面内高度   ‹ 返回
 *
 * plugin P0  字幕         音轨         清晰度       更多：字号 · 位置 · 背景 ›
 * plugin P1  字号/缩放    字幕位置     背景         ‹ 返回 │ 偏移 · 高度 ›
 * plugin P2  偏移         画面内高度   (empty)      ‹ 返回
 * ```
 *
 * Every subtitle-tab branch in [PaletteController] works on a *slot*: the legacy
 * `page * 4 + row` index (0..7) for rows that exist in the legacy layout, or one of
 * the extra slots below. Legacy behaviour is untouched because the legacy layout maps
 * every visible (page, row) to itself.
 */
internal object SubtitleTabLayout {
    const val LEGACY_BACK = 7
    const val EXTRA_BASE = 8
    const val QUALITY = 8
    const val NAV_MORE = 9
    const val NAV_SPLIT = 10
    const val NAV_BACK = 11
    const val EMPTY = 12

    private val PLUGIN = intArrayOf(
        0, 1, QUALITY, NAV_MORE,
        2, 3, 4, NAV_SPLIT,
        5, 6, EMPTY, NAV_BACK,
    )

    fun pageCount(qualityLayout: Boolean): Int = if (qualityLayout) 3 else 2

    fun slot(qualityLayout: Boolean, page: Int, row: Int): Int {
        if (row !in 0..3) return EMPTY
        if (!qualityLayout) return when (page) {
            0 -> row
            1 -> 4 + row
            else -> EMPTY
        }
        if (page !in 0..2) return EMPTY
        return PLUGIN[page * 4 + row]
    }

    /** Row that shows the 字幕没加载出来 / 重试 state on page 0. */
    fun failedRow(qualityLayout: Boolean): Int = if (qualityLayout) 3 else 2
}

/** One entry of the 清晰度 row, already cleaned up for display. */
data class PaletteQualityOption(
    val id: String,
    val label: String,
    /** Why the option cannot be chosen (for example 「需要大会员」), or null when it can. */
    val lockedReason: String?,
) {
    val locked: Boolean get() = lockedReason != null

    companion object {
        /** More than this many options from a plugin are dropped (a stepper is no place for a list). */
        const val MAX_OPTIONS = 32
        /** Labels and lock reasons longer than this are cut (at a character boundary) and end in 「…」. */
        const val MAX_TEXT_CODE_POINTS = 64

        /**
         * Maps the plugin's `qualities` to palette options, keeping the plugin's order.
         * Options with a blank id are dropped (they could never be requested), as are
         * repeated ids after the first and everything after the first [MAX_OPTIONS].
         * Labels and reasons go through [cleanText]. A blank label falls back to the id
         * and a blank `locked` reason becomes [lockedFallback] so a locked option always
         * says something.
         */
        fun fromSource(options: List<QualityOption>, lockedFallback: String): List<PaletteQualityOption> {
            if (options.isEmpty()) return emptyList()
            val out = ArrayList<PaletteQualityOption>(minOf(options.size, MAX_OPTIONS))
            val seen = HashSet<String>()
            for (o in options) {
                if (out.size >= MAX_OPTIONS) break
                val id = o.id
                if (id.isBlank() || !seen.add(id)) continue
                val label = cleanText(o.label).ifEmpty { cleanText(id) }
                val reason = o.locked?.let { cleanText(it).ifEmpty { lockedFallback } }
                out.add(PaletteQualityOption(id, label, reason))
            }
            return out
        }

        /**
         * Plugin text made safe to draw: control characters, broken surrogates and the
         * format characters that reorder or hide text (bidi marks, embeddings, overrides
         * and isolates, zero-width space, word joiner, BOM, interlinear annotation, the
         * language tag) are removed; whitespace and line breaks collapse to single spaces.
         * Format characters that only join or keep apart (ZWJ in an emoji sequence, ZWNJ
         * in Persian or Indic text) stay, as do characters newer than this Android's
         * Unicode tables. Anything past [maxCodePoints] is cut on a character (grapheme)
         * boundary and ends in 「…」.
         */
        @JvmStatic
        @JvmOverloads
        fun cleanText(s: String, maxCodePoints: Int = MAX_TEXT_CODE_POINTS): String {
            val sb = StringBuilder(s.length)
            var i = 0
            var lastSpace = true
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                    if (!lastSpace) sb.append(' ')
                    lastSpace = true
                    continue
                }
                when (Character.getType(cp).toByte()) {
                    Character.CONTROL, Character.SURROGATE -> continue
                    Character.FORMAT -> if (isHidingFormat(cp)) continue
                }
                sb.appendCodePoint(cp)
                lastSpace = false
            }
            val text = sb.toString().trim()
            return truncate(text, maxCodePoints)
        }

        /** Format characters (Cf) that change the order or visibility of the text around them. */
        private fun isHidingFormat(cp: Int): Boolean = when (cp) {
            0x061C, 0x180E, 0x200B, 0x200E, 0x200F, 0xFEFF, 0xE0001 -> true
            in 0x202A..0x202E, in 0x2060..0x2064, in 0x2066..0x206F, in 0xFFF9..0xFFFB -> true
            else -> false
        }

        /** Cuts [text] to at most [maxCodePoints] code points (「…」 included), never inside a character. */
        private fun truncate(text: String, maxCodePoints: Int): String {
            if (text.codePointCount(0, text.length) <= maxCodePoints) return text
            if (maxCodePoints <= 1) return ELLIPSIS
            val it = BreakIterator.getCharacterInstance(Locale.ROOT)
            it.setText(text)
            var end = 0
            var next = it.next()
            while (next != BreakIterator.DONE && text.codePointCount(0, next) <= maxCodePoints - 1) {
                end = next
                next = it.next()
            }
            return text.substring(0, end).trimEnd() + ELLIPSIS
        }

        private const val ELLIPSIS = "…"
    }
}

/** What the 清晰度 row shows. */
enum class QualityRowMode {
    /** The plugin has not answered yet (「读取中…」). */
    LOADING,
    /** The plugin returned no qualities (「片源没有提供清晰度选项」). */
    NONE,
    /** Exactly one quality, nothing to choose (「只有一种清晰度」). */
    SINGLE,
    /** Two or more qualities: a stepper. */
    STEPPER,
    /** The item could not be loaded, so nothing is known to choose from (「现在不能切换清晰度」). */
    UNAVAILABLE,
}

/**
 * Selection state of the palette's 清晰度 row. Lives on the palette worker inside
 * [PaletteController]; the main thread only sees it through posted updates.
 *
 * - [activeId] is the quality that is playing (as the plugin reported it).
 * - [pendingId] is a quality the viewer asked for that is not playing yet. It shows
 *   「即将切换」 while the choice settles and 「切换中」 once [applyingId] says the
 *   player started fetching it.
 * - [cursor] is a browse position used only for locked options: stepping onto a
 *   locked option shows it and its reason but requests nothing. It is dropped when
 *   the palette closes or the page changes, so the row always settles back on the
 *   playing (or pending) quality.
 */
class PaletteQualityState {
    var options: List<PaletteQualityOption> = emptyList()
        private set
    var known: Boolean = false
        private set
    var activeId: String? = null
        private set
    var defaultId: String? = null
        private set
    var pendingId: String? = null
        private set
    /** The pending quality the player is already fetching or swapping to, or null. */
    var applyingId: String? = null
        private set
    var cursor: Int = -1
        private set
    private var unavailable: Boolean = false

    /** Bumped on every change; [PaletteController.computeRenderHash] mixes it instead of walking the list. */
    var revision: Int = 0
        private set

    val mode: QualityRowMode
        get() = when {
            !known -> if (unavailable) QualityRowMode.UNAVAILABLE else QualityRowMode.LOADING
            options.isEmpty() -> QualityRowMode.NONE
            options.size == 1 -> QualityRowMode.SINGLE
            else -> QualityRowMode.STEPPER
        }

    val selectable: Boolean get() = mode == QualityRowMode.STEPPER

    /** The quality the row settles on: the one being switched to, else the playing one. */
    val targetId: String? get() = pendingId ?: activeId

    val isSwitching: Boolean get() = pendingId != null

    /** Index the stepper shows, or -1 when the playing quality is not in the list. */
    val shownIndex: Int
        get() = if (cursor in options.indices) cursor else indexOf(targetId)

    val shownOption: PaletteQualityOption? get() = options.getOrNull(shownIndex)

    /** The stepper shows the first option: ‹ is greyed out (no wrap-around). */
    val atStart: Boolean get() = selectable && shownIndex == 0

    /** The stepper shows the last option: › is greyed out (no wrap-around). */
    val atEnd: Boolean get() = selectable && shownIndex == options.lastIndex

    /** True while the stepper shows the option being switched to. */
    val shownIsPending: Boolean
        get() {
            val p = pendingId ?: return false
            return shownOption?.id == p
        }

    /** True while the shown pending option is being fetched or swapped to (「切换中」 rather than 「即将切换」). */
    val shownIsApplying: Boolean
        get() = shownIsPending && applyingId == pendingId

    /**
     * Reset goes back to the plugin's own default for this item. It is offered only
     * when that default is known, offered and unlocked, and not already the target.
     */
    val resetVisible: Boolean
        get() {
            if (!selectable) return false
            val d = defaultId ?: return false
            val o = options.firstOrNull { it.id == d } ?: return false
            return !o.locked && targetId != d
        }

    fun indexOf(id: String?): Int {
        if (id == null) return -1
        for (i in options.indices) if (options[i].id == id) return i
        return -1
    }

    /** Back to 「读取中…」 for a new item or a reload. */
    fun clear() {
        revision++
        options = emptyList()
        known = false
        activeId = null
        defaultId = null
        pendingId = null
        applyingId = null
        cursor = -1
        unavailable = false
    }

    /** The item failed to load and nothing is known about its qualities: 「现在不能切换清晰度」. */
    fun setUnavailable() {
        clear()
        unavailable = true
    }

    /** New options from a load or URL refresh. A pending choice survives if it is still offered. */
    fun set(options: List<PaletteQualityOption>, activeId: String?, defaultId: String?) {
        revision++
        this.options = options
        this.known = true
        this.unavailable = false
        this.activeId = activeId
        this.defaultId = defaultId
        val p = pendingId
        if (p != null) {
            val o = options.firstOrNull { it.id == p }
            if (o == null || o.locked || p == activeId) pendingId = null
        }
        if (pendingId == null) applyingId = null
        cursor = -1
    }

    /**
     * The player started fetching [id]. Ignored when the viewer has since picked
     * something else (that newer choice is on its way to the player and replaces this
     * one); with no pending choice on the row, [id] becomes the pending one, as when a
     * choice made during a swap runs after the swap lands.
     */
    fun markApplying(id: String): Boolean {
        if (!known || id == activeId) return false
        val p = pendingId
        if (p != null && p != id) return false
        if (p == id && applyingId == id) return false
        revision++
        pendingId = id
        applyingId = id
        return true
    }

    /**
     * A switch to [requestedId] finished (switched, failed or cancelled) and [activeId]
     * is playing. A newer pending choice is kept; [newOptions] replaces the list when
     * the switch brought a fresh one.
     */
    fun settle(requestedId: String?, activeId: String?, newOptions: List<PaletteQualityOption>?) {
        revision++
        if (newOptions != null) {
            options = newOptions
            known = true
        }
        this.activeId = activeId
        if (requestedId == null || pendingId == requestedId || pendingId == activeId) {
            pendingId = null
        }
        if (pendingId == null || applyingId == requestedId) applyingId = null
        if (cursor !in options.indices) cursor = -1
    }

    fun resetCursor(): Boolean {
        if (cursor < 0) return false
        cursor = -1
        revision++
        return true
    }

    /** Outcome of a step or reset on the row. */
    sealed class Step {
        /** Nothing changed (the row is not selectable). */
        data object None : Step()
        /** Already at the first / last option; the list does not wrap. */
        data object Limit : Step()
        /** Only the browse cursor moved (onto a locked option or back to the target). */
        data object Cursor : Step()
        /** Ask the player for [id]; [id] equal to the playing quality cancels a pending switch. */
        data class Request(val id: String) : Step()
    }

    /**
     * Steps through the options in the plugin's order and stops at both ends (no
     * wrap-around, so the order reads as a scale). From an unknown position (the
     * playing quality is not in the list) › starts at the first option and ‹ at the last.
     */
    fun step(steps: Int): Step {
        if (steps == 0 || !selectable) return Step.None
        val n = options.size
        val cur = shownIndex
        val next = if (cur < 0) {
            if (steps > 0) (steps - 1).coerceAtMost(n - 1) else (n + steps).coerceAtLeast(0)
        } else {
            (cur + steps).coerceIn(0, n - 1)
        }
        if (next == cur) return Step.Limit
        val o = options[next]
        revision++
        if (o.locked) {
            cursor = next
            return Step.Cursor
        }
        cursor = -1
        if (o.id == targetId) return Step.Cursor
        return choose(o.id)
    }

    /** Reset to the plugin default; see [resetVisible]. */
    fun reset(): Step {
        if (!resetVisible) return Step.None
        revision++
        cursor = -1
        return choose(defaultId!!)
    }

    private fun choose(id: String): Step {
        pendingId = if (id == activeId) null else id
        applyingId = null
        return Step.Request(id)
    }
}
