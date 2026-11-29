package com.limelight.local.audio

import com.limelight.local.audio.ChannelPlacement.BC
import com.limelight.local.audio.ChannelPlacement.BFC
import com.limelight.local.audio.ChannelPlacement.BFL
import com.limelight.local.audio.ChannelPlacement.BFR
import com.limelight.local.audio.ChannelPlacement.BL
import com.limelight.local.audio.ChannelPlacement.BR
import com.limelight.local.audio.ChannelPlacement.FC
import com.limelight.local.audio.ChannelPlacement.FL
import com.limelight.local.audio.ChannelPlacement.FLC
import com.limelight.local.audio.ChannelPlacement.FR
import com.limelight.local.audio.ChannelPlacement.FRC
import com.limelight.local.audio.ChannelPlacement.LFE
import com.limelight.local.audio.ChannelPlacement.LFE2
import com.limelight.local.audio.ChannelPlacement.SDL
import com.limelight.local.audio.ChannelPlacement.SDR
import com.limelight.local.audio.ChannelPlacement.SL
import com.limelight.local.audio.ChannelPlacement.SR
import com.limelight.local.audio.ChannelPlacement.STEREO_LEFT
import com.limelight.local.audio.ChannelPlacement.STEREO_RIGHT
import com.limelight.local.audio.ChannelPlacement.TBC
import com.limelight.local.audio.ChannelPlacement.TBL
import com.limelight.local.audio.ChannelPlacement.TBR
import com.limelight.local.audio.ChannelPlacement.TC
import com.limelight.local.audio.ChannelPlacement.TFC
import com.limelight.local.audio.ChannelPlacement.TFL
import com.limelight.local.audio.ChannelPlacement.TFR
import com.limelight.local.audio.ChannelPlacement.TSL
import com.limelight.local.audio.ChannelPlacement.TSR
import com.limelight.local.audio.ChannelPlacement.WL
import com.limelight.local.audio.ChannelPlacement.WR
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where FFmpeg's channels go before the stereo downmix, for every layout
 * FFmpeg 7.1.5 names (libavutil/channel_layout.c channel_layout_map), and
 * the level each channel reaches the headset at through placement and
 * [StereoDownmix] together, which must not depend on the layout.
 */
class ChannelPlacementTest {

    /** FFmpeg's named layouts as channel masks (AV_CH_LAYOUT_*). */
    private val layouts: Map<String, Long> = run {
        fun m(vararg ids: Int) = ids.fold(0L) { a, id -> a or (1L shl id) }
        val stereo = m(FL, FR)
        val surround = stereo or m(FC)
        val p50 = surround or m(SL, SR)
        val p51 = p50 or m(LFE)
        val p50b = surround or m(BL, BR)
        val p51b = p50b or m(LFE)
        val p22 = stereo or m(SL, SR)
        val p31 = surround or m(LFE)
        val p71 = p51 or m(BL, BR)
        val p512b = p51b or m(TFL, TFR)
        val p712 = p71 or m(TFL, TFR)
        val p714b = p712 or m(TBL, TBR)
        val oct = p50 or m(BL, BC, BR)
        linkedMapOf(
            "mono" to m(FC),
            "stereo" to stereo,
            "2.1" to (stereo or m(LFE)),
            "3.0" to surround,
            "3.0(back)" to (stereo or m(BC)),
            "4.0" to (surround or m(BC)),
            "quad" to (stereo or m(BL, BR)),
            "quad(side)" to p22,
            "3.1" to p31,
            "5.0" to p50b,
            "5.0(side)" to p50,
            "4.1" to (surround or m(BC, LFE)),
            "5.1" to p51b,
            "5.1(side)" to p51,
            "6.0" to (p50 or m(BC)),
            "6.0(front)" to (p22 or m(FLC, FRC)),
            "3.1.2" to (p31 or m(TFL, TFR)),
            "hexagonal" to (p50b or m(BC)),
            "6.1" to (p51 or m(BC)),
            "6.1(back)" to (p51b or m(BC)),
            "6.1(front)" to (p22 or m(FLC, FRC, LFE)),
            "7.0" to (p50 or m(BL, BR)),
            "7.0(front)" to (p50 or m(FLC, FRC)),
            "7.1" to p71,
            "7.1(wide)" to (p51b or m(FLC, FRC)),
            "7.1(wide-side)" to (p51 or m(FLC, FRC)),
            "5.1.2" to p512b,
            "octagonal" to oct,
            "cube" to (stereo or m(BL, BR, TFL, TFR, TBL, TBR)),
            "5.1.4" to (p512b or m(TBL, TBR)),
            "7.1.2" to p712,
            "7.1.4" to p714b,
            "7.2.3" to (p712 or m(TBC, LFE2)),
            "9.1.4" to (p714b or m(FLC, FRC)),
            "hexadecagonal" to (oct or m(WL, WR, TBL, TBR, TBC, TFC, TFL, TFR)),
            "downmix" to m(STEREO_LEFT, STEREO_RIGHT),
            "22.2" to (p714b or m(FLC, FRC, BC, LFE2, TFC, TC, TSL, TSR, TBC, BFC, BFL, BFR)),
        )
    }

