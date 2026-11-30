package com.limelight.local

import com.limelight.binding.video.XrShared
import com.limelight.local.media.StereoHint
import java.util.Locale

/**
 * Immersive playback (VR180 / VR360 equirect) on the Kotlin side: how a round picture's two eyes
 * are packed, what the renderer is asked for, and what 自动 picks for a video from what is known
 * about it. The projection itself is a [StereoSourceFormat] ([StereoSourceFormat.VR180] and
 * [StereoSourceFormat.VR360]), so it is chosen, kept per video and reset like 左右 and 上下.
 * Pure Kotlin, so every rule here is checked under JVM tests.
 */

/** How a round picture's two eyes are packed in the frame (XrShared.IMMERSIVE_LAYOUT_*). */
enum class ImmersiveLayout(val nativeCode: Int) {
    /** One picture, both eyes see it */
    MONO(XrShared.IMMERSIVE_LAYOUT_MONO),
    /** Left eye in the left half, right eye in the right half */
    SBS(XrShared.IMMERSIVE_LAYOUT_SBS),
    /** Left eye in the top half, right eye in the bottom half */
    OU(XrShared.IMMERSIVE_LAYOUT_OU);

    companion object {
        @JvmStatic
        fun fromCode(code: Int): ImmersiveLayout? = entries.firstOrNull { it.nativeCode == code }
    }
}

/** What the renderer is asked to show: an XrShared.IMMERSIVE_PROJ_* code and the eyes' packing. */
data class ImmersiveMode(val projection: Int, val layout: ImmersiveLayout) {
    val isImmersive: Boolean get() = projection != XrShared.IMMERSIVE_PROJ_FLAT

    companion object {
        @JvmField
        val FLAT = ImmersiveMode(XrShared.IMMERSIVE_PROJ_FLAT, ImmersiveLayout.MONO)

        @JvmStatic
        fun of(format: StereoSourceFormat, layout: ImmersiveLayout): ImmersiveMode = when (format) {
            StereoSourceFormat.VR180 -> ImmersiveMode(XrShared.IMMERSIVE_PROJ_180, layout)
            StereoSourceFormat.VR360 -> ImmersiveMode(XrShared.IMMERSIVE_PROJ_360, layout)
            else -> FLAT
        }
    }
}

/**
 * What one piece of evidence says about a video's picture; null where it says nothing.
 * A round [format] from a name is one it names outright (`VR180`, `180x180`, `全景 360`), taken
 * unless the frame plainly is not such a picture ([SourceShape.framePlausible]). [weakFormat] is
 * a round projection named only by a number beside an eye packing (`Film_180_LR.mp4`,
 * `Concert 360° 3D TB`), taken only when the frame has that picture's own shape
 * ([SourceShape.frameFits]).
 */
data class SourceShapeClue(
    val format: StereoSourceFormat? = null,
    val layout: ImmersiveLayout? = null,
    val weakFormat: StereoSourceFormat? = null,
) {
    companion object {
        @JvmField
        val NONE = SourceShapeClue()
    }
}

/**
 * All that is known about a video's picture, gathered as it arrives: the container's own
 * spatial metadata (once the tracks are read), the plugin's or library's hint (at launch, or
 * once the plugin answers), the file's name, and the frame's size.
 */
data class SourceShapeInputs(
    val container: SourceShapeClue = SourceShapeClue.NONE,
    val hint: StereoHint = StereoHint.MONO,
    val name: SourceShapeClue = SourceShapeClue.NONE,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
) {
    fun withContainer(clue: SourceShapeClue): SourceShapeInputs = copy(container = clue)
    fun withHint(value: StereoHint?): SourceShapeInputs = copy(hint = value ?: StereoHint.MONO)
    fun withName(clue: SourceShapeClue): SourceShapeInputs = copy(name = clue)
    fun withFrame(width: Int, height: Int): SourceShapeInputs =
        if (width > 0 && height > 0) copy(frameWidth = width, frameHeight = height) else this

    companion object {
        @JvmField
        val EMPTY = SourceShapeInputs()
    }
}

/**
 * What 自动 picks for a video: the 片源, and for each round projection how its eyes are packed
 * (so choosing 180° or 360° by hand starts from the packing the file most likely has).
 */
