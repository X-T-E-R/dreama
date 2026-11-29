package com.limelight.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebDav.discover prefers our own _webdav._tcp share under both the new and the old name. */
class WebDavShareNameTest {

    @Test
    fun acceptsNewAndOldShareNames() {
        assertTrue(WebDav.isOwnShareName("Dreama 书房的 Mac"))
        assertTrue(WebDav.isOwnShareName("depth3d 书房的 Mac"))
    }

    @Test
    fun rejectsOtherShares() {
        assertFalse(WebDav.isOwnShareName("Synology DS220"))
        assertFalse(WebDav.isOwnShareName(""))
        assertFalse(WebDav.isOwnShareName(null))
    }
}
