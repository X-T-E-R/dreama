package com.limelight.local.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import com.limelight.local.WebDav
import com.limelight.local.plugin.SoftwareAesSecretBox
import com.limelight.local.stream.MapPrefsStore
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OriginScopedHttpAndWebDavStoreTest {

    @Test
    fun policyPreservesAuthOnSameOriginAndStripsOnCrossOriginOrDowngrade() {
        val origin = "http://nas.local:5244/dav/movie.mkv".toHttpUrl()
        val sameOrigin = "http://nas.local:5244/d/movie.mkv".toHttpUrl()
        val diffPort = "http://nas.local:8080/d/movie.mkv".toHttpUrl()
        val cdn = "https://cdn-115.example.com/presigned?sig=xyz".toHttpUrl()
        val http80 = "http://media.example.com/a.mkv".toHttpUrl()
        val https443 = "https://media.example.com/a.mkv".toHttpUrl()

        assertTrue(OriginScopedRedirectPolicy.shouldPreserveAuthHeaders(origin, sameOrigin))
        assertFalse(OriginScopedRedirectPolicy.shouldPreserveAuthHeaders(origin, diffPort))
        assertFalse(OriginScopedRedirectPolicy.shouldPreserveAuthHeaders(origin, cdn))
        assertTrue(OriginScopedRedirectPolicy.shouldPreserveAuthHeaders(http80, https443))
        assertFalse(OriginScopedRedirectPolicy.shouldPreserveAuthHeaders(https443, http80))
    }

    @Test
    fun crossOrigin302StripsAuthorizationAndCookieOnOkHttpAndMedia3DataSource() {
        val webdavOrigin = MockWebServer()
        val cdnTarget = MockWebServer()
        webdavOrigin.start()
        cdnTarget.start()
        try {
            val cdnUrl = cdnTarget.url("/presigned/video.mp4?token=ok").toString()

            // Test 1: OkHttp + OriginScopedRedirectInterceptor
            webdavOrigin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdnUrl))
            cdnTarget.enqueue(MockResponse().setResponseCode(200).setBody("CDN_VIDEO_BYTES"))

            val client = WebDav.newOriginScopedClientBuilder(null).build()
            val req = Request.Builder()
                .url(webdavOrigin.url("/dav/115/film.mp4"))
                .header("Authorization", "Basic dXNlcjpzZWNyZXQ=")
                .header("Cookie", "session=topsecret")
                .header("User-Agent", "DreamaTest")
                .build()
            client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("CDN_VIDEO_BYTES", resp.body!!.string())
            }

            val reqOrigin = webdavOrigin.takeRequest()
            assertEquals("Basic dXNlcjpzZWNyZXQ=", reqOrigin.getHeader("Authorization"))
            assertEquals("session=topsecret", reqOrigin.getHeader("Cookie"))

            val reqCdn = cdnTarget.takeRequest()
            assertNull("Cross-origin 302 MUST strip Authorization header", reqCdn.getHeader("Authorization"))
            assertNull("Cross-origin 302 MUST strip Cookie header", reqCdn.getHeader("Cookie"))
            assertEquals("DreamaTest", reqCdn.getHeader("User-Agent"))

            // Test 2: Media3 OriginScopedHttpDataSource (used by LocalPlayerXR)
            webdavOrigin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdnUrl))
            cdnTarget.enqueue(MockResponse().setResponseCode(200).setBody("MEDIA3_OK"))

            val factory = WebDav.OriginScopedHttpDataSourceFactory()
                .setUserAgent("DreamaExo/1.0")
                .setDefaultRequestProperties(mapOf("Authorization" to "Basic dXNlcjpzZWNyZXQ="))
            val ds = factory.createDataSource()
            try {
                ds.open(DataSpec(Uri.parse(webdavOrigin.url("/dav/quark/ep1.mkv").toString())))
                val buf = ByteArray(32)
                val n = ds.read(buf, 0, buf.size)
                assertEquals("MEDIA3_OK", String(buf, 0, n))
            } finally {
                ds.close()
            }

            val exoOriginReq = webdavOrigin.takeRequest()
            assertEquals("Basic dXNlcjpzZWNyZXQ=", exoOriginReq.getHeader("Authorization"))
            val exoCdnReq = cdnTarget.takeRequest()
            assertNull("Media3 cross-origin 302 MUST strip Authorization", exoCdnReq.getHeader("Authorization"))
        } finally {
            webdavOrigin.shutdown()
            cdnTarget.shutdown()
        }
    }

    @Test
    fun sameOrigin302PreservesAuthorization() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/dav/final.mp4"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("SAME_ORIGIN_OK"))

            val client = WebDav.newOriginScopedClientBuilder(null).build()
            val req = Request.Builder()
                .url(server.url("/dav/redirect.mp4"))
                .header("Authorization", "Basic dXNlcjpwYXNz")
                .build()
            client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("SAME_ORIGIN_OK", resp.body!!.string())
            }
            val first = server.takeRequest()
            val second = server.takeRequest()
            assertEquals("Basic dXNlcjpwYXNz", first.getHeader("Authorization"))
            assertEquals("Basic dXNlcjpwYXNz", second.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun multiInstanceEncryptedWebDavStoreEncryptsPasswordsAndMigratesLegacy() {
        val prefs = MapPrefsStore()
        val legacyPrefs = MapPrefsStore()
        legacyPrefs.batch { p ->
            p.putString("base", "http://192.168.1.50:5244/dav")
            p.putString("user", "alist_user")
            p.putString("pass", "super_secret_115_pass")
            p.putString("name", "My OpenList")
        }

        val box = SoftwareAesSecretBox(ByteArray(32) { (it + 7).toByte() })
        val store = WebDavStore(prefs, box)
        store.migrateLegacyIfNeeded(legacyPrefs)

        // Legacy plaintext password MUST be scrubbed after migration
        assertNull(legacyPrefs.getString("pass", null))
        assertNull(legacyPrefs.getString("base", null))

        // Add second instance (CloudDrive2) and third instance (Synology)
        store.save(
            WebDavServerConfig(
                id = "cd2",
                name = "CloudDrive2",
                base = "http://192.168.1.50:19798/dav",
                user = "cd2",
                pass = "cd2_pass_999",
                preset = WebDavPreset.CLOUDDRIVE2,
            ),
        )
        store.save(
            WebDavServerConfig(
                id = "syno",
                name = "Synology",
                base = "http://192.168.1.60:5005",
                user = "admin",
                pass = "nas_pass_777",
                preset = WebDavPreset.SYNOLOGY,
            ),
        )

        // Verify ZERO plaintext passwords exist anywhere in prefs backing map
        val allStoredStrings = prefs.asSharedPreferences().all.values.filterIsInstance<String>()
        assertFalse(allStoredStrings.any { it.contains("super_secret_115_pass") })
        assertFalse(allStoredStrings.any { it.contains("cd2_pass_999") })
        assertFalse(allStoredStrings.any { it.contains("nas_pass_777") })

        // Verify all three instances decrypt accurately with proper cloud anti-ban defaults
        val loaded = store.all()
        assertEquals(3, loaded.size)
        val openList = loaded.first { it.id == WebDavSource.ID }
        assertEquals("super_secret_115_pass", openList.pass)
        assertEquals(WebDavPreset.OPENLIST, openList.preset)
        assertFalse("OpenList must default allowBackgroundScan=false (cloud anti-ban)", openList.allowBackgroundScan)

        val cd2 = store.get("cd2")
        assertNotNull(cd2)
        assertEquals("cd2_pass_999", cd2!!.pass)
        assertFalse("CloudDrive2 must default allowBackgroundScan=false (cloud anti-ban)", cd2.allowBackgroundScan)

        val syno = store.get("syno")
        assertNotNull(syno)
        assertEquals("nas_pass_777", syno!!.pass)
        assertTrue(syno.allowBackgroundScan)
    }
}