data class SourceShapeDefaults(
    val format: StereoSourceFormat = StereoSourceFormat.AUTO,
    val layout180: ImmersiveLayout = ImmersiveLayout.SBS,
    val layout360: ImmersiveLayout = ImmersiveLayout.MONO,
) {
    fun layoutFor(format: StereoSourceFormat): ImmersiveLayout = when (format) {
        StereoSourceFormat.VR180 -> layout180
        StereoSourceFormat.VR360 -> layout360
        else -> ImmersiveLayout.MONO
    }
}

/** Strings for the immersive rows and notices, from strings_immersive.xml (Chinese defaults for tests). */
data class ImmersiveStrings(
    val source180: String = "180°",
    val source360: String = "360°",
    val rowLayout: String = "立体",
    val layoutMono: String = "单眼",
    val layoutSbs: String = "左右",
    val layoutOu: String = "上下",
    val strengthReason: String = "全景片按原片播放，不做 3D 转换",
    // The 3D tab's last row with the picture round the viewer: the headset's own sphere, or ours
    // for a headset that takes the sphere and shows nothing (GlobalPaletteSettings.immersiveOwnPass)
    val rowDisplay: String = "显示方式",
    val displayStandard: String = "标准",
    val displayCompat: String = "兼容",
    val displayHint: String = "画面异常？换一种显示方式试试",
    val screenReason: String = "全景片铺满四周，没有屏幕可调",
    val environmentReason: String = "全景片铺满四周，环境先收起",
    val danmakuHidden: String = "全景片不显示弹幕 · 这里的设置对所有片子生效",
    val toastDanmakuHidden: String = "全景片不显示弹幕",
    // The 舒适 tab in the 屏幕 tab's place (ImmersiveComfort.kt)
    val comfort: ImmersiveComfortStrings = ImmersiveComfortStrings(),
)

object SourceShape {

    /**
     * What 自动 picks. The 片源, strongest evidence first:
     *  1. the container's projection (MP4 `sv3d`/`proj`/`equi`, a Matroska ProjectionPrivate);
     *  2. the plugin's or library's round hint (VR180 / VR360);
     *  3. a round projection named outright in the file's name (`VR180`, `180x180`, `全景 360`,
     *     `panorama 360`), unless the frame is known and plainly no such picture (a 16:9 frame
     *     is no 360, [framePlausible]);
     *  4. a `180` / `360` / `360°` / `180度` in the name beside an eye packing or a `3D`
     *     (`_180_LR`, `360_TB`, `sbs180`, `180 3D`), only when the frame is known and has the
     *     shape such a picture has ([frameFits]); a number with nothing beside it (`My 180 Days`,
     *     `人生180度大转弯`, `Room 360`, `小米SU7 360度无死角展示`) says nothing;
     *  5. the plugin's or library's flat hint (左右 / 上下);
     *  6. the container's stereo mode with no projection (MP4 `st3d`, Matroska StereoMode);
     *  7. a flat 3D packing named in the file's name (`HSBS`, `3D.HOU` ...); a round projection
     *     the frame turned down leaves no flat packing behind;
     *  8. otherwise 自动转换 (AUTO).
     * A name's round projection goes above a flat hint because a site that tags a VR180 film
     * only as 左右 is common, and a name that says `VR180` (or a `180_LR` in a 2:1 frame) is
     * never a flat film's.
     * The eyes' packing of each round projection: the container's stereo mode, else the flat
     * hint's, else the name's, else the frame's shape, else 左右 for a 180 (nearly every VR180
     * is stereo) and 单眼 for a 360. A choice the viewer made for the video goes over all of
     * this, in the palette.
     */
    @JvmStatic
    fun resolve(inputs: SourceShapeInputs): SourceShapeDefaults {
        val hint = fromHint(inputs.hint)
        val w = inputs.frameWidth
        val h = inputs.frameHeight
        val format = inputs.container.format?.takeIf { it.isImmersive }
            ?: hint.format?.takeIf { it.isImmersive }
            ?: inputs.name.format?.takeIf { it.isImmersive && framePlausible(it, w, h) }
            ?: inputs.name.weakFormat?.takeIf { frameFits(it, w, h) }
            ?: hint.format
            ?: inputs.container.layout?.let(::flatFormatFor)
            ?: inputs.name.format?.takeIf { !it.isImmersive }
            ?: StereoSourceFormat.AUTO
        return SourceShapeDefaults(
            format = format,
            layout180 = layoutFor(StereoSourceFormat.VR180, inputs, hint),
            layout360 = layoutFor(StereoSourceFormat.VR360, inputs, hint),
        )
    }

