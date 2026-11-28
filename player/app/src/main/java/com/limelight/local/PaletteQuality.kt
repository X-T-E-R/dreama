package com.limelight.local

import com.limelight.local.media.QualityOption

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
        private val WHITESPACE = Regex("\\s+")

        /**
         * Maps the plugin's `qualities` to palette options, keeping the plugin's order.
         * Options with a blank id are dropped (they could never be requested), as are
         * repeated ids after the first. A blank label falls back to the id, line breaks
         * and runs of spaces collapse to one space, and a blank `locked` reason becomes
         * [lockedFallback] so a locked option always says something.
         */
        fun fromSource(options: List<QualityOption>, lockedFallback: String): List<PaletteQualityOption> {
            if (options.isEmpty()) return emptyList()
            val out = ArrayList<PaletteQualityOption>(options.size)
            val seen = HashSet<String>()
            for (o in options) {
                val id = o.id
                if (id.isBlank() || !seen.add(id)) continue
                val label = clean(o.label).ifEmpty { clean(id) }
                val reason = o.locked?.let { clean(it).ifEmpty { lockedFallback } }
                out.add(PaletteQualityOption(id, label, reason))
            }
            return out
        }

        private fun clean(s: String): String = s.trim().replace(WHITESPACE, " ")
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
}

/**
 * Selection state of the palette's 清晰度 row. Lives on the palette worker inside
 * [PaletteController]; the main thread only sees it through posted updates.
 *
 * - [activeId] is the quality that is playing (as the plugin reported it).
 * - [pendingId] is a quality the viewer asked for that is not playing yet.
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
    var cursor: Int = -1
        private set

    /** Bumped on every change; [PaletteController.computeRenderHash] mixes it instead of walking the list. */
    var revision: Int = 0
        private set

    val mode: QualityRowMode
        get() = when {
            !known -> QualityRowMode.LOADING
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

    /** True while the stepper shows the option being switched to. */
    val shownIsPending: Boolean
        get() {
            val p = pendingId ?: return false
            return shownOption?.id == p
        }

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
        cursor = -1
    }

    /** New options from a load or URL refresh. A pending choice survives if it is still offered. */
    fun set(options: List<PaletteQualityOption>, activeId: String?, defaultId: String?) {
        revision++
        this.options = options
        this.known = true
        this.activeId = activeId
        this.defaultId = defaultId
        val p = pendingId
        if (p != null) {
            val o = options.firstOrNull { it.id == p }
            if (o == null || o.locked || p == activeId) pendingId = null
        }
        cursor = -1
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
        /** Nothing changed (not selectable, or the step landed where it started). */
        data object None : Step()
        /** Only the browse cursor moved (onto a locked option or back to the target). */
        data object Cursor : Step()
        /** Ask the player for [id]; [id] equal to the playing quality cancels a pending switch. */
        data class Request(val id: String) : Step()
    }

    /** Wrap-around step like the 音轨 row. */
    fun step(steps: Int): Step {
        if (steps == 0 || !selectable) return Step.None
        val n = options.size
        val cur = shownIndex
        val next = if (cur < 0) {
            if (steps > 0) (steps - 1).mod(n) else steps.mod(n)
        } else {
            (cur + steps).mod(n)
        }
        if (next == cur) return Step.None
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
        return Step.Request(id)
    }
}
