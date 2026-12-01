package com.limelight.local.media

import android.app.Application
import com.limelight.local.WebDav
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Verifies that [WebDav.load] strictly inspects the canonical [WebDavSource.ID] slot so
 * independently configured sibling WebDAV shares do not suppress Dreama Host auto-configuration.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebDavCanonicalSlotTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        for (cfg in WebDavStore.of(app).all()) {
            WebDavStore.of(app).remove(cfg.id)
        }
    }

    @Test
    fun siblingShareDoesNotPopulateCanonicalLoadSlot() {
        val store = WebDavStore.of(app)
        store.save(
            WebDavServerConfig(
                id = "webdav:nas-1",
                name = "Studio NAS",
                base = "http://192.0.2.20:5005/media",
                user = "nas",
                pass = "secret",
                preset = WebDavPreset.SYNOLOGY,
            ),
        )

        assertNull(
            "Sibling WebDAV share must not populate canonical WebDav.load() used by Host auto-config",
            WebDav.load(app),
        )
        val primary = WebDav.loadPrimary(app)
        assertNotNull("WebDav.loadPrimary() should still return the first configured sibling share", primary)
        assertEquals("http://192.0.2.20:5005/media", primary!!.base)

        WebDav.save(app, WebDav.Server("http://192.0.2.10:8080/dav", "hostuser", "hostpass", "Dreama Mac"))
        val canonical = WebDav.load(app)
        assertNotNull("Canonical Host share must be visible through WebDav.load()", canonical)
        assertEquals("http://192.0.2.10:8080/dav", canonical!!.base)
        assertEquals(2, WebDav.loadAll(app).size)

        store.remove(WebDavSource.ID)
        assertNull("Removing canonical slot leaves WebDav.load() empty while keeping sibling", WebDav.load(app))
        assertEquals(1, WebDav.loadAll(app).size)
        assertEquals("http://192.0.2.20:5005/media", WebDav.loadPrimary(app)?.base)
    }
}