    private fun layoutFor(format: StereoSourceFormat, inputs: SourceShapeInputs, hint: SourceShapeClue): ImmersiveLayout =
        inputs.container.layout
            ?: hint.format?.let(::flatLayoutFor)
            ?: inputs.name.layout
            ?: layoutFromAspect(format, inputs.frameWidth, inputs.frameHeight)
            ?: if (format == StereoSourceFormat.VR180) ImmersiveLayout.SBS else ImmersiveLayout.MONO

    private fun flatLayoutFor(format: StereoSourceFormat): ImmersiveLayout? = when (format) {
        StereoSourceFormat.SBS -> ImmersiveLayout.SBS
        StereoSourceFormat.OU -> ImmersiveLayout.OU
        else -> null
    }

    /**
     * Whether a whole frame has a round picture's shape: for a 180 one 1:1 eye, two side by
     * side (2:1) or stacked (1:2); for a 360 one 2:1 eye, two stacked (1:1) or side by side
     * (4:1). A 16:9 frame fits neither, so a bare number in a flat film's name is left alone.
     */
    @JvmStatic
    fun frameFits(format: StereoSourceFormat, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val a = width.toFloat() / height.toFloat()
        fun near(target: Float) = a >= target * 0.95f && a <= target * 1.05f
        return when (format) {
            StereoSourceFormat.VR180 -> near(1f) || near(2f) || near(0.5f)
            StereoSourceFormat.VR360 -> near(2f) || near(1f) || near(4f)
            else -> false
        }
    }

    /**
     * Whether a frame could be a round picture a name calls one outright: true while the size is
     * not known. A 180 is anything from two eyes stacked (1:2) to two side by side (2:1), a 16:9
     * squeeze between; a 360 is 2:1, 1:1 or 4:1 within 8%, so a 16:9 frame named `全景` or
     * `360度全景` (a car turned round on a flat screen) stays flat.
     */
    @JvmStatic
    fun framePlausible(format: StereoSourceFormat, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return true
        val a = width.toFloat() / height.toFloat()
        fun near(target: Float) = a >= target * 0.92f && a <= target * 1.08f
        return when (format) {
            StereoSourceFormat.VR180 -> a in 0.45f..2.25f
            StereoSourceFormat.VR360 -> near(2f) || near(1f) || near(4f)
            else -> false
        }
    }

    private fun flatFormatFor(layout: ImmersiveLayout): StereoSourceFormat? = when (layout) {
        ImmersiveLayout.SBS -> StereoSourceFormat.SBS
        ImmersiveLayout.OU -> StereoSourceFormat.OU
        ImmersiveLayout.MONO -> null
    }

    /** A plugin's or library's hint. MV-HEVC and plain 2D say nothing the picture can use. */
    @JvmStatic
    fun fromHint(hint: StereoHint?): SourceShapeClue = when (hint) {
        StereoHint.VR180 -> SourceShapeClue(format = StereoSourceFormat.VR180)
        StereoHint.VR360 -> SourceShapeClue(format = StereoSourceFormat.VR360)
        StereoHint.SBS -> SourceShapeClue(format = StereoSourceFormat.SBS)
        StereoHint.OU -> SourceShapeClue(format = StereoSourceFormat.OU)
        StereoHint.MONO, StereoHint.MVHEVC, null -> SourceShapeClue.NONE
    }

    /** A [StereoHint] carried in an Intent extra by its name; anything else is no hint. */
    @JvmStatic
    fun hintFromName(name: String?): StereoHint =
        StereoHint.entries.firstOrNull { it.name == name } ?: StereoHint.MONO

    // ---- Container metadata (Media3 Format.projectionData / Format.stereoMode) ----

    // C.STEREO_MODE_* (androidx.media3.common.C)
    private const val STEREO_MODE_MONO = 0
    private const val STEREO_MODE_TOP_BOTTOM = 1
    private const val STEREO_MODE_LEFT_RIGHT = 2

    /**
     * The container's own say, from Media3's [projectionData] (an MP4 `proj` box with its header,
     * or a Matroska ProjectionPrivate) and [stereoMode] (C.STEREO_MODE_*, -1 when absent).
     * Cube maps and meshes are not taken: they give no projection, and only the stereo mode counts.
     */
    @JvmStatic
    fun fromContainer(projectionData: ByteArray?, stereoMode: Int): SourceShapeClue {
        val layout = when (stereoMode) {
            STEREO_MODE_MONO -> ImmersiveLayout.MONO
            STEREO_MODE_TOP_BOTTOM -> ImmersiveLayout.OU
            STEREO_MODE_LEFT_RIGHT -> ImmersiveLayout.SBS
            else -> null
        }
        val format = projectionData?.let(::projectionFromData)
        return if (format == null && layout == null) SourceShapeClue.NONE else SourceShapeClue(format, layout)
    }

