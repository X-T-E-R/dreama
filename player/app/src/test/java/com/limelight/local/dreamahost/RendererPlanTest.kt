package com.limelight.local.dreamahost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The player says when a stream is not the one its renderer (and 逐帧 ring) was started for. */
class RendererPlanTest {
    private val exact1080 = RendererPlan(1920, 1080, 60, macSource = true, hasDepth = true, exact = true)

    @Test
    fun theSameStreamAgainIsFine() {
        assertEquals(RendererPlan.Note.NONE, exact1080.note(1920, 1080, 60, hasDepth = true))
        assertNull(exact1080.logLine(RendererPlan.Note.NONE, 1920, 1080, 60, true))
        // The Mac's depth gone on a reconnect: the depth health falls back to the headset on its own
        assertEquals(RendererPlan.Note.NONE, exact1080.note(1920, 1080, 60, hasDepth = false))
    }

    @Test
    fun aReconnectWithAnotherSizeOrRateIsTold() {
        assertEquals(RendererPlan.Note.STREAM_CHANGED, exact1080.note(2560, 1440, 60, hasDepth = true))
        assertEquals(RendererPlan.Note.STREAM_CHANGED, exact1080.note(1920, 1080, 30, hasDepth = true))
        assertEquals(RendererPlan.Note.STREAM_CHANGED, exact1080.note(1920, 1200, 60, hasDepth = true))
        val line = exact1080.logLine(RendererPlan.Note.STREAM_CHANGED, 2560, 1440, 60, true)
        assertNotNull(line)
        assertTrue(line!!, line.contains("2560x1440@60") && line.contains("1920x1080@60"))
        assertTrue(line, line.contains("gated ring"))
        assertTrue(line, line.contains("reconnect"))
        // Without 逐帧 the ring is not named
        val plain = exact1080.copy(exact = false)
        assertTrue(!plain.logLine(RendererPlan.Note.STREAM_CHANGED, 2560, 1440, 60, true)!!.contains("ring"))
        assertEquals("1920×1080@60", exact1080.shortForm())
        assertEquals("2560×1440@30", RendererPlan.shortForm(2560, 1440, 30))
    }

    @Test
    fun aFirstStreamWithoutDepthIsTold() {
        // 逐帧 with the Mac's depth chosen, the Mac sent none at start: no ring was planned
        val noDepth = RendererPlan(1920, 1080, 60, macSource = true, hasDepth = false, exact = true)
        assertEquals(RendererPlan.Note.EXACT_NO_DEPTH, noDepth.note(1920, 1080, 60, hasDepth = false))
        assertTrue(noDepth.logLine(RendererPlan.Note.EXACT_NO_DEPTH, 1920, 1080, 60, false)!!
            .contains("not planned"))
        // ...and its depth comes on a reconnect: the renderer was started without it
        assertEquals(RendererPlan.Note.DEPTH_LATE, noDepth.note(1920, 1080, 60, hasDepth = true))
        assertTrue(noDepth.logLine(RendererPlan.Note.DEPTH_LATE, 1920, 1080, 60, true)!!
            .contains("exact not in place"))
        // Another size wins: one note at a time
        assertEquals(RendererPlan.Note.STREAM_CHANGED, noDepth.note(2560, 1440, 60, hasDepth = true))
        // The headset's own depth chosen: a stream with or without the Mac's depth is all the same
        val device = noDepth.copy(macSource = false)
        assertEquals(RendererPlan.Note.NONE, device.note(1920, 1080, 60, hasDepth = true))
        assertEquals(RendererPlan.Note.NONE, device.note(1920, 1080, 60, hasDepth = false))
        // 低延迟 (not 逐帧) without depth at start: nothing to say until the depth comes
        val follow = noDepth.copy(exact = false)
        assertEquals(RendererPlan.Note.NONE, follow.note(1920, 1080, 60, hasDepth = false))
        assertEquals(RendererPlan.Note.DEPTH_LATE, follow.note(1920, 1080, 60, hasDepth = true))
    }
}