    /** A native-order layout's channels, as FFmpeg lists them: by id. */
    private fun ids(mask: Long): IntArray = (0 until 64).filter { mask and (1L shl it) != 0L }.toIntArray()

    private fun ids(name: String) = ids(layouts.getValue(name))

    private val m3 = sqrt(0.5)

    /** What a layout's whole matrix is scaled by to keep its loudest slot within full scale. */
    private fun scale(ids: IntArray) = 1 / maxOf(1.0, ChannelPlacement.peakGain(ChannelPlacement.placement(ids), ids.size))

    /** Output slot of each input channel in a placement that only moves channels. */
    private fun slots(ids: IntArray): IntArray {
        val m = ChannelPlacement.matrix(ids)
        val out = m.size / ids.size
        return IntArray(ids.size) { i ->
            val nonZero = (0 until out).filter { m[it * ids.size + i] != 0.0 }
            assertEquals("channel $i goes to exactly one slot", 1, nonZero.size)
            assertEquals("at unity", 1.0, m[nonZero[0] * ids.size + i], 0.0)
            nonZero[0]
        }
    }

    /**
     * Channel i's weight in the left and right headset outputs, before the
     * downmix's output gain: placement, then [StereoDownmix.matrix].
     */
    private fun stereoWeights(ids: IntArray, i: Int): DoubleArray {
        val m = ChannelPlacement.matrix(ids)
        val out = m.size / ids.size
        if (out <= 2) {
            return DoubleArray(2) { side -> if (side < out) m[side * ids.size + i] else 0.0 }
        }
        val mix = StereoDownmix.matrix(out)!!
        return DoubleArray(2) { side -> (0 until out).sumOf { o -> mix[side][o] * m[o * ids.size + i] } }
    }