    /** VR180 or VR360 from projection data, or null for anything else or anything unreadable. */
    @JvmStatic
    fun projectionFromData(data: ByteArray): StereoSourceFormat? {
        if (data.size >= 8 && fourcc(data, 4) == "proj") {
            val end = minOf(u32(data, 0), data.size.toLong()).toInt()
            var pos = 8
            while (pos + 8 <= end) {
                val size = u32(data, pos)
                if (size < 8 || pos + size > end) return null
                when (fourcc(data, pos + 4)) {
                    "equi" -> return equirectSpan(data, pos + 8, size.toInt() - 8)
                    "cbmp", "mshp" -> return null
                }
                pos += size.toInt()
            }
            return null
        }
        // Matroska's ProjectionPrivate for an equirect is the payload of an MP4 `equi` box
        // (Media3 drops the ProjectionType itself; a cube map's private data is 12 bytes and a
        // mesh's far longer, so 20 bytes is an equirect's)
        return if (data.size == EQUI_PAYLOAD) equirectSpan(data, 0, data.size) else null
    }

    private const val EQUI_PAYLOAD = 20

    /**
     * An `equi` payload: version and flags, then how much of the full equirect the frame leaves
     * off its top, bottom, left and right, each a 0.32 fixed-point fraction. The frame covers
     * 360° × (1 - left - right) across: about 360° is a VR360, about 180° a VR180.
     */
    private fun equirectSpan(data: ByteArray, off: Int, len: Int): StereoSourceFormat? {
        if (len < EQUI_PAYLOAD || off + EQUI_PAYLOAD > data.size) return null
        val top = u32(data, off + 4) / TWO_32
        val bottom = u32(data, off + 8) / TWO_32
        val left = u32(data, off + 12) / TWO_32
        val right = u32(data, off + 16) / TWO_32
        if (top + bottom >= 1.0 || left + right >= 1.0) return null
        val across = 360.0 * (1.0 - left - right)
        return when {
            across >= 300.0 -> StereoSourceFormat.VR360
            across in 150.0..210.0 -> StereoSourceFormat.VR180
            else -> null
        }
    }

    private const val TWO_32 = 4294967296.0

    private fun u32(d: ByteArray, at: Int): Long =
        ((d[at].toLong() and 0xFF) shl 24) or ((d[at + 1].toLong() and 0xFF) shl 16) or
            ((d[at + 2].toLong() and 0xFF) shl 8) or (d[at + 3].toLong() and 0xFF)

    private fun fourcc(d: ByteArray, at: Int): String =
        String(charArrayOf(d[at].toInt().toChar(), d[at + 1].toInt().toChar(),
            d[at + 2].toInt().toChar(), d[at + 3].toInt().toChar()))

    // ---- File names ----

    private val TOKEN_SPLIT = Regex("[^a-z0-9°度]+")
    // 180° / 180度 / VR180 / 180x180, with a packing run on (vr180sbs, 180sbs; 180_lr is two
    // tokens). Groups: the vr, the number, the x180, the packing. A vr or an x180 names the
    // projection outright; the number alone or with a degree sign does not
    private val PROJ_TOKEN = Regex("^(vr)?(180|360)(x(?:180|360))?(?:°|度)?(sbs|lr|hsbs|fsbs|3dh|tb|ou|tab|3dv|mono)?$")
    // The packing first: sbs180, lr360, tb360
    private val PROJ_TOKEN_REV = Regex("^(sbs|lr|tb|ou|3dh|3dv)(180|360)$")
    // Lens shapes this player does not unwrap: such a 180 is not taken for an equirect
    private val FISHEYE_TOKEN = Regex("^(?:fisheye\\d*|mkx\\d+|vrca\\d+|rf52)$")
    // A flat 3D packing that means nothing else in a name
    private val STRONG_SBS = setOf("sbs", "hsbs", "fsbs", "halfsbs", "fullsbs", "3dh")
    private val STRONG_OU = setOf("hou", "fou", "halfou", "fullou", "htab", "3dv")
    // Short or common words that are a packing only next to a projection or a "3D"
    private val WEAK_SBS = setOf("lr")
    private val WEAK_OU = setOf("tb", "ou", "tab")

