package com.limelight.local.wall

import com.limelight.local.plugin.DeviceInfo
import com.limelight.local.plugin.InMemoryPluginStore
import com.limelight.local.plugin.InstanceStorage
import com.limelight.local.plugin.PluginCookieJar
import com.limelight.local.plugin.PluginPackageManager
import com.limelight.local.plugin.SoftwareAesSecretBox
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BuiltInPluginUpgradePreservesStorageTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val samplePluginId = "dev.depth3d.sample"

    private fun packSampleZip(
        version: String,
        marker: String,
        extraHosts: String = "",
    ): ByteArray {
        val manifest = """
            {
              "api": 1,
              "id": "$samplePluginId",
              "name": "Sample Media Source",
              "version": "$version",
              "minApp": "1.0.0",
              "author": "depth3d",
              "description": "Synthetic plugin for built-in upgrade storage preservation tests",
              "license": "GPL-3.0-or-later",
              "multiInstance": false,
              "capabilities": ["search", "filters", "progress", "favorites", "subtitles", "categories", "danmaku"],
              "permissions": {
                "hosts": ["api.example.com", "auth.example.com"$extraHosts],
                "userHosts": false,
                "lan": false
              },
              "auth": "qr"
            }
        """.trimIndent()
        val mainJs = """
            // $marker
            export default {
              async home() { return []; },
              async browse() { return { items: [], next: null }; },
              async detail() { return { id: "v:1", kind: "video", title: "$marker" }; },
              async playback() { return { url: "https://api.example.com/demo.mp4" }; },
              async loginStart() { return { qr: "https://auth.example.com/qr", expiresInSec: 180, state: "s" }; },
              async loginPoll() { return { status: "pending" }; }
            };
        """.trimIndent()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            fun addText(name: String, text: String) {
                zos.putNextEntry(ZipEntry(name).apply { time = 1_767_225_600_000L })
                zos.write(text.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            addText("manifest.json", manifest)
            addText("main.js", mainJs)
        }
        return out.toByteArray()
    }

    private fun seedLoggedInCredentials(rootDir: File, instanceId: String, secretBox: SoftwareAesSecretBox) {
        val instDir = File(File(rootDir, "instances"), instanceId).apply { mkdirs() }
        val storage = InstanceStorage(File(instDir, "storage.enc"), secretBox)
        storage.set(
            "session",
            JsonObject(
                mapOf(
                    "accessToken" to JsonPrimitive("sample_access_token_keep_100pct"),
                    "csrfToken" to JsonPrimitive("sample_csrf_token_999"),
                    "accountId" to JsonPrimitive("987654321"),
                ),
            ),
        )
        val cookies = PluginCookieJar(File(instDir, "cookies.enc"), secretBox, autoFlush = true)
        cookies.setCookie(
            "https://api.example.com/",
            "SESSION_TOKEN=sample_access_token_keep_100pct; Path=/; Domain=.example.com; Secure",
        )
        cookies.flush()
    }

    private fun assertCredentialsIntact(rootDir: File, instanceId: String, secretBox: SoftwareAesSecretBox) {
        val instDir = File(File(rootDir, "instances"), instanceId)
        val storage = InstanceStorage(File(instDir, "storage.enc"), secretBox)
        val session = storage.get("session") as? JsonObject
        assertNotNull("Encrypted session in PluginStorage must survive upgrade", session)
        assertEquals(JsonPrimitive("sample_access_token_keep_100pct"), session!!["accessToken"])
        assertEquals(JsonPrimitive("sample_csrf_token_999"), session["csrfToken"])
        assertEquals(JsonPrimitive("987654321"), session["accountId"])

        val cookies = PluginCookieJar(File(instDir, "cookies.enc"), secretBox)
        val header = cookies.getHeaderForUrl("https://api.example.com/")
        assertTrue(
            "Persisted session cookie must survive upgrade, got: $header",
            header.contains("SESSION_TOKEN=sample_access_token_keep_100pct"),
        )
    }

    @Test
    fun builtInUpgradeFrom200To220PreservesStorageAndAutoConfirmsExpandedHosts() = runBlocking {
        val rootDir = tempFolder.newFolder("sample-builtin-upgrade")
        val store = InMemoryPluginStore()
        val secretBox = SoftwareAesSecretBox()
        val pm = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = secretBox,
            appVersion = PLUGIN_HOST_VERSION,
            deviceInfo = DeviceInfo.detect(PLUGIN_HOST_VERSION),
        )

        val v200 = packSampleZip("2.0.0", "sample-v200")
        val r1 = BuiltInPluginInstaller.syncPackages(pm, store, listOf(v200))
        assertEquals(listOf(samplePluginId), r1.installed)
        val inst = pm.createInstance(
            pluginId = samplePluginId,
            displayName = "Sample Source",
            config = mapOf("quality" to JsonPrimitive("1080")),
        )
        seedLoggedInCredentials(rootDir, inst.instanceId, secretBox)

        val v220 = packSampleZip("2.2.0", "sample-v220", extraHosts = """, "cdn.example.com"""")
        val r2 = BuiltInPluginInstaller.syncPackages(pm, store, listOf(v220))
        assertEquals(listOf(samplePluginId), r2.upgraded)
        assertTrue(r2.failed.isEmpty())

        val pkg = store.getPackage(samplePluginId)!!
        assertEquals("2.2.0", pkg.version)
        assertTrue(BuiltInPluginInstaller.isBuiltIn(pkg))
        assertFalse(pkg.needsPermissionReconfirm)
        assertTrue(File(pkg.packagePath, "main.js").readText().contains("sample-v220"))
        assertNotNull(store.getInstance(inst.instanceId))
        assertCredentialsIntact(rootDir, inst.instanceId, secretBox)
    }

    @Test
    fun manualLocalFileAndExternalUrlInstallsMigrateSmoothlyWhenAllowlisted() = runBlocking {
        val scenarios = listOf(
            "local-file" to "file:///sdcard/Download/dev.depth3d.sample.d3plugin",
            "release-url" to "https://example.com/releases/download/v1.0.0/sample.d3plugin",
        )
        for ((name, priorSourceUrl) in scenarios) {
            val rootDir = tempFolder.newFolder("sample-migrate-$name")
            val store = InMemoryPluginStore()
            val secretBox = SoftwareAesSecretBox()
            val pm = PluginPackageManager(
                rootDir = rootDir,
                store = store,
                secretBox = secretBox,
                appVersion = PLUGIN_HOST_VERSION,
                deviceInfo = DeviceInfo.detect(PLUGIN_HOST_VERSION),
            )

            val v200 = packSampleZip("2.0.0", "manual-$name")
            pm.installFromBytes(v200, sourceUrl = priorSourceUrl)
            val beforePkg = store.getPackage(samplePluginId)!!
            assertFalse("Precondition: prior install ($name) is non-builtin", BuiltInPluginInstaller.isBuiltIn(beforePkg))

            val inst = pm.createInstance(
                pluginId = samplePluginId,
                displayName = "My Sample Source",
                config = mapOf("quality" to JsonPrimitive("1080")),
            )
            seedLoggedInCredentials(rootDir, inst.instanceId, secretBox)

            val v220 = packSampleZip("2.2.0", "builtin-v220", extraHosts = """, "cdn.example.com"""")
            // Default allowlist does not include synthetic ID -> skippedDifferentSource
            val skippedReport = BuiltInPluginInstaller.syncPackages(pm, store, listOf(v220))
            assertEquals(listOf(samplePluginId), skippedReport.skippedDifferentSource)
            assertTrue(skippedReport.upgraded.isEmpty())

            // Allowlisted migration migrates cleanly in place while preserving storage & cookies
            val report = BuiltInPluginInstaller.syncPackages(
                pm,
                store,
                listOf(v220),
                seamlessMigrationIds = setOf(samplePluginId),
            )
            assertEquals("Scenario $name must smoothly upgrade", listOf(samplePluginId), report.upgraded)
            assertTrue("Scenario $name must not skip as different source", report.skippedDifferentSource.isEmpty())
            assertTrue("Scenario $name must have no failures", report.failed.isEmpty())

            val afterPkg = store.getPackage(samplePluginId)!!
            assertEquals("2.2.0", afterPkg.version)
            assertTrue("Migrated package must now carry builtin origin", BuiltInPluginInstaller.isBuiltIn(afterPkg))
            assertFalse(afterPkg.needsPermissionReconfirm)
            assertTrue(File(afterPkg.packagePath, "main.js").readText().contains("builtin-v220"))

            val keptInst = store.getInstance(inst.instanceId)
            assertNotNull("Existing instance must be preserved ($name)", keptInst)
            assertEquals("My Sample Source", keptInst!!.displayName)
            assertCredentialsIntact(rootDir, inst.instanceId, secretBox)
        }
    }

    @Test
    fun newerManualInstallIsNotDowngradedByBundledVersion() = runBlocking {
        val rootDir = tempFolder.newFolder("sample-no-downgrade")
        val store = InMemoryPluginStore()
        val secretBox = SoftwareAesSecretBox()
        val pm = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = secretBox,
            appVersion = PLUGIN_HOST_VERSION,
            deviceInfo = DeviceInfo.detect(PLUGIN_HOST_VERSION),
        )

        val v230 = packSampleZip("2.3.0", "custom-v230")
        pm.installFromBytes(v230, sourceUrl = "file:///sdcard/custom-2.3.0.d3plugin")

        val v220 = packSampleZip("2.2.0", "builtin-v220")
        val report = BuiltInPluginInstaller.syncPackages(
            pm,
            store,
            listOf(v220),
            seamlessMigrationIds = setOf(samplePluginId),
        )
        assertEquals(listOf(samplePluginId), report.skipped)
        assertTrue(report.upgraded.isEmpty())
        assertEquals("2.3.0", store.getPackage(samplePluginId)!!.version)
    }

    @Test
    fun devServerInstallIsNotOverwrittenByBundledVersion() = runBlocking {
        val rootDir = tempFolder.newFolder("sample-dev-origin")
        val store = InMemoryPluginStore()
        val secretBox = SoftwareAesSecretBox()
        val pm = PluginPackageManager(
            rootDir = rootDir,
            store = store,
            secretBox = secretBox,
            appVersion = PLUGIN_HOST_VERSION,
            deviceInfo = DeviceInfo.detect(PLUGIN_HOST_VERSION),
        )

        val devV220 = packSampleZip("2.2.0", "dev-server-v220")
        pm.installFromBytes(
            devV220,
            sourceUrl = "http://192.0.2.50:8787/dev.depth3d.sample.d3plugin",
            devServerUrl = "http://192.0.2.50:8787",
        )
        val before = store.getPackage(samplePluginId)!!
        assertTrue(PluginPackageManager.isDevOrigin(before.sourceOrigin))

        val bundledV220 = packSampleZip("2.2.0", "builtin-v220")
        val report = BuiltInPluginInstaller.syncPackages(
            pm,
            store,
            listOf(bundledV220),
            seamlessMigrationIds = setOf(samplePluginId),
        )
        assertEquals(listOf(samplePluginId), report.skippedDifferentSource)
        assertTrue(report.upgraded.isEmpty())
        val after = store.getPackage(samplePluginId)!!
        assertTrue(PluginPackageManager.isDevOrigin(after.sourceOrigin))
        assertTrue(File(after.packagePath, "main.js").readText().contains("dev-server-v220"))
    }
}
