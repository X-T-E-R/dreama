package com.limelight.local.smb

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** SmbStore.of keeps one store per process and never holds on to an Activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbStoreContextTest {

    private fun cachedContext(): Context? {
        val f = SmbStore::class.java.getDeclaredField("shared").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (f.get(null) as Pair<Context, SmbStore>?)?.first
    }

    @Test
    fun anActivityGetsTheApplicationsStore() {
        val app = RuntimeEnvironment.getApplication()
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val fromActivity = SmbStore.of(activity)
        assertSame(fromActivity, SmbStore.of(app))
        assertSame(app, cachedContext())
        activity.finish()
        // Still the same store after the Activity is gone
        assertSame(fromActivity, SmbStore.of(app))
    }

    @Test
    fun aContextWithoutAnApplicationIsNeverCached() {
        val app = RuntimeEnvironment.getApplication()
        val shared = SmbStore.of(app)
        val bare = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context? = null
        }
        val own = SmbStore.of(bare)
        assertNotSame(shared, own)
        assertNotSame(own, SmbStore.of(bare))
        assertSame(app, cachedContext())
        // Both read the same saved sources
        val cfg = SmbServerConfig(id = "smb-ctx", name = "N", host = "nas-box", share = "media", user = "alice", password = "not-a-real-secret")
        shared.save(cfg)
        assertEquals(cfg, own.get("smb-ctx"))
        shared.remove("smb-ctx")
    }
}