    // Words that make a 180 / 360 beside them a projection named outright
    private val ROUND_WORDS = setOf("vr", "equirect", "equirectangular", "erp", "panorama", "pano", "spherical")

    /**
     * What the file's name (or its title, for a source that has no file name) says. Several
     * names may be given: a round projection in any of them wins over a flat packing, and
     * otherwise the first that says something wins it, likewise a packing.
     */
    @JvmStatic
    fun fromNames(vararg names: String?): SourceShapeClue {
        var format: StereoSourceFormat? = null
        var layout: ImmersiveLayout? = null
        var weak: StereoSourceFormat? = null
        for (n in names) {
            if (n.isNullOrBlank()) continue
            val c = fromName(n)
            if (format == null || (!format.isImmersive && c.format?.isImmersive == true)) {
                format = c.format ?: format
            }
            if (layout == null) layout = c.layout
            if (weak == null) weak = c.weakFormat
        }
        return if (format == null && layout == null && weak == null) SourceShapeClue.NONE
        else SourceShapeClue(format, layout, weak)
    }

    @JvmStatic
    fun fromName(name: String): SourceShapeClue {
        // The extension is a token like any other: none of them means anything here
        val tokens = name.lowercase(Locale.ROOT)
            .split(TOKEN_SPLIT)
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return SourceShapeClue.NONE
        // VR180, 180x180: the projection named outright
        var named: StereoSourceFormat? = null
        // 180, 360°, 180度, 180sbs, sbs180: a number that may be a projection, or a title's
        // "180 days", "360度无死角"
        var number: StereoSourceFormat? = null
        // A packing run onto the number (vr180sbs, sbs180)
        var fused: ImmersiveLayout? = null
        var packing: ImmersiveLayout? = null
        var weakPacking: ImmersiveLayout? = null
        var says3d = false
        var saysRound = name.contains("全景")
        var fisheye = false
        fun take(p: ImmersiveLayout?) {
            if (p != null && packing == null) packing = p
        }
        for ((i, t) in tokens.withIndex()) {
            if (FISHEYE_TOKEN.matches(t)) {
                fisheye = true
                continue
            }
            if (t == "3d") {
                says3d = true
                continue
            }
            if (t in ROUND_WORDS) {
                saysRound = true
                continue
            }
            val m = PROJ_TOKEN.matchEntire(t)
            if (m != null) {
                val p = projectionOf(m.groupValues[2])
                if (m.groupValues[1].isNotEmpty() || m.groupValues[3].isNotEmpty()) {
                    if (named == null) named = p
                } else if (number == null) {
                    number = p
                }
                if (fused == null) fused = packingOf(m.groupValues[4])
                continue
            }
            val r = PROJ_TOKEN_REV.matchEntire(t)
            if (r != null) {
                if (number == null) number = projectionOf(r.groupValues[2])
                if (fused == null) fused = packingOf(r.groupValues[1])
                continue
            }
            when {
                t in STRONG_SBS -> take(ImmersiveLayout.SBS)
                t in STRONG_OU -> take(ImmersiveLayout.OU)
                t == "mono" -> if (weakPacking == null) weakPacking = ImmersiveLayout.MONO
                t in WEAK_SBS -> if (weakPacking == null) weakPacking = ImmersiveLayout.SBS
                t in WEAK_OU -> if (weakPacking == null) weakPacking = ImmersiveLayout.OU
                // "side by side", "top bottom", "top and bottom", "over under"
                t == "side" && tokens.getOrNull(i + 1) == "by" && tokens.getOrNull(i + 2) == "side" ->
                    take(ImmersiveLayout.SBS)
                t == "top" && (tokens.getOrNull(i + 1) == "bottom" ||
                    (tokens.getOrNull(i + 1) == "and" && tokens.getOrNull(i + 2) == "bottom")) ->
                    take(ImmersiveLayout.OU)
                t == "over" && tokens.getOrNull(i + 1) == "under" -> take(ImmersiveLayout.OU)
            }
        }
        // A number beside a word that says round (VR 360, 全景 360, panorama 360) is named
        // outright; beside an eye packing or a 3D (_180_LR, 360_TB, sbs180, 180_3D) it is left to
        // the frame's shape; alone it is a title's number and says nothing
        var projection: StereoSourceFormat? = named ?: number?.takeIf { saysRound }
        var weakFormat: StereoSourceFormat? =
            if (projection == null && number != null &&
                (fused != null || packing != null || weakPacking != null || says3d)) number else null
        if (fisheye && (projection == StereoSourceFormat.VR180 || weakFormat == StereoSourceFormat.VR180)) {
            // TODO(fisheye): a fisheye VR180 wants a lens model per camera; until then it is
            // left to the viewer rather than unwrapped as an equirect, which it is not
            projection = null
            weakFormat = null
        }
        val round = projection != null || weakFormat != null
        // A flat film's packing: a packing word, or a short one beside a "3D"; a round picture's
        // also the one on its number or a short word beside it
        val flatLayout = packing ?: weakPacking?.takeIf { says3d }
        val layout = if (round) fused ?: packing ?: weakPacking else flatLayout
        val format = projection ?: when (flatLayout) {
            ImmersiveLayout.SBS -> StereoSourceFormat.SBS
            ImmersiveLayout.OU -> StereoSourceFormat.OU
            else -> null
        }
        // MONO says something only about a round picture's packing
        val keptLayout = if (!round && layout == ImmersiveLayout.MONO) null else layout
        return if (format == null && keptLayout == null && weakFormat == null) SourceShapeClue.NONE
        else SourceShapeClue(format, keptLayout, weakFormat)
    }