    @Test
    fun sixOneBackCentreAndSidesGoToTheirAndroidSlots() {
        // FFmpeg FL FR FC LFE BC SL SR -> Android FL FR FC LFE BL BR BC
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 6, 4, 5), slots(ids("6.1")))
        assertEquals(7, ChannelPlacement.outputChannelCount(ids("6.1")))
    }

    @Test
    fun everyLayoutWithASlotForEachChannelIsOnlyMoved() {
        // Output count and the slot of each of the layout's channels (in
        // FFmpeg's order): the Android layout is FL FR FC LFE BL BR, then BC
        // (7) or SL SR (8)
        val expected = linkedMapOf(
            "mono" to (1 to intArrayOf(0)),
            "stereo" to (2 to intArrayOf(0, 1)),
            "downmix" to (2 to intArrayOf(0, 1)),
            "2.1" to (6 to intArrayOf(0, 1, 3)),
            "3.0" to (3 to intArrayOf(0, 1, 2)),
            "3.0(back)" to (7 to intArrayOf(0, 1, 6)),
            "4.0" to (7 to intArrayOf(0, 1, 2, 6)),
            "quad" to (4 to intArrayOf(0, 1, 2, 3)),
            "quad(side)" to (4 to intArrayOf(0, 1, 2, 3)),
            "3.1" to (6 to intArrayOf(0, 1, 2, 3)),
            "5.0" to (5 to intArrayOf(0, 1, 2, 3, 4)),
            "5.0(side)" to (5 to intArrayOf(0, 1, 2, 3, 4)),
            "4.1" to (7 to intArrayOf(0, 1, 2, 3, 6)),
            "5.1" to (6 to intArrayOf(0, 1, 2, 3, 4, 5)),
            "5.1(side)" to (6 to intArrayOf(0, 1, 2, 3, 4, 5)),
            "6.0" to (7 to intArrayOf(0, 1, 2, 6, 4, 5)),
            "hexagonal" to (7 to intArrayOf(0, 1, 2, 4, 5, 6)),
            "6.1" to (7 to intArrayOf(0, 1, 2, 3, 6, 4, 5)),
            "6.1(back)" to (7 to intArrayOf(0, 1, 2, 3, 4, 5, 6)),
            "7.0" to (8 to intArrayOf(0, 1, 2, 4, 5, 6, 7)),
            "7.1" to (8 to intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)),
        )
        for ((name, e) in expected) {
            val ids = ids(name)
            assertEquals(name, e.first, ChannelPlacement.outputChannelCount(ids))
            assertArrayEquals(name, e.second, slots(ids))
        }
    }

    @Test
    fun androidLayoutsAsMediaCodecGivesThemAreLeftAlone() {
        val android = listOf(
            intArrayOf(FL, FR, FC),
            intArrayOf(FL, FR, BL, BR),
            intArrayOf(FL, FR, FC, BL, BR),
            intArrayOf(FL, FR, FC, LFE, BL, BR),
            intArrayOf(FL, FR, FC, LFE, BL, BR, BC),
            intArrayOf(FL, FR, FC, LFE, BL, BR, SL, SR),
        )
        for (ids in android) {
            assertArrayEquals(ids.contentToString(), IntArray(ids.size) { it }, slots(ids))
        }
    }

    /**
     * What each kind of channel should reach left and right at, before the
     * output gain: the downmix's coefficients, the same in every layout.
     * A surround is -3 dB to its side with one pair and -6 dB with two (so a
     * sound across both pairs is as loud as on one); a back centre -6 dB to
     * each side; channels without a slot of their own as the one they fold
     * into, height and bottom channels a further -3 dB.
     */
    private fun expectedWeights(ids: IntArray, id: Int): DoubleArray {
        val pairs = listOf(BL in ids || BR in ids, SL in ids || SR in ids || SDL in ids || SDR in ids).count { it }
        val surround = if (pairs == 2) 0.5 else m3
        val left = doubleArrayOf(1.0, 0.0)
        val right = doubleArrayOf(0.0, 1.0)
        val centre = doubleArrayOf(m3, m3)
        val backCentre = doubleArrayOf(0.5, 0.5)
        fun scaled(w: DoubleArray, f: Double) = DoubleArray(2) { w[it] * f }
        val sideSurround = if (pairs == 0) left else doubleArrayOf(surround, 0.0)
        val rightSurround = if (pairs == 0) right else doubleArrayOf(0.0, surround)
        return when (id) {
            FL, FLC, WL, STEREO_LEFT -> left
            FR, FRC, WR, STEREO_RIGHT -> right
            FC -> centre
            LFE, LFE2 -> doubleArrayOf(0.0, 0.0)
            BL, SL, SDL -> doubleArrayOf(surround, 0.0)
            BR, SR, SDR -> doubleArrayOf(0.0, surround)
            BC -> backCentre
            TFL, BFL -> scaled(left, m3)
            TFR, BFR -> scaled(right, m3)
            TFC, TC, BFC -> scaled(centre, m3)
            TBL, TSL -> scaled(sideSurround, m3)
            TBR, TSR -> scaled(rightSurround, m3)
            TBC -> scaled(backCentre, m3)
            else -> error("unexpected channel $id")
        }
    }

    @Test
    fun eachChannelReachesTheHeadsetAtItsLevelInEveryLayout() {
        for ((name, mask) in layouts) {
            val ids = ids(mask)
            if (name == "downmix" || ids.size == 1) continue
            for (i in ids.indices) {
                val actual = stereoWeights(ids, i)
                // Relative to each other the same in every layout; a folding one is quieter as a whole
                val expected = expectedWeights(ids, ids[i]).map { it * scale(ids) }.toDoubleArray()
                assertArrayEquals("$name channel ${ids[i]}", expected, actual, 1e-6)
            }
        }
    }

    @Test
    fun theCentreAndSurroundsOfEveryOnePairLayoutMatchFiveOne() {
        val five1 = ids("5.1")
        val centre = stereoWeights(five1, five1.indexOf(FC))
        val leftSurround = stereoWeights(five1, five1.indexOf(BL))
        for (name in listOf("3.0", "3.1", "4.0", "4.1", "5.0", "5.0(side)", "5.1(side)", "6.0", "6.1",
                "6.1(back)", "hexagonal", "7.1(wide)")) {
            val ids = ids(name)
            val k = scale(ids)
            assertArrayEquals(name, centre.map { it * k }.toDoubleArray(), stereoWeights(ids, ids.indexOf(FC)), 1e-9)
            val sl = ids.indexOfFirst { it == BL || it == SL }
            if (sl >= 0) assertArrayEquals(name, leftSurround.map { it * k }.toDoubleArray(), stereoWeights(ids, sl), 1e-9)
        }
    }

    @Test
    fun noSlotAddsUpToMoreThanFullScale() {
        for ((name, mask) in layouts) {
            val ids = ids(mask)
            val m = ChannelPlacement.matrix(ids)
            assertTrue(name, ChannelPlacement.peakGain(m, ids.size) <= 1 + 1e-12)
        }
        // Nor do the unnamed ones, which are only moved
        for (n in listOf(3, 6, 8, 12)) {
            assertEquals(1.0, ChannelPlacement.peakGain(ChannelPlacement.matrix(IntArray(n) { -1 }), n), 0.0)
        }
    }

    @Test
    fun aLayoutThatFoldsIsScaledAsAWholeAndTheRestAreNot() {
        // What the loudest slot adds up to before scaling: two whole channels in one
        // (FL + FLC, BL + BC, LFE + LFE2), or one and a height channel at -3 dB
        val folding = linkedMapOf(
            "6.0(front)" to 2.0, "7.0(front)" to 2.0, "6.1(front)" to 2.0, "7.1(wide)" to 2.0,
            "7.1(wide-side)" to 2.0, "octagonal" to 2.0, "7.2.3" to 2.0,
            "3.1.2" to 1 + m3, "5.1.2" to 1 + m3, "7.1.2" to 1 + m3, "5.1.4" to 1 + m3, "7.1.4" to 1 + m3,
            "cube" to 1 + m3, "9.1.4" to 2 + m3,
        )
        for ((name, peak) in folding) {
            val ids = ids(name)
            val placed = ChannelPlacement.placement(ids)
            assertEquals(name, peak, ChannelPlacement.peakGain(placed, ids.size), 1e-12)
            val m = ChannelPlacement.matrix(ids)
            for (k in m.indices) assertEquals("$name weight $k", placed[k] / peak, m[k], 1e-12)
            assertEquals(name, 1.0, ChannelPlacement.peakGain(m, ids.size), 1e-12)
        }
        // A few by hand: 7.1 wide's front slots are half FL, half FLC; 5.1.2's are FL and
        // TFL at 1 : 0.707, and its centre is scaled with them
        val wide = ids("7.1(wide)")
        val wideM = ChannelPlacement.matrix(wide)
        assertEquals(0.5, wideM[0 * wide.size + wide.indexOf(FL)], 1e-12)
        assertEquals(0.5, wideM[0 * wide.size + wide.indexOf(FLC)], 1e-12)
        assertEquals(0.5, wideM[2 * wide.size + wide.indexOf(FC)], 1e-12)
        val height = ids("5.1.2")
        val heightM = ChannelPlacement.matrix(height)
        assertEquals(1 / (1 + m3), heightM[0 * height.size + height.indexOf(FL)], 1e-12)
        assertEquals(m3 / (1 + m3), heightM[0 * height.size + height.indexOf(TFL)], 1e-12)
        assertEquals(1 / (1 + m3), heightM[2 * height.size + height.indexOf(FC)], 1e-12)
        val oct = ids("octagonal")
        val octM = ChannelPlacement.matrix(oct)
        assertEquals(0.5, octM[4 * oct.size + oct.indexOf(BL)], 1e-12)
        assertEquals(0.5, octM[4 * oct.size + oct.indexOf(BC)], 1e-12)
        // Every other named layout is placed at unity, exactly as decoded
        for ((name, mask) in layouts) {
            if (name in folding) continue
            val ids = ids(mask)
            if (ids.size > 8) continue // 22.2, hexadecagonal: folded further, checked above as a rule
            assertEquals(name, 1.0, scale(ids), 0.0)
            assertArrayEquals(name, ChannelPlacement.placement(ids), ChannelPlacement.matrix(ids), 0.0)
        }
    }

    @Test
    fun noLayoutOutputsMoreThanEightChannelsOrDropsANamedOne() {
        for ((name, mask) in layouts) {
            val ids = ids(mask)
            val m = ChannelPlacement.matrix(ids)
            val out = m.size / ids.size
            assertTrue(name, out in 1..ChannelPlacement.MAX_CHANNELS)
            assertEquals(name, 0, m.size % ids.size)
            for (i in ids.indices) {
                assertTrue("$name channel ${ids[i]} placed", (0 until out).any { m[it * ids.size + i] > 0 })
            }
        }
        assertEquals(8, ChannelPlacement.outputChannelCount(ids("22.2")))
        assertEquals(8, ChannelPlacement.outputChannelCount(ids("hexadecagonal")))
        assertEquals(6, ChannelPlacement.outputChannelCount(ids("5.1.4")))
    }

    @Test
    fun unnamedChannelsAreTakenAsAndroidOrderOrLeftOut() {
        // FFmpeg could not name any: assume Android's order, at most eight
        assertArrayEquals(IntArray(6) { it }, slots(IntArray(6) { -1 }))
        val twelve = ChannelPlacement.matrix(IntArray(12) { 0x300 })
        assertEquals(8 * 12, twelve.size)
        for (o in 0 until 8) for (i in 0 until 12) assertEquals(if (o == i) 1.0 else 0.0, twelve[o * 12 + i], 0.0)
        // Some named: the rest (unknown, ambisonic) have no position
        val mixed = intArrayOf(FL, FR, FC, 0x300, 0x400)
        val m = ChannelPlacement.matrix(mixed)
        val out = m.size / mixed.size
        assertEquals(3, out)
        for (o in 0 until out) {
            assertEquals(0.0, m[o * mixed.size + 3], 0.0)
            assertEquals(0.0, m[o * mixed.size + 4], 0.0)
        }
        assertEquals(0, ChannelPlacement.matrix(IntArray(0)).size)
    }

    // End to end, as the headset plays it: a tone on one channel through
    // placement (applied as swresample applies swr_set_matrix) and the real
    // StereoDownmix, measured at the output

    private fun placeAndMix(ids: IntArray, channel: Int, amplitude: Double, frames: Int): Pair<Double, Double> {
        val m = ChannelPlacement.matrix(ids)
        val n = ids.size
        val out = m.size / n
        val pcm = ByteBuffer.allocateDirect(frames * out * 2).order(ByteOrder.nativeOrder())
        for (f in 0 until frames) {
            val x = amplitude * sin(2 * PI * 1000.0 * f / 48_000)
            for (o in 0 until out) pcm.putShort(Math.round(m[o * n + channel] * x).toShort())
        }
        pcm.flip()
        val stereo = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        StereoDownmix(out, 48_000).process(pcm, stereo)
        stereo.flip()
        var l = 0.0
        var r = 0.0
        for (f in 0 until frames) {
            val a = stereo.short.toDouble()
            val b = stereo.short.toDouble()
            l += a * a
            r += b * b
        }
        return sqrt(l / frames) to sqrt(r / frames)
    }

    @Test
    fun theReviewersLayoutsPlayEachChannelAtTheFiveOneLevel() {
        val amplitude = 8000.0
        val rms = amplitude / sqrt(2.0) * StereoDownmix.OUTPUT_GAIN
        for (name in listOf("6.1", "7.0", "6.0", "4.1", "3.1", "hexagonal", "7.1(wide)", "5.0(side)",
                "quad(side)", "3.0(back)", "6.1(back)", "5.1", "4.0", "2.1", "7.1")) {
            val ids = ids(name)
            for (i in ids.indices) {
                val (l, r) = placeAndMix(ids, i, amplitude, 4800)
                val w = expectedWeights(ids, ids[i]).map { it * scale(ids) }
                // Within 0.1 dB of the coefficient (16-bit rounding)
                for ((got, want) in listOf(l to w[0] * rms, r to w[1] * rms)) {
                    if (want == 0.0) {
                        assertTrue("$name ch ${ids[i]} silent side: $got", got < 1.0)
                    } else {
                        assertTrue("$name ch ${ids[i]}: $got vs $want", abs(20 * kotlin.math.log10(got / want)) < 0.1)
                    }
                }
            }
        }
    }
}
