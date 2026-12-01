package com.limelight.local.audio

import com.limelight.local.AlignedDepthRenderersFactory.DepthAlignClockMath
import com.limelight.local.stream.MapPrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothLatencyStoreTest {

    @Test
    fun defaultsTo180MsForBluetoothAnd0MsForBuiltInSpeakers() {
        val prefs = MapPrefsStore()
        val speaker = AudioOutputDevice(1, AudioOutputDevice.TYPE_BUILTIN_SPEAKER, "Quest 3S Speakers")
        val airpods = AudioOutputDevice(2, AudioOutputDevice.TYPE_BLUETOOTH_A2DP, "AirPods Pro 2", "AA:BB:CC:11")
        val leEarbuds = AudioOutputDevice(3, AudioOutputDevice.TYPE_BLE_HEADSET, "Pixel Buds LE", "DD:EE:FF:22")

        var connected = listOf(speaker)
        val store = BluetoothLatencyStore(prefs) { connected }

        assertEquals(0L, store.current.lagMs)
        assertFalse(store.current.device.isBluetooth)

        // Connect Bluetooth A2DP earbuds -> automatically picks BT over speaker and defaults to 180 ms
        connected = listOf(speaker, airpods)
        val btState = store.refreshActiveDevice()
        assertTrue(btState.device.isBluetooth)
        assertEquals(180L, btState.lagMs)
        assertFalse(btState.isCustomOverride)

        // Switch to LE Audio earbuds -> also defaults to 180 ms when first seen
        connected = listOf(speaker, leEarbuds)
        val leState = store.refreshActiveDevice()
        assertEquals("Pixel Buds LE", leState.device.displayName)
        assertEquals(180L, leState.lagMs)
    }

    @Test
    fun remembersPerEarbudOffsetsAndClampsBounds() {
        val prefs = MapPrefsStore()
        val speaker = AudioOutputDevice(1, AudioOutputDevice.TYPE_BUILTIN_SPEAKER, "Quest 3S Speakers")
        val airpods = AudioOutputDevice(2, AudioOutputDevice.TYPE_BLUETOOTH_A2DP, "AirPods Pro", "11:22")
        val sony = AudioOutputDevice(3, AudioOutputDevice.TYPE_BLUETOOTH_A2DP, "WF-1000XM5", "33:44")

        var connected = listOf(speaker, airpods)
        val store = BluetoothLatencyStore(prefs) { connected }

        // Adjust AirPods by +25 ms twice -> 230 ms
        store.adjustCurrentLagMs(25L)
        store.adjustCurrentLagMs(25L)
        assertEquals(230L, store.current.lagMs)
        assertTrue(store.current.isCustomOverride)

        // Switch to Sony -> keeps 180 ms default, then adjust -25 ms -> 155 ms
        connected = listOf(speaker, sony)
        assertEquals(180L, store.refreshActiveDevice().lagMs)
        store.adjustCurrentLagMs(-25L)
        assertEquals(155L, store.current.lagMs)

        // Disconnect Bluetooth -> returns to 0 ms built-in speakers
        connected = listOf(speaker)
        assertEquals(0L, store.refreshActiveDevice().lagMs)

        // Reconnect AirPods -> remembers 230 ms automatically
        connected = listOf(speaker, airpods)
        assertEquals(230L, store.refreshActiveDevice().lagMs)

        // Clamping check
        assertEquals(500L, store.setCurrentLagMs(900L).lagMs)
        assertEquals(-500L, store.setCurrentLagMs(-900L).lagMs)

        // Reset returns to 180 ms default
        assertEquals(180L, store.resetCurrentLag().lagMs)
    }

    @Test
    fun combinedDepthRingAndBluetoothOffsetProducesZeroPerceivedLipSyncError() {
        // ZipDepth holds video 55 ms in GL ring (+55,000 us early release needed);
        // Bluetooth earbuds lag audio 180 ms (-180,000 us delayed video release needed).
        // Net video clock shift = +55,000 - 180,000 = -125,000 us!
        val effectiveLeadUs = DepthAlignClockMath.computeEffectiveVideoLeadUs(
            /* appliedDelayNs = */ 55_000_000L,
            /* btAudioLagMs = */ 180L,
            /* playbackSpeed = */ 1.0f,
            /* playing = */ true,
            /* isLive = */ false,
            /* depthAlignEligible = */ true,
        )
        assertEquals(-125_000L, effectiveLeadUs)

        // At 2.0x playback speed, media-time shift doubles cleanly
        val lead2x = DepthAlignClockMath.computeEffectiveVideoLeadUs(
            55_000_000L, 180L, 2.0f, true, false, true,
        )
        assertEquals(-250_000L, lead2x)

        // Even when depth alignment is OFF (2D mode), Bluetooth lag compensation STILL applies
        val btOnly = DepthAlignClockMath.computeEffectiveVideoLeadUs(
            55_000_000L, 180L, 1.0f, true, false, false,
        )
        assertEquals(-180_000L, btOnly)

        // Decode-only pre-seek frames remain untouched
        assertEquals(
            1_000_000L,
            DepthAlignClockMath.shiftedPositionUsWithAudioLag(
                1_000_000L, 55_000_000L, 180L, 1.0f, true, false, true, true,
            ),
        )
    }
}
