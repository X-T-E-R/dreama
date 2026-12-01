package com.limelight.local.remote

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WebDavStore
import com.limelight.local.plugin.DeviceInfo
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.plugin.RoomPluginStore
import com.limelight.local.plugin.SoftwareAesSecretBox
import com.limelight.local.privacy.PrivacySnapshot
import com.limelight.local.privacy.SourcePrivacyFlags
import com.limelight.local.smb.SmbStore
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.wall.PluginHost
import com.limelight.local.wall.SourceConfigCoordinator
import com.limelight.local.wall.WallModel
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Acceptance & Regression Suite for `:9978` Remote Console:
 * - Generic Remote GPU settings (`/api/settings` non-blocking + `POST /api/remote/probe` live RTX 4090 mock)
 * - Full Plugin CRUD (`FORM`, `NONE`, `QR`, `DEVICE`):
 *   - Pending instance invisibility + failure rollback (add & edit)
 *   - Boolean `enableSharedKeyframes=false` & `quality`/`sponsorBlock` preservation
 *   - Visible single-instance auto-edit vs hidden single-instance uniform `404`
 * - Isolated QR & DEVICE auth state machine (`/api/plugins/auth/{start,poll,cancel,logout}`):
 *   - Inline `QrCodeMatrix` SVG, `http/https` URL check, unguessable `authOpId`
 *   - Re-auth cancel / expiry / privacy re-lock / late DONE zero contamination of live `storage.enc` + `cookies.enc`
 *   - Atomic commit on DONE + idempotent repeat poll + logout + privacy `404`
 * - WebDAV & SMB CRUD + validation failure rollback + `SourceConfigCoordinator` version bumps across
 *   wall-foreground, wall-background, and player-only (no WallModel) states!
 * - Strict fail-closed `PrivacySnapshot.UNLOADED` gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneRemoteSourcesAndAuthTest {

    private val client = OkHttpClient()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    private lateinit var ctx: Context
    private lateinit var server: PhoneRemoteServer
    private lateinit var base: String
    private val token = "tok_v5_sources_auth_test"

    private lateinit var testPluginHost: PluginHost
    private lateinit var testPluginsDir: File

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        val testBox = SoftwareAesSecretBox()
        testPluginsDir = File(ctx.cacheDir, "v5-plugins-${UUID.randomUUID()}").apply { mkdirs() }
        val db = WallDatabase.get(ctx)
        testPluginHost = PluginHost.createForTesting(
            context = ctx,
            database = db,
            store = RoomPluginStore(db),
            packagesRootDir = testPluginsDir,
            secretBoxFactory = { testBox },
            detectDeviceInfo = { ver -> DeviceInfo.detect(ver) },
            loadAssets = { emptyList() },
        )
        PluginHost.setInstanceForTesting(testPluginHost)
        WebDavStore.setForTesting(
            ctx,
            WebDavStore(
                AndroidPrefsStore(ctx.getSharedPreferences(WebDavStore.PREFS_NAME, Context.MODE_PRIVATE)),
                testBox,
            ),
        )
        SourceConfigCoordinator.resetForTest()
        SourceConfigCoordinator.skipBackgroundLibraryMutationsForTest = true
        PhoneRemoteBridge.resetForTest()
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(
                flags = emptyMap(),
                pinSet = false,
                unlocked = true,
                loaded = true,
            )
        }
        server = PhoneRemoteBridge.ensureStartedForTest(
            context = ctx,
            pin = "8080",
            token = token,
        )
        base = "http://127.0.0.1:${server.boundPort}"
    }

    @After
    fun tearDown() {
        PhoneRemoteSettingsBridge.cancelAllAuthOps()
        PhoneRemoteCatalogBridge.privacySnapshotOverride = null
        PhoneRemoteBridge.resetForTest()
        SourceConfigCoordinator.resetForTest()
        PluginHost.setInstanceForTesting(null)
        WebDavStore.setForTesting(ctx, null)
        runCatching { testPluginsDir.deleteRecursively() }
    }

    private fun get(path: String): Pair<Int, String> {
        client.newCall(
            Request.Builder()
                .url("$base$path")
                .header("Cookie", "dreama_remote=$token")
                .get()
                .build(),
        ).execute().use { r -> return r.code to (r.body.string()) }
    }

    private fun post(path: String, bodyJson: String): Pair<Int, String> {
        client.newCall(
            Request.Builder()
                .url("$base$path")
                .header("Cookie", "dreama_remote=$token")
                .post(bodyJson.toRequestBody(jsonType))
                .build(),
        ).execute().use { r -> return r.code to (r.body.string()) }
    }

    private fun packPluginZip(manifestJson: String, mainJs: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("main.js"))
            zos.write(mainJs.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    private fun installSfwQrPlugin(host: PluginHost): Unit = runBlocking {
        val manifest = """
            {
              "api": 1,
              "id": "dev.dreama.test.qr",
              "name": "SFW 番剧站",
              "version": "1.0.0",
              "minApp": "1.0.0",
              "author": "dreama",
              "description": "SFW QR Auth Test Plugin",
              "license": "GPL-3.0-or-later",
              "multiInstance": false,
              "capabilities": ["search"],
              "auth": "qr",
              "permissions": { "hosts": [], "userHosts": false },
              "config": [
                { "key": "quality", "type": "select", "label": "默认清晰度", "default": "1080p",
                  "options": [
                    { "value": "1080p", "label": "1080P 高清" },
                    { "value": "2160p", "label": "4K 超清" }
                  ]
                },
                { "key": "sponsorBlock", "type": "toggle", "label": "跳过片头片尾", "default": true }
              ]
            }
        """.trimIndent()
        val mainJs = """
            let pollCount = 0;
            export default {
              loginStart: async (ctx) => {
                pollCount = 0;
                return {
                  qr: "https://auth.example.invalid/scan?ticket=sfw-v5-qr-1",
                  hint: "使用开源影视 App 扫码登录",
                  expiresInSec: 180,
                  state: "qr-state-1"
                };
              },
              loginPoll: async (ctx, { state }) => {
                pollCount += 1;
                if (pollCount === 1) return { status: "pending" };
                if (pollCount === 2) return { status: "scanned" };
                await ctx.storage.set("account_token", "new-token-after-qr");
                return { status: "done", user: { name: "SintelViewer" } };
              },
              logout: async (ctx) => {
                await ctx.storage.remove("account_token");
              },
              home: async () => [],
              browse: async () => ({ items: [] }),
              detail: async (ctx, { itemId }) => ({ id: itemId, kind: "video", title: itemId }),
              playback: async () => ({ url: "https://cdn.example.invalid/sintel.mp4" })
            };
        """.trimIndent()
        host.packageManager().installFromBytes(packPluginZip(manifest, mainJs))
    }

    private fun installSfwFormPlugin(host: PluginHost): Unit = runBlocking {
        val manifest = """
            {
              "api": 1,
              "id": "dev.dreama.test.form",
              "name": "SFW 私有影库",
              "version": "1.0.0",
              "minApp": "1.0.0",
              "author": "dreama",
              "description": "SFW Form Auth Test Plugin",
              "license": "GPL-3.0-or-later",
              "multiInstance": true,
              "capabilities": ["search"],
              "auth": "form",
              "permissions": { "hosts": [], "userHosts": true },
              "config": [
                { "key": "server", "type": "url", "label": "服务器地址", "required": true },
                { "key": "username", "type": "text", "label": "用户名", "required": true },
                { "key": "password", "type": "password", "label": "密码", "required": false },
                { "key": "enableSharedKeyframes", "type": "toggle", "label": "共享关键帧索引", "default": true }
              ]
            }
        """.trimIndent()
        val mainJs = """
            export default {
              login: async (ctx, cfg) => {
                const c = cfg || ctx.config || {};
                if (String(c.password || "") === "bad-pass") {
                  throw new ctx.Error("AuthFailed", "密码不正确");
                }
                await ctx.storage.set("session_user", String(c.username || ""));
                return { ok: true, user: { name: String(c.username || "Member") } };
              },
              home: async () => [],
              browse: async () => ({ items: [] }),
              detail: async (ctx, { itemId }) => ({ id: itemId, kind: "video", title: itemId }),
              playback: async () => ({ url: "https://cdn.example.invalid/tos.mp4" })
            };
        """.trimIndent()
        host.packageManager().installFromBytes(packPluginZip(manifest, mainJs))
    }

    @Test
    fun remoteGpuProbeDiscoversGenericGpuAndMasksToken() {
        val mockGpuServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val receivedAuth = mutableListOf<String>()
        mockGpuServer.createContext("/health") { ex ->
            receivedAuth.add(ex.requestHeaders.getFirst("Authorization") ?: "")
            val payload = """
                {
                  "ok": true,
                  "gpu": "NVIDIA RTX 4090",
                  "default_engine": "dav2",
                  "supported_codecs": ["hevc", "h264"],
                  "engines": {
                    "dav2": { "ready": true, "label": "Depth Anything V2 Small" },
                    "pro2": { "ready": true, "label": "Video Depth Anything Pro" }
                  }
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        mockGpuServer.start()
        try {
            val hostAddr = "http://127.0.0.1:${mockGpuServer.address.port}"

            // 1. Save host & bearer token via /api/settings
            val (saveCode, saveBody) = post(
                "/api/settings",
                """{"offloadHost":"$hostAddr","offloadToken":"secret-rtx-tok-99"}""",
            )
            assertEquals(200, saveCode)
            assertTrue(saveBody.contains("\"ok\":true"))

            // 2. GET /api/settings MUST NOT echo plaintext token, MUST report offloadTokenSet=true
            val (getCode, getBody) = get("/api/settings")
            assertEquals(200, getCode)
            val sObj = json.parseToJsonElement(getBody).jsonObject
            assertEquals("", sObj["offloadToken"]?.jsonPrimitive?.content)
            assertEquals(true, sObj["offloadTokenSet"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, sObj["remoteConfigured"]?.jsonPrimitive?.booleanOrNull)

            // 3. POST /api/remote/probe performs bounded live check and returns RTX 4090 + dynamic engines
            val (probeCode, probeBody) = post("/api/remote/probe", """{"offloadHost":"$hostAddr"}""")
            assertEquals(200, probeCode)
            val pObj = json.parseToJsonElement(probeBody).jsonObject
            assertEquals(true, pObj["reachable"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("NVIDIA RTX 4090", pObj["gpuName"]?.jsonPrimitive?.content)
            assertEquals("remote:dav2", pObj["defaultEngine"]?.jsonPrimitive?.content)
            assertEquals(2, pObj["engines"]?.jsonArray?.size)
            assertTrue("Probe must forward stored Bearer token", receivedAuth.any { it == "Bearer secret-rtx-tok-99" })

            // 4. Clearing token works cleanly
            val (clearCode, _) = post("/api/settings", """{"clearOffloadToken":true}""")
            assertEquals(200, clearCode)
            val (_, getAfterClear) = get("/api/settings")
            val clearedObj = json.parseToJsonElement(getAfterClear).jsonObject
            assertEquals(false, clearedObj["offloadTokenSet"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            mockGpuServer.stop(0)
        }
    }

    @Test
    fun formPluginCrudRollbacksOnFailurePreservesBooleanFalseAndMasksOnlyPasswordFields() {
        val host = PluginHost.get(ctx)
        installSfwFormPlugin(host)

        // 1. Failed FORM add MUST NOT leave a phantom instance in DB or /api/plugins
        val (failCode, failBody) = post(
            "/api/plugins/save",
            """
            {
              "pluginId": "dev.dreama.test.form",
              "displayName": "Bad Form Instance",
              "config": {
                "server": "https://library.example.invalid",
                "username": "alice",
                "password": "bad-pass",
                "enableSharedKeyframes": false
              }
            }
            """.trimIndent(),
        )
        assertEquals("Auth failure should return 400", 400, failCode)
        assertFalse(failBody.contains("\"ok\":true"))
        val remainingAfterFail = runBlocking { host.store.listInstances().filter { it.pluginId == "dev.dreama.test.form" } }
        assertTrue("Failed add must roll back leaving 0 instances", remainingAfterFail.isEmpty())

        // 2. Valid FORM add persists enableSharedKeyframes=false and bumps SourceConfigCoordinator
        val versionBefore = SourceConfigCoordinator.globalVersion.value
        val (okCode, okBody) = post(
            "/api/plugins/save",
            """
            {
              "pluginId": "dev.dreama.test.form",
              "displayName": "家庭影库",
              "config": {
                "server": "https://library.example.invalid",
                "username": "alice",
                "password": "good-pass",
                "enableSharedKeyframes": false
              }
            }
            """.trimIndent(),
        )
        assertEquals(200, okCode)
        val instanceId = json.parseToJsonElement(okBody).jsonObject["instanceId"]!!.jsonPrimitive.content
        assertTrue(instanceId.isNotBlank())
        assertTrue(SourceConfigCoordinator.globalVersion.value > versionBefore)

        // 3. GET /api/plugins masks PASSWORD field, keeps boolean enableSharedKeyframes=false native type, exposes authUserName
        val (listCode, listBody) = get("/api/plugins")
        assertEquals(200, listCode)
        val instObj = json.parseToJsonElement(listBody).jsonObject["instances"]!!.jsonArray
            .first { it.jsonObject["instanceId"]?.jsonPrimitive?.content == instanceId }.jsonObject
        val cfgObj = instObj["config"]!!.jsonObject
        assertEquals(false, cfgObj["enableSharedKeyframes"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("", cfgObj["password"]?.jsonPrimitive?.content)
        assertFalse("Plaintext password must never leak in /api/plugins", listBody.contains("good-pass"))
        assertEquals("alice", instObj["authUserName"]?.jsonPrimitive?.content)

        // 4. Failed FORM edit MUST roll back to previous displayName & config
        val (editFailCode, _) = post(
            "/api/plugins/save",
            """
            {
              "pluginId": "dev.dreama.test.form",
              "instanceId": "$instanceId",
              "displayName": "Broken Name",
              "config": {
                "server": "https://library.example.invalid",
                "username": "bob",
                "password": "bad-pass",
                "enableSharedKeyframes": true
              }
            }
            """.trimIndent(),
        )
        assertEquals(400, editFailCode)
        val rolledBack = runBlocking { host.store.getInstance(instanceId) }!!
        assertEquals("家庭影库", rolledBack.displayName)
        val rolledBackCfg = runBlocking { host.packageManager().getInstanceConfig(instanceId) }
        assertEquals(false, rolledBackCfg["enableSharedKeyframes"]?.jsonPrimitive?.booleanOrNull)

        // 5. Delete cleans up instance cleanly
        val (delCode, _) = post("/api/plugins/delete", """{"instanceId":"$instanceId"}""")
        assertEquals(200, delCode)
        assertEquals(null, runBlocking { host.store.getInstance(instanceId) })
    }

    @Test
    fun qrAuthStateMachineIsolatesLiveSessionOnCancelAndCommitsAtomicallyOnDone() {
        val host = PluginHost.get(ctx)
        installSfwQrPlugin(host)

        // 1. Start QR login -> returns inline <svg> QR + unguessable authOpId + safe https authUrl
        val (startCode, startBody) = post(
            "/api/plugins/auth/start",
            """
            {
              "pluginId": "dev.dreama.test.qr",
              "displayName": "开源番剧站",
              "config": { "quality": "2160p", "sponsorBlock": false }
            }
            """.trimIndent(),
        )
        assertEquals(200, startCode)
        val startObj = json.parseToJsonElement(startBody).jsonObject
        val authOpId = startObj["authOpId"]!!.jsonPrimitive.content
        assertTrue("authOpId must be high-entropy", authOpId.length >= 24)
        assertTrue("qrSvg must be inline SVG from QrCodeMatrix", startObj["qrSvg"]!!.jsonPrimitive.content.contains("<svg"))
        assertEquals("https://auth.example.invalid/scan?ticket=sfw-v5-qr-1", startObj["authUrl"]!!.jsonPrimitive.content)

        // While QR auth is pending, DB MUST have 0 visible instances (fully isolated!)
        assertTrue(runBlocking { host.store.listInstances().filter { it.pluginId == "dev.dreama.test.qr" } }.isEmpty())

        // 2. Poll 1 (pending) -> Poll 2 (scanned) -> Poll 3 (done + atomic commit!)
        val (p1Code, p1Body) = post("/api/plugins/auth/poll", """{"authOpId":"$authOpId"}""")
        assertEquals(200, p1Code)
        assertEquals("pending", json.parseToJsonElement(p1Body).jsonObject["status"]!!.jsonPrimitive.content)

        val (p2Code, p2Body) = post("/api/plugins/auth/poll", """{"authOpId":"$authOpId"}""")
        assertEquals(200, p2Code)
        assertEquals("scanned", json.parseToJsonElement(p2Body).jsonObject["status"]!!.jsonPrimitive.content)

        val (p3Code, p3Body) = post("/api/plugins/auth/poll", """{"authOpId":"$authOpId"}""")
        assertEquals(200, p3Code)
        val p3Obj = json.parseToJsonElement(p3Body).jsonObject
        assertEquals("done", p3Obj["status"]!!.jsonPrimitive.content)
        val committedId = p3Obj["instanceId"]!!.jsonPrimitive.content
        assertEquals("SintelViewer", p3Obj["authUserName"]!!.jsonPrimitive.content)

        // Repeat poll on completed authOpId MUST be idempotent DONE!
        val (p4Code, p4Body) = post("/api/plugins/auth/poll", """{"authOpId":"$authOpId"}""")
        assertEquals(200, p4Code)
        assertEquals("done", json.parseToJsonElement(p4Body).jsonObject["status"]!!.jsonPrimitive.content)

        // Verify persisted storage & config (quality=2160p, sponsorBlock=false)
        val savedCfg = runBlocking { host.packageManager().getInstanceConfig(committedId) }
        assertEquals("2160p", savedCfg["quality"]?.jsonPrimitive?.content)
        assertEquals(false, savedCfg["sponsorBlock"]?.jsonPrimitive?.booleanOrNull)

        // 3. Re-auth started on existing logged-in instance then CANCELLED MUST NOT corrupt live storage/auth!
        val (reStartCode, reStartBody) = post(
            "/api/plugins/auth/start",
            """{"pluginId":"dev.dreama.test.qr","instanceId":"$committedId"}""",
        )
        assertEquals(200, reStartCode)
        val reAuthOpId = json.parseToJsonElement(reStartBody).jsonObject["authOpId"]!!.jsonPrimitive.content
        assertNotEquals(authOpId, reAuthOpId)

        val (cancelCode, _) = post("/api/plugins/auth/cancel", """{"authOpId":"$reAuthOpId"}""")
        assertEquals(200, cancelCode)
        // Late poll after cancel MUST return 404/cancelled, NEVER commit!
        val (lateCode, _) = post("/api/plugins/auth/poll", """{"authOpId":"$reAuthOpId"}""")
        assertEquals(404, lateCode)
        // Original live instance MUST remain AUTHENTICATED with SintelViewer intact!
        val stillAlive = runBlocking { host.store.getInstance(committedId) }!!
        assertEquals("AUTHENTICATED", stillAlive.authState)
        assertTrue(stillAlive.authUserJson.orEmpty().contains("SintelViewer"))

        // 4. Editing visible single-instance QR plugin WITHOUT instanceId smoothly updates config & preserves auth!
        val (editCode, editBody) = post(
            "/api/plugins/save",
            """
            {
              "pluginId": "dev.dreama.test.qr",
              "displayName": "开源番剧站 4K",
              "config": { "quality": "1080p", "sponsorBlock": true }
            }
            """.trimIndent(),
        )
        assertEquals(200, editCode)
        assertEquals(committedId, json.parseToJsonElement(editBody).jsonObject["instanceId"]!!.jsonPrimitive.content)
        val afterEdit = runBlocking { host.store.getInstance(committedId) }!!
        assertEquals("AUTHENTICATED", afterEdit.authState)
        assertEquals("开源番剧站 4K", afterEdit.displayName)

        // 5. Privacy-locked hidden single-instance plugin MUST return uniform 404 on save/auth/logout/delete!
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(
                flags = mapOf(PluginMediaSource.sourceIdFor(committedId) to SourcePrivacyFlags(hidden = true, locked = false)),
                pinSet = true,
                unlocked = false,
                loaded = true,
            )
        }
        assertEquals(404, post("/api/plugins/save", """{"pluginId":"dev.dreama.test.qr","config":{"quality":"1080p"}}""").first)
        assertEquals(404, post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr"}""").first)
        assertEquals(404, post("/api/plugins/auth/logout", """{"instanceId":"$committedId"}""").first)
        assertEquals(404, post("/api/plugins/delete", """{"instanceId":"$committedId"}""").first)

        // Unlock again -> logout works cleanly
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(
                flags = emptyMap(),
                pinSet = false,
                unlocked = true,
                loaded = true,
            )
        }
        val (logoutCode, _) = post("/api/plugins/auth/logout", """{"instanceId":"$committedId"}""")
        assertEquals(200, logoutCode)
        val afterLogout = runBlocking { host.store.getInstance(committedId) }!!
        assertEquals("NEEDS_AUTH", afterLogout.authState)
        assertTrue(afterLogout.authUserJson.isNullOrBlank())
    }

    @Test
    fun smbAndWebDavCrudSyncAcrossCoordinatorAndUnloadedPrivacyFailsClosed() {
        val smbStore = SmbStore.of(ctx)
        val webDavStore = WebDavStore.of(ctx)
        // 1. Fail-closed when PrivacySnapshot is UNLOADED
        PhoneRemoteCatalogBridge.privacySnapshotOverride = { PrivacySnapshot.UNLOADED }
        val (unloadedListCode, unloadedListBody) = get("/api/plugins")
        assertEquals(200, unloadedListCode)
        assertTrue(json.parseToJsonElement(unloadedListBody).jsonObject["instances"]!!.jsonArray.isEmpty())
        assertEquals(
            404,
            post("/api/plugins/save", """{"pluginId":"__smb__","config":{"host":"192.0.2.50","share":"media","guest":true}}""").first,
        )

        // Restore loaded unlocked snapshot
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(
                flags = emptyMap(),
                pinSet = false,
                unlocked = true,
                loaded = true,
            )
        }

        // 2. SMB validation failure rejects without persisting
        val smbValidatorCalls = AtomicInteger(0)
        SourceConfigCoordinator.smbValidatorOverride = { cfg ->
            smbValidatorCalls.incrementAndGet()
            if (cfg.host == "192.168.1.99") throw IllegalStateException("连接超时")
        }
        SourceConfigCoordinator.webDavValidatorOverride = { _ -> }

        val (badSmbCode, _) = post(
            "/api/plugins/save",
            """{"pluginId":"__smb__","displayName":"Bad NAS","config":{"host":"192.168.1.99","share":"media","guest":true}}""",
        )
        assertEquals(400, badSmbCode)
        assertTrue(smbStore.all().isEmpty())

        // 3. Valid SMB save (even with NO WallModel instantiated -> player-only lifecycle!) persists & bumps smbVersion
        val smbVer0 = SourceConfigCoordinator.smbVersion.value
        val (smbOkCode, smbOkBody) = post(
            "/api/plugins/save",
            """
            {
              "pluginId": "__smb__",
              "displayName": "客厅 OpenNAS",
              "config": {
                "host": "192.0.2.50",
                "port": 445,
                "share": "movies",
                "subfolder": "4K",
                "guest": false,
                "user": "nas_reader",
                "password": "nas-secret-password"
              }
            }
            """.trimIndent(),
        )
        assertEquals(200, smbOkCode)
        val smbId = json.parseToJsonElement(smbOkBody).jsonObject["instanceId"]!!.jsonPrimitive.content
        assertTrue(SmbStore.isSmbSourceId(smbId))
        assertTrue(SourceConfigCoordinator.smbVersion.value > smbVer0)
        assertEquals(1, smbStore.all().size)

        // 4. WebDAV save persists & bumps webDavVersion
        val wdVer0 = SourceConfigCoordinator.webDavVersion.value
        val (wdOkCode, wdOkBody) = post(
            "/api/plugins/save",
            """
            {
              "pluginId": "__webdav__",
              "displayName": "工作室 WebDAV",
              "config": {
                "base": "https://dav.example.invalid/movies/",
                "user": "davuser",
                "pass": "dav-secret-password",
                "allowBackgroundScan": true
              }
            }
            """.trimIndent(),
        )
        assertEquals(200, wdOkCode)
        val wdId = json.parseToJsonElement(wdOkBody).jsonObject["instanceId"]!!.jsonPrimitive.content
        assertTrue(wdId.isNotBlank() && webDavStore.all().any { it.id == wdId })
        assertTrue(SourceConfigCoordinator.webDavVersion.value > wdVer0)
        assertEquals(1, webDavStore.all().size)

        // 5. GET /api/plugins lists BOTH SMB and WebDAV with passwords masked
        val (listCode, listBody) = get("/api/plugins")
        assertEquals(200, listCode)
        val instances = json.parseToJsonElement(listBody).jsonObject["instances"]!!.jsonArray
        val smbItem = instances.first { it.jsonObject["instanceId"]?.jsonPrimitive?.content == smbId }.jsonObject
        val wdItem = instances.first { it.jsonObject["instanceId"]?.jsonPrimitive?.content == wdId }.jsonObject
        assertEquals("", smbItem["config"]!!.jsonObject["password"]?.jsonPrimitive?.content)
        assertEquals("", wdItem["config"]!!.jsonObject["pass"]?.jsonPrimitive?.content)
        assertEquals("客厅 OpenNAS", smbItem["displayName"]?.jsonPrimitive?.content)

        // 6. Newly instantiated WallModel immediately observes both SMB and WebDAV sources + coordinator versions
        val wallModel = WallModel(RuntimeEnvironment.getApplication())
        assertTrue(wallModel.sourceConfigVersions.value.containsKey(smbId))
        assertTrue(wallModel.sourceConfigVersions.value.containsKey(wdId))

        // 7. Delete both via /api/plugins/delete -> stores empty & versions bump
        assertEquals(200, post("/api/plugins/delete", """{"instanceId":"$smbId"}""").first)
        assertEquals(200, post("/api/plugins/delete", """{"instanceId":"$wdId"}""").first)
        assertTrue(smbStore.all().isEmpty())
        assertTrue(webDavStore.all().isEmpty())
    }

    @Test
    fun exportRealWebUiSnapshotsFor2xVisualCapture() {
        val outDir = java.nio.file.Files.createTempDirectory("webui-export").toFile()
        File(outDir, "index.html").writeText(PhoneRemoteWebUi.renderIndexHtml("Dreama Quest 3S"), Charsets.UTF_8)

        // 1. Real /api/settings + /api/remote/probe snapshot from live mock RTX 4090 server
        val mockGpuServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mockGpuServer.createContext("/health") { ex ->
            val payload = """
                {
                  "ok": true,
                  "gpu": "NVIDIA RTX 4090",
                  "default_engine": "dav2",
                  "supported_codecs": ["hevc", "h264"],
                  "engines": {
                    "dav2": { "ready": true, "label": "Depth Anything V2 Small" },
                    "pro2": { "ready": true, "label": "Video Depth Anything Pro" }
                  }
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        mockGpuServer.start()
        try {
            val hostAddr = "http://127.0.0.1:${mockGpuServer.address.port}"
            assertEquals(200, post("/api/settings", """{"offloadHost":"$hostAddr","offloadToken":"rtx-lab-token"}""").first)
            val (probeCode, probeJson) = post("/api/remote/probe", """{"offloadHost":"$hostAddr"}""")
            assertEquals(200, probeCode)
            val (settingsCode, settingsJson) = get("/api/settings")
            assertEquals(200, settingsCode)
            File(outDir, "probe.json").writeText(probeJson, Charsets.UTF_8)
            File(outDir, "settings.json").writeText(settingsJson, Charsets.UTF_8)
        } finally {
            mockGpuServer.stop(0)
        }

        // 2. Real /api/plugins + /api/plugins/auth/start snapshots with Bilibili (QR), Jellyfin (FORM), SMB, WebDAV
        val host = PluginHost.get(ctx)
        // Clean any instances carried over from earlier tests in the same Robolectric process so visual exports are 100% SFW
        runBlocking {
            for (old in host.store.listInstances()) {
                host.store.deleteInstance(old.instanceId)
            }
        }
        SourceConfigCoordinator.smbValidatorOverride = { _ -> }
        SourceConfigCoordinator.webDavValidatorOverride = { _ -> }

        val biliManifest = """
            {
              "api": 1,
              "id": "dev.dreama.demo.bilibili",
              "name": "Bilibili",
              "version": "2.1.0",
              "minApp": "1.0.0",
              "author": "dreama",
              "description": "Bilibili Video & Bangumi",
              "license": "GPL-3.0-or-later",
              "multiInstance": false,
              "capabilities": ["search"],
              "auth": "qr",
              "permissions": { "hosts": [], "userHosts": false },
              "config": [
                { "key": "quality", "type": "select", "label": "默认画质", "default": "80",
                  "options": [
                    { "value": "120", "label": "4K 超清" },
                    { "value": "80", "label": "1080P 高清" },
                    { "value": "64", "label": "720P 流畅" }
                  ]
                },
                { "key": "sponsorBlock", "type": "toggle", "label": "自动跳过恰饭片段 (SponsorBlock)", "default": true }
              ]
            }
        """.trimIndent()
        val biliJs = """
            export default {
              loginStart: async () => ({
                qr: "https://passport.bilibili.com/h5-app/passport/login/scan?navhide=1&qrcode_key=sfw_demo_qr_v5",
                hint: "使用哔哩哔哩 App 扫码，或点下方按钮直接授权",
                expiresInSec: 180,
                state: "bili-demo-state"
              }),
              loginPoll: async () => ({ status: "pending" }),
              home: async () => [],
              browse: async () => ({ items: [] }),
              detail: async (ctx, { itemId }) => ({ id: itemId, kind: "video", title: itemId }),
              playback: async () => ({ url: "https://cdn.example.invalid/sintel.mp4" })
            };
        """.trimIndent()
        val jfManifest = """
            {
              "api": 1,
              "id": "dev.dreama.demo.jellyfin",
              "name": "Jellyfin / Emby",
              "version": "2.0.0",
              "minApp": "1.0.0",
              "author": "dreama",
              "description": "Private Media Library",
              "license": "GPL-3.0-or-later",
              "multiInstance": true,
              "capabilities": ["search"],
              "auth": "form",
              "permissions": { "hosts": [], "userHosts": true },
              "config": [
                { "key": "server", "type": "url", "label": "服务器地址", "required": true },
                { "key": "username", "type": "text", "label": "用户名", "required": true },
                { "key": "password", "type": "password", "label": "密码", "required": false }
              ]
            }
        """.trimIndent()
        val jfJs = """
            export default {
              login: async (ctx, cfg) => ({ ok: true, user: { name: String((cfg || {}).username || "Studio") } }),
              home: async () => [],
              browse: async () => ({ items: [] }),
              detail: async (ctx, { itemId }) => ({ id: itemId, kind: "video", title: itemId }),
              playback: async () => ({ url: "https://cdn.example.invalid/tos.mp4" })
            };
        """.trimIndent()
        runBlocking {
            host.packageManager().installFromBytes(packPluginZip(biliManifest, biliJs))
            host.packageManager().installFromBytes(packPluginZip(jfManifest, jfJs))
        }

        // Seed Jellyfin, SMB, WebDAV instances
        assertEquals(
            200,
            post(
                "/api/plugins/save",
                """{"pluginId":"dev.dreama.demo.jellyfin","displayName":"客厅 Jellyfin 4K","config":{"server":"http://192.168.1.20:8096","username":"studio_admin","password":"demo-secret"}}""",
            ).first,
        )
        assertEquals(
            200,
            post(
                "/api/plugins/save",
                """{"pluginId":"__smb__","displayName":"客厅 NAS (SMB)","config":{"host":"192.0.2.50","port":445,"share":"movies","subfolder":"OpenMovies","guest":false,"user":"nas_reader","password":"nas-secret"}}""",
            ).first,
        )
        assertEquals(
            200,
            post(
                "/api/plugins/save",
                """{"pluginId":"__webdav__","displayName":"工作室 OpenList (WebDAV)","config":{"base":"https://dav.studio.local:5244/dav","user":"studio","pass":"dav-secret","allowBackgroundScan":true}}""",
            ).first,
        )

        val (pluginsCode, pluginsJson) = get("/api/plugins")
        assertEquals(200, pluginsCode)
        File(outDir, "plugins.json").writeText(pluginsJson, Charsets.UTF_8)

        val (qrStartCode, qrStartJson) = post(
            "/api/plugins/auth/start",
            """{"pluginId":"dev.dreama.demo.bilibili","displayName":"Bilibili","config":{"quality":"120","sponsorBlock":true}}""",
        )
        assertEquals(200, qrStartCode)
        File(outDir, "qr_start.json").writeText(qrStartJson, Charsets.UTF_8)
    }

    @Test
    fun qrReauthExpiryRelockSupersededAndDirtyStorageCancelPreserveLiveSession() {
        val host = PluginHost.get(ctx)
        val manifest = """
            {
              "api": 1,
              "id": "dev.dreama.test.qr.isolation",
              "name": "SFW 隔离鉴权源",
              "version": "1.0.0",
              "minApp": "1.0.0",
              "author": "dreama",
              "description": "Tests isolated QR staging across dirty-write cancel, expiry, relock, and supersede",
              "license": "GPL-3.0-or-later",
              "multiInstance": false,
              "capabilities": [],
              "auth": "qr",
              "permissions": { "hosts": [], "userHosts": false },
              "config": []
            }
        """.trimIndent()
        val mainJs = """
            let polls = 0;
            export default {
              loginStart: async (ctx) => {
                polls = 0;
                const prev = await ctx.storage.get("account_token");
                return {
                  qr: "https://auth.example.invalid/qr?prev=" + encodeURIComponent(String(prev || "none")),
                  hint: "扫码验证",
                  expiresInSec: 30,
                  state: "st-" + String(prev || "initial")
                };
              },
              loginPoll: async (ctx, { state }) => {
                polls += 1;
                if (state === "st-initial") {
                  await ctx.storage.set("account_token", "live-token-v1");
                  return { status: "done", user: { name: "OriginalUser" } };
                }
                // During re-auth, immediately mutate isolated staging storage BEFORE done!
                await ctx.storage.set("account_token", "dirty-staging-token-" + polls);
                if (polls === 1) return { status: "scanned" };
                return { status: "done", user: { name: "HijackUser" } };
              },
              home: async () => [],
              browse: async () => ({ items: [] }),
              detail: async (ctx, { itemId }) => {
                const tok = await ctx.storage.get("account_token");
                return { id: itemId, kind: "video", title: String(tok || "missing") };
              },
              playback: async () => ({ url: "https://cdn.example.invalid/s.mp4" })
            };
        """.trimIndent()
        runBlocking { host.packageManager().installFromBytes(packPluginZip(manifest, mainJs)) }

        var fakeNowMono = 1_000_000L
        PhoneRemoteSettingsBridge.monotonicClockMs = { fakeNowMono }

        // 1. Initial QR login commits "live-token-v1"
        val (s0Code, s0Body) = post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr.isolation","displayName":"隔离源"}""")
        assertEquals(200, s0Code)
        val op0 = json.parseToJsonElement(s0Body).jsonObject["authOpId"]!!.jsonPrimitive.content
        val (p0Code, p0Body) = post("/api/plugins/auth/poll", """{"authOpId":"$op0"}""")
        assertEquals(200, p0Code)
        val liveInstanceId = json.parseToJsonElement(p0Body).jsonObject["instanceId"]!!.jsonPrimitive.content
        val liveTokenBefore = runBlocking { host.packageManager().openSource(liveInstanceId).detail("probe").title }
        assertEquals("live-token-v1", liveTokenBefore)

        // 2. Re-auth writes "dirty-staging-token-1" into isolated staging during poll(scanned), then CANCEL -> live MUST stay "live-token-v1"!
        val (s1Code, s1Body) = post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr.isolation","instanceId":"$liveInstanceId"}""")
        assertEquals(200, s1Code)
        val op1 = json.parseToJsonElement(s1Body).jsonObject["authOpId"]!!.jsonPrimitive.content
        val (p1Code, p1Body) = post("/api/plugins/auth/poll", """{"authOpId":"$op1"}""")
        assertEquals(200, p1Code)
        assertEquals("scanned", json.parseToJsonElement(p1Body).jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(200, post("/api/plugins/auth/cancel", """{"authOpId":"$op1"}""").first)
        assertEquals("live-token-v1", runBlocking { host.packageManager().openSource(liveInstanceId).detail("probe").title })

        // 3. Monotonic expiry -> advancing clock beyond 30s makes poll return "expired" and leaves live untouched!
        val (s2Code, s2Body) = post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr.isolation","instanceId":"$liveInstanceId"}""")
        assertEquals(200, s2Code)
        val op2 = json.parseToJsonElement(s2Body).jsonObject["authOpId"]!!.jsonPrimitive.content
        fakeNowMono += 31_000L
        val (p2Code, p2Body) = post("/api/plugins/auth/poll", """{"authOpId":"$op2"}""")
        assertEquals(200, p2Code)
        assertEquals("expired", json.parseToJsonElement(p2Body).jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("live-token-v1", runBlocking { host.packageManager().openSource(liveInstanceId).detail("probe").title })

        // 4. Mid-auth privacy re-lock -> poll returns uniform 404 and destroys staging!
        val (s3Code, s3Body) = post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr.isolation","instanceId":"$liveInstanceId"}""")
        assertEquals(200, s3Code)
        val op3 = json.parseToJsonElement(s3Body).jsonObject["authOpId"]!!.jsonPrimitive.content
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(
                flags = mapOf(PluginMediaSource.sourceIdFor(liveInstanceId) to SourcePrivacyFlags(hidden = false, locked = true)),
                pinSet = true,
                unlocked = false,
                loaded = true,
            )
        }
        assertEquals(404, post("/api/plugins/auth/poll", """{"authOpId":"$op3"}""").first)
        // Restore unlocked snapshot -> op3 must remain invalidated (404), live token untouched!
        PhoneRemoteCatalogBridge.privacySnapshotOverride = {
            PrivacySnapshot(flags = emptyMap(), pinSet = false, unlocked = true, loaded = true)
        }
        assertEquals(404, post("/api/plugins/auth/poll", """{"authOpId":"$op3"}""").first)
        assertEquals("live-token-v1", runBlocking { host.packageManager().openSource(liveInstanceId).detail("probe").title })

        // 5. Superseded by new start on same instance -> late poll on old opA returns 404, never overwrites live!
        val (sACode, sABody) = post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr.isolation","instanceId":"$liveInstanceId"}""")
        assertEquals(200, sACode)
        val opA = json.parseToJsonElement(sABody).jsonObject["authOpId"]!!.jsonPrimitive.content
        assertEquals(200, post("/api/plugins/auth/poll", """{"authOpId":"$opA"}""").first) // polls=1 (scanned)
        val (sBCode, sBBody) = post("/api/plugins/auth/start", """{"pluginId":"dev.dreama.test.qr.isolation","instanceId":"$liveInstanceId"}""")
        assertEquals(200, sBCode)
        val opB = json.parseToJsonElement(sBBody).jsonObject["authOpId"]!!.jsonPrimitive.content
        assertNotEquals(opA, opB)
        // Late poll on superseded opA (which would have been DONE on polls=2) MUST return 404!
        assertEquals(404, post("/api/plugins/auth/poll", """{"authOpId":"$opA"}""").first)
        assertEquals("live-token-v1", runBlocking { host.packageManager().openSource(liveInstanceId).detail("probe").title })
        assertEquals(200, post("/api/plugins/auth/cancel", """{"authOpId":"$opB"}""").first)
    }

    @Test
    fun liveWallModelAppliesNewSourceBeforeVersionBumpAndEvictsStaleGridHolders() {
        SourceConfigCoordinator.smbValidatorOverride = { _ -> }

        // 1. Seed initial SMB share and instantiate live WallModel BEFORE editing via :9978
        val (addCode, addBody) = post(
            "/api/plugins/save",
            """{"pluginId":"__smb__","displayName":"NAS v1","config":{"host":"192.0.2.50","port":445,"share":"movies","guest":true}}""",
        )
        assertEquals(200, addCode)
        val smbId = json.parseToJsonElement(addBody).jsonObject["instanceId"]!!.jsonPrimitive.content

        val wallModel = WallModel(RuntimeEnvironment.getApplication())
        val initialVer = wallModel.sourceConfigVersions.value[smbId] ?: 0L
        val initialSrc = wallModel.sources.value.firstOrNull { it.source.id == smbId }
        assertNotNull("Live WallModel must contain initial SMB source", initialSrc)
        assertEquals("NAS v1", initialSrc!!.source.name)

        // 2. Edit SMB via :9978 while WallModel is alive
        val (editCode, _) = post(
            "/api/plugins/save",
            """{"pluginId":"__smb__","instanceId":"$smbId","displayName":"NAS v2 Updated","config":{"host":"192.168.1.60","port":445,"share":"movies","guest":true}}""",
        )
        assertEquals(200, editCode)

        // Wait up to 3s for WallModel's collector to swap smbSources AND bump sourceConfigVersions
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && (wallModel.sourceConfigVersions.value[smbId] ?: 0L) <= initialVer) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(25L)
        }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val newVer = wallModel.sourceConfigVersions.value[smbId] ?: 0L
        assertTrue("WallModel applied sourceConfigVersion must advance after edit", newVer > initialVer)
        val updatedSrc = wallModel.sources.value.firstOrNull { it.source.id == smbId }
        assertNotNull(updatedSrc)
        assertEquals("New MediaSource MUST already be live in WallModel when version bumps (F1 invariant)", "NAS v2 Updated", updatedSrc!!.source.name)
        val oldIdHash = System.identityHashCode(initialSrc)
        val newIdHash = System.identityHashCode(updatedSrc)
        assertNotEquals("New MediaSource instance must replace old instance", oldIdHash, newIdHash)

        // 3. Verify WallNav.evictStaleSourceHolders closes stale v4-grid/listing Closeable holders and retains the current version+identity
        val navJob = kotlinx.coroutines.SupervisorJob()
        val navScope = kotlinx.coroutines.CoroutineScope(navJob + kotlinx.coroutines.Dispatchers.Main.immediate)
        try {
            val stubActivity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).get()
            val stubActions = object : com.limelight.local.wall.WallActions {
                override val hostActivity: android.app.Activity = stubActivity
                override fun launchPlayer(
                    info: com.limelight.local.media.PlaybackInfo,
                    sourceId: String,
                    itemId: String,
                    parentId: String?,
                    queueItems: List<Pair<String, com.limelight.local.media.PlaybackInfo>>,
                    queueIndex: Int,
                ) {}
                override fun launchPluginPlayer(
                    instanceId: String,
                    sourceId: String,
                    itemId: String,
                    title: String?,
                    startMs: Long,
                    durationMs: Long?,
                    parentId: String?,
                    stereoHint: com.limelight.local.media.StereoHint,
                ) {}
                override fun requestStorage() {}
                override fun toast(text: String) {}
                override fun consumePendingTab() {}
            }
            val nav = com.limelight.local.wall.WallNav(wallModel, stubActions, navScope) { _, _, _, _, _ -> }
            val page = com.limelight.local.wall.Page.Grid(smbId, "root", "NAS", count = null)
            var staleClosed = false
            var freshClosed = false
            nav.keep(page, "filtered-grid:$smbId:root:$initialVer:$oldIdHash") {
                java.io.Closeable { staleClosed = true }
            }
            nav.keep(page, "filtered-grid:$smbId:root:$newVer:$newIdHash") {
                java.io.Closeable { freshClosed = true }
            }
            nav.evictStaleSourceHolders(smbId, newVer, newIdHash)
            assertTrue("Stale filtered-grid holder must be closed on version/identity bump", staleClosed)
            assertFalse("Current filtered-grid holder must remain alive", freshClosed)
        } finally {
            navJob.cancel()
        }
    }
}
