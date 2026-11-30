package com.limelight.local.dreamahost

/**
 * What the headset's renderer was started for. XrRenderer takes the stream's size and rate once, at start
 * (nativeInit), and plans the 逐帧 ring's memory from them (initDepthModel); the Mac's depth is wired in at
 * start too (the depth source factory). A later stream of the same player (a reconnect) that differs, or a
 * first stream that came without depth, cannot be followed without starting the renderer again, so the
 * player says so (log, notice, stats overlay) instead of showing it wrongly without a word.
 */
data class RendererPlan(
    val width: Int,
    val height: Int,
    val fps: Int,
    /** The user chose the Mac's depth. */
    val macSource: Boolean,
    /** The stream the renderer was started for carried the Mac's depth. */
    val hasDepth: Boolean,
    /** 逐帧 was chosen. */
    val exact: Boolean,
) {
    enum class Note {
        NONE,
        /** This stream's size or rate is not the one the renderer (and the 逐帧 ring) was started for. */
        STREAM_CHANGED,
        /** The Mac's depth came after start: the renderer was started without it and cannot use it. */
        DEPTH_LATE,
        /** 逐帧 and the Mac's depth were chosen, the stream at start had no depth: no ring was planned. */
        EXACT_NO_DEPTH,
    }

    /** What to tell the user about a stream of this size, rate and depth, shown by this renderer. */
    fun note(width: Int, height: Int, fps: Int, hasDepth: Boolean): Note = when {
        width != this.width || height != this.height || fps != this.fps -> Note.STREAM_CHANGED
        macSource && hasDepth && !this.hasDepth -> Note.DEPTH_LATE
        exact && macSource && !this.hasDepth -> Note.EXACT_NO_DEPTH
        else -> Note.NONE
    }

    /** The `depth3d:` log line for a note, null for NONE. */
    fun logLine(note: Note, width: Int, height: Int, fps: Int, hasDepth: Boolean): String? = when (note) {
        Note.NONE -> null
        Note.STREAM_CHANGED ->
            "stream is ${width}x$height@$fps (depth ${if (hasDepth) "on" else "off"}), the renderer was " +
                "started for ${this.width}x${this.height}@${this.fps}" +
                (if (exact && macSource && this.hasDepth) " and its depth gated ring planned for it" else "") +
                "; shown as started, exit and reconnect to follow the new stream"
        Note.DEPTH_LATE ->
            "the Mac's depth came after start (the first stream had none); the renderer was started " +
                "without it and keeps the headset's depth" + (if (exact) ", depth align exact not in place" else "") +
                "; exit and reconnect to use it"
        Note.EXACT_NO_DEPTH ->
            "depth align exact asked for, the stream at start carries no Mac depth; the gated ring is not planned " +
                "and frames are shown without waiting for depth"
    }

    /** A short form for the overlay, e.g. `1920×1080@60`. */
    fun shortForm(): String = shortForm(width, height, fps)

    companion object {
        fun shortForm(width: Int, height: Int, fps: Int): String = "$width×$height@$fps"
    }
}
