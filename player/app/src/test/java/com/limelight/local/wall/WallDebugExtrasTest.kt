package com.limelight.local.wall

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The adb WebDAV extras on the exported wall: debug builds only, and never left on the intent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WallDebugExtrasTest {

    private fun adbIntent(): Intent = Intent()
        .putExtra(WallDebugExtras.EXTRA_BASE, "http://192.168.1.20:8890/")
        .putExtra(WallDebugExtras.EXTRA_USER, "mac")
        .putExtra(WallDebugExtras.EXTRA_PASS, "not-a-real-password")

    private fun assertStripped(intent: Intent) {
        assertFalse(intent.hasExtra(WallDebugExtras.EXTRA_BASE))
        assertFalse(intent.hasExtra(WallDebugExtras.EXTRA_USER))
        assertFalse(intent.hasExtra(WallDebugExtras.EXTRA_PASS))
    }

    @Test
    fun aReleaseBuildIgnoresTheServerAndStillTakesItOff() {
        val intent = adbIntent()
        assertNull(WallDebugExtras.takeWebDavServer(intent, debug = false))
        assertStripped(intent)
    }

    @Test
    fun aDebugBuildTakesTheServerOnce() {
        val intent = adbIntent()
        val server = checkNotNull(WallDebugExtras.takeWebDavServer(intent, debug = true))
        assertEquals("http://192.168.1.20:8890", server.base)
        assertEquals("mac", server.user)
        assertEquals("not-a-real-password", server.pass)
        assertStripped(intent)
        assertNull("read once", WallDebugExtras.takeWebDavServer(intent, debug = true))
    }

    @Test
    fun aDebugBuildFillsInTheDefaultsAndNeedsAnAddress() {
        val bare = Intent().putExtra(WallDebugExtras.EXTRA_BASE, "http://mac.local:8890")
        val server = checkNotNull(WallDebugExtras.takeWebDavServer(bare, debug = true))
        assertEquals("depth3d", server.user)
        assertEquals("", server.pass)

        val noAddress = Intent().putExtra(WallDebugExtras.EXTRA_PASS, "not-a-real-password")
        assertNull(WallDebugExtras.takeWebDavServer(noAddress, debug = true))
        assertStripped(noAddress)
        assertNull(WallDebugExtras.takeWebDavServer(Intent().putExtra(WallDebugExtras.EXTRA_BASE, " "), debug = true))
        assertNull(WallDebugExtras.takeWebDavServer(null, debug = true))
    }

    @Test
    fun extrasOfTheWrongTypeReadAsAbsent() {
        val intent = Intent()
            .putExtra(WallDebugExtras.EXTRA_BASE, 42)
            .putExtra(WallDebugExtras.EXTRA_PASS, intArrayOf(1, 2))
        assertNull(WallDebugExtras.takeWebDavServer(intent, debug = true))
        assertStripped(intent)
    }
}
