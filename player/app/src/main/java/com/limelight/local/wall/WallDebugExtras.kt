package com.limelight.local.wall

import android.content.Intent
import com.limelight.local.WebDav

/**
 * Debug builds only: adb can hand the wall a WebDAV server, as with the old Google Drive page:
 *   am start -n …/com.limelight.local.wall.WallActivity --es base http://… --es user … --es pass …
 * The wall is exported, so any app could send these too and replace the saved server: release
 * builds ignore them. Either way they are taken off the intent, so a password does not linger
 * on it.
 */
internal object WallDebugExtras {
    const val EXTRA_BASE = "base"
    const val EXTRA_USER = "user"
    const val EXTRA_PASS = "pass"

    private const val DEFAULT_USER = "depth3d"

    /** The server the intent names, in a debug build; null otherwise, or when it names none. */
    fun takeWebDavServer(intent: Intent?, debug: Boolean = com.limelight.BuildConfig.DEBUG): WebDav.Server? {
        intent ?: return null
        val base = stringExtra(intent, EXTRA_BASE)
        val user = stringExtra(intent, EXTRA_USER)
        val pass = stringExtra(intent, EXTRA_PASS)
        intent.removeExtra(EXTRA_BASE)
        intent.removeExtra(EXTRA_USER)
        intent.removeExtra(EXTRA_PASS)
        if (!debug || base.isNullOrBlank()) return null
        return WebDav.Server(base, user ?: DEFAULT_USER, pass ?: "")
    }

    // Another app's extras of the wrong type read as absent, not as a crash
    private fun stringExtra(intent: Intent, key: String): String? =
        try {
            intent.getStringExtra(key)
        } catch (e: RuntimeException) {
            null
        }
}
