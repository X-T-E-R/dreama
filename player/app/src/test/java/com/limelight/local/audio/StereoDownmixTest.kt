package com.limelight.local.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

class StereoDownmixTest {

    private val rate = 48_000
    private val m3 = StereoDownmix.MINUS_3DB
    private val gain = StereoDownmix.OUTPUT_GAIN
    private val limit = (StereoDownmix.LIMIT * 32768f).roundToInt()

    /** frames of [channels]-channel 16-bit PCM, sample(frame, channel) each. */
    private fun pcm(frames: Int, channels: Int, sample: (Int, Int) -> Int): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (f in 0 until frames) for (c in 0 until channels) b.putShort(sample(f, c).toShort())
        b.flip()
        return b
    }

    /** Mixes and returns the output as (left, right) pairs. */
    private fun mix(mix: StereoDownmix, input: ByteBuffer): Array<IntArray> {
        val frames = input.remaining() / 2
        val out = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        val n = mix.process(input, out)
        out.flip()
        return Array(n) { intArrayOf(out.short.toInt(), out.short.toInt()) }
    }

    private fun one(channels: Int, channel: Int, value: Int, frames: Int = 64): Array<IntArray> =
        mix(StereoDownmix(channels, rate), pcm(frames, channels) { _, c -> if (c == channel) value else 0 })

    private fun near(expected: Float, actual: Int) =
        assertEquals("expected about $expected, got $actual", expected.roundToInt().toDouble(), actual.toDouble(), 1.0)

    @Test
    fun mixesThreeToEightChannelsAndPassesTheRest() {
        for (n in listOf(0, 1, 2, 9, 12)) {
            assertFalse("$n", StereoDownmix.mixes(n))
            assertNull("$n", StereoDownmix.matrix(n))
        }
        for (n in 3..8) {
            assertTrue("$n", StereoDownmix.mixes(n))
            val m = StereoDownmix.matrix(n)
            assertNotNull(m)
            assertEquals(2, m!!.size)
            assertEquals(n, m[0].size)
            assertEquals(n, m[1].size)
            // Front left only left, front right only right, in every layout
            assertEquals(1f, m[0][0])
            assertEquals(0f, m[1][0])
            assertEquals(0f, m[0][1])
            assertEquals(1f, m[1][1])
        }
    }

    @Test
    fun fiveOneMatrixIsLoRo() {
        val m = StereoDownmix.matrix(6)!!
        //                     FL  FR  FC  LFE BL  BR
        assertArrayEquals(floatArrayOf(1f, 0f, m3, 0f, m3, 0f), m[0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, m3, 0f, 0f, m3), m[1], 1e-6f)
    }

    @Test
    fun everyLayoutRoutesItsChannels() {
        // 3.0  FL FR FC
        assertArrayEquals(floatArrayOf(1f, 0f, m3), StereoDownmix.matrix(3)!![0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, m3), StereoDownmix.matrix(3)!![1], 1e-6f)
        // 4.0  FL FR BL BR: no centre, the back pair to its side
        assertArrayEquals(floatArrayOf(1f, 0f, m3, 0f), StereoDownmix.matrix(4)!![0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, 0f, m3), StereoDownmix.matrix(4)!![1], 1e-6f)
        // 5.0  FL FR FC BL BR
        assertArrayEquals(floatArrayOf(1f, 0f, m3, m3, 0f), StereoDownmix.matrix(5)!![0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, m3, 0f, m3), StereoDownmix.matrix(5)!![1], 1e-6f)
        // 6.1  FL FR FC LFE BL BR BC: the back centre to both at -6 dB
        assertArrayEquals(floatArrayOf(1f, 0f, m3, 0f, m3, 0f, 0.5f), StereoDownmix.matrix(7)!![0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, m3, 0f, 0f, m3, 0.5f), StereoDownmix.matrix(7)!![1], 1e-6f)
        // 7.1  FL FR FC LFE BL BR SL SR: each surround pair at -6 dB
        assertArrayEquals(floatArrayOf(1f, 0f, m3, 0f, 0.5f, 0f, 0.5f, 0f), StereoDownmix.matrix(8)!![0], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, m3, 0f, 0f, 0.5f, 0f, 0.5f), StereoDownmix.matrix(8)!![1], 1e-6f)
    }

    @Test
    fun centreReachesBothSidesEquallyAtMinus3dB() {
        for (n in listOf(3, 5, 6, 7, 8)) {
            val out = one(n, 2, 10_000)
            for (f in out) {
                assertEquals("$n channels", f[0], f[1])
                near(10_000 * m3 * gain, f[0])
            }
        }
    }

    @Test
    fun lfeIsLeftOut() {
        for (n in 6..8) {
            for (f in one(n, 3, 30_000)) {
                assertEquals(0, f[0])
                assertEquals(0, f[1])
            }
        }
    }

    @Test
    fun frontChannelsStayOnTheirSide() {
        for (n in 3..8) {
            for (f in one(n, 0, 10_000)) {
                near(10_000 * gain, f[0])
                assertEquals(0, f[1])
            }
            for (f in one(n, 1, -10_000)) {
                assertEquals(0, f[0])
                near(-10_000 * gain, f[1])
            }
        }
    }

    @Test
    fun surroundsGoToTheirSide() {
        for (f in one(6, 4, 10_000)) {
            near(10_000 * m3 * gain, f[0])
            assertEquals(0, f[1])
        }
        for (f in one(6, 5, 10_000)) {
            assertEquals(0, f[0])
            near(10_000 * m3 * gain, f[1])
        }
    }

    @Test
    fun aSoundAcrossBothSevenOnePairsIsAsLoudAsOnOneFiveOnePair() {
        val a = 10_000
        val fiveOne = one(6, 4, a)[0][0]
        // Constant power panned between back left and side left
        val split = (a * m3).roundToInt()
        val sevenOne = mix(StereoDownmix(8, rate), pcm(64, 8) { _, c -> if (c == 4 || c == 6) split else 0 })[0][0]
        assertEquals(fiveOne.toDouble(), sevenOne.toDouble(), 2.0)
    }

    @Test
    fun fullScaleOnEveryChannelNeverPassesTheLimit() {
        for (n in 3..8) {
            for (sign in listOf(1, -1)) {
                val loud = pcm(rate, n) { _, _ -> if (sign > 0) Short.MAX_VALUE.toInt() else Short.MIN_VALUE.toInt() }
                val mix = StereoDownmix(n, rate)
                for (f in mix(mix, loud)) {
                    assertTrue("$n ch: ${f[0]}", abs(f[0]) <= limit)
                    assertTrue("$n ch: ${f[1]}", abs(f[1]) <= limit)
                }
                assertTrue(mix.gain() < 1f)
            }
        }
    }

    @Test
    fun noiseOnEveryChannelNeverPassesTheLimit() {
        val rnd = java.util.Random(7)
        val mix = StereoDownmix(8, rate)
        val out = mix(mix, pcm(rate, 8) { _, _ -> rnd.nextInt(65_536) - 32_768 })
        for (f in out) {
            assertTrue(abs(f[0]) <= limit)
            assertTrue(abs(f[1]) <= limit)
        }
    }

    @Test
    fun limiterRecoversAfterTheLoudPart() {
        val mix = StereoDownmix(6, rate)
        mix(mix, pcm(rate / 2, 6) { _, _ -> Short.MAX_VALUE.toInt() })
        val held = mix.gain()
        assertTrue(held < 0.6f)
        // A quiet front left for one second, more than six release time constants
        val quiet = mix(mix, pcm(rate, 6) { _, c -> if (c == 0) 1_000 else 0 })
        assertTrue(quiet[0][0] < (1_000 * gain).roundToInt())
        assertEquals(1f, mix.gain(), 0.01f)
        near(1_000 * gain, quiet.last()[0])
    }

    @Test
    fun resetGoesBackToUnityGain() {
        val mix = StereoDownmix(6, rate)
        mix(mix, pcm(1_000, 6) { _, _ -> Short.MAX_VALUE.toInt() })
        assertTrue(mix.gain() < 1f)
        mix.reset()
        assertEquals(1f, mix.gain())
        near(1_000 * gain, mix(mix, pcm(4, 6) { _, c -> if (c == 0) 1_000 else 0 })[0][0])
    }

    @Test
    fun processTakesWholeFramesOnly() {
        val mix = StereoDownmix(6, rate)
        val input = ByteBuffer.allocateDirect(10 * 12 + 5).order(ByteOrder.nativeOrder())
        input.limit(input.capacity())
        val out = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
        assertEquals(10, mix.process(input, out))
        assertEquals(120, input.position())
        assertEquals(40, out.position())
    }

    @Test
    fun processStopsWhenTheOutputIsFull() {
        val mix = StereoDownmix(6, rate)
        val input = pcm(10, 6) { _, _ -> 0 }
        val out = ByteBuffer.allocateDirect(4 * 3).order(ByteOrder.nativeOrder())
        assertEquals(3, mix.process(input, out))
        assertEquals(3 * 12, input.position())
    }

    @Test
    fun matchesAndRejects() {
        val mix = StereoDownmix(8, 44_100)
        assertTrue(mix.matches(8, 44_100))
        assertFalse(mix.matches(8, 48_000))
        assertFalse(mix.matches(6, 44_100))
        for (bad in listOf(2 to 48_000, 9 to 48_000, 6 to 0)) {
            try {
                StereoDownmix(bad.first, bad.second)
                throw AssertionError("accepted $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