    private fun projectionOf(digits: String): StereoSourceFormat =
        if (digits == "360") StereoSourceFormat.VR360 else StereoSourceFormat.VR180

    private fun packingOf(token: String): ImmersiveLayout? = when (token) {
        "sbs", "lr", "hsbs", "fsbs", "3dh" -> ImmersiveLayout.SBS
        "tb", "ou", "tab", "3dv" -> ImmersiveLayout.OU
        "mono" -> ImmersiveLayout.MONO
        else -> null
    }

    /**
     * The packing a round picture most likely has, from the whole frame's shape: two 1:1 halves
     * side by side for a 180 (2:1, or squeezed into 16:9), a 1:1 for one eye, two 2:1 halves
     * stacked for a 360 (1:1), one 2:1 for a single eye. Null when the size is not known.
     */
    @JvmStatic
    fun layoutFromAspect(format: StereoSourceFormat, width: Int, height: Int): ImmersiveLayout? {
        if (width <= 0 || height <= 0) return null
        val a = width.toFloat() / height.toFloat()
        return when (format) {
            StereoSourceFormat.VR180 -> when {
                a >= 1.5f -> ImmersiveLayout.SBS
                a <= 0.75f -> ImmersiveLayout.OU
                else -> ImmersiveLayout.MONO
            }
            StereoSourceFormat.VR360 -> when {
                a >= 3.0f -> ImmersiveLayout.SBS
                a <= 1.4f -> ImmersiveLayout.OU
                else -> ImmersiveLayout.MONO
            }
            else -> null
        }
    }
}

/**
 * One video's [SourceShapeInputs], filled in from whichever thread learns something (the
 * launch, the session's own probe, the plugin, the tracks). Whoever applies the result reads
 * [current] when it runs, so of two updates racing the later always wins.
 */
class SourceShapeTracker {
    private val lock = Any()

    @Volatile
    var inputs: SourceShapeInputs = SourceShapeInputs.EMPTY
        private set

    /** Which video [inputs] are of: a lookup that finishes late says so ([update]) */
    @Volatile
    var video: Int = 0
        private set

    /** A new video: what is known at its launch */
    fun reset(start: SourceShapeInputs): SourceShapeDefaults = synchronized(lock) {
        video++
        inputs = start
        SourceShape.resolve(start)
    }

    /** More is known; returns what 自动 now picks, or null when nothing changed */
    fun update(change: (SourceShapeInputs) -> SourceShapeInputs): SourceShapeDefaults? =
        update(video, change)

    /** As [update], for the video [forVideo] only: nothing when another has started since */
    fun update(forVideo: Int, change: (SourceShapeInputs) -> SourceShapeInputs): SourceShapeDefaults? = synchronized(lock) {
        if (forVideo != video) return null
        val next = change(inputs)
        if (next == inputs) return null
        val before = SourceShape.resolve(inputs)
        inputs = next
        val after = SourceShape.resolve(next)
        if (after == before) null else after
    }

    fun current(): SourceShapeDefaults = SourceShape.resolve(inputs)
}
