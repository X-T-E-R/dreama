package com.limelight.local.remote

import com.limelight.preferences.PreferenceConfiguration
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteVsrVfiContractTest {

    @Test
    fun normalizeVsrAndVfiModesSanitizesAliasesAndUnknowns() {
        assertEquals("off", PreferenceConfiguration.normalizeVsrMode(null))
        assertEquals("off", PreferenceConfiguration.normalizeVsrMode("invalid_mode"))
        assertEquals("auto", PreferenceConfiguration.normalizeVsrMode("AUTO"))
        assertEquals("fast", PreferenceConfiguration.normalizeVsrMode("fast"))
        assertEquals("live_action", PreferenceConfiguration.normalizeVsrMode("live-action"))
        assertEquals("anime", PreferenceConfiguration.normalizeVsrMode("anime"))
        assertEquals("cg", PreferenceConfiguration.normalizeVsrMode("cg"))

        assertEquals("off", PreferenceConfiguration.normalizeVfiMode(null))
        assertEquals("off", PreferenceConfiguration.normalizeVfiMode("off"))
        assertEquals("rife_2x", PreferenceConfiguration.normalizeVfiMode("rife_2x"))
        assertEquals("rife_2x", PreferenceConfiguration.normalizeVfiMode("rife"))
        assertEquals("rife_2x", PreferenceConfiguration.normalizeVfiMode("2x"))
    }

    @Test
    fun parseHealthJsonExtractsEnhancerVsrAndVfiCapabilities() {
        val raw = """
            {
              "ok": true,
              "gpu": "NVIDIA GeForce RTX 4090",
              "default_engine": "ultimate_dav2",
              "supported_codecs": ["hevc", "h264"],
              "engines": {
                "ultimate_dav2": {"label": "DAV2", "ready": true}
              },
              "enhancer": {
                "vsr_ready": true,
                "vfi_ready": true,
                "vsr_modes": ["off", "auto", "fast", "live_action", "anime", "cg"],
                "vfi_modes": ["off", "rife_2x"]
              }
            }
        """.trimIndent()
        val snap = RemoteStereoDiscovery.parseHealthJson(raw, 1234L)
        assertTrue(snap.reachable)
        assertTrue(snap.vsrReady)
        assertTrue(snap.vfiReady)
        assertEquals(listOf("off", "auto", "fast", "live_action", "anime", "cg"), snap.vsrModes)
        assertEquals(listOf("off", "rife_2x"), snap.vfiModes)

        val bareSnap = RemoteStereoDiscovery.parseHealthJson("""{"ok":true,"engines":{}}""", 1234L)
        assertFalse(bareSnap.vsrReady)
        assertFalse(bareSnap.vfiReady)
        assertEquals(listOf("off"), bareSnap.vsrModes)
    }

    @Test
    fun remoteStereoClientForwardsVsrAndVfiOnStartAndUpdateParams() {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            // 1. /session/start response
            server.enqueue(
                MockResponse().setBody(
                    """{"ok":true,"sessionId":"s1","generation":1,"streamUrl":"/stream/s1.ts?g=1","engine":"ultimate_dav2","codec":"hevc","vsrMode":"live_action","vfiMode":"rife_2x"}"""
                )
            )
            // 2. /session/s1/params response
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))

            val started = RemoteStereoClient.startSession(
                host = baseUrl,
                url = "https://example.com/movie.mp4",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
                codec = "hevc",
                audioTrackIndex = 0,
                inpaint = false,
                authToken = null,
                vsrMode = "live_action",
                vfiMode = "rife_2x",
            )
            assertTrue(started.ok)
            assertEquals("live_action", started.vsrMode)
            assertEquals("rife_2x", started.vfiMode)

            val startReq = server.takeRequest()
            assertEquals("/session/start", startReq.path)
            val startJson = JSONObject(startReq.body.readUtf8())
            assertEquals("live_action", startJson.getString("vsrMode"))
            assertEquals("rife_2x", startJson.getString("vfiMode"))

            val updated = RemoteStereoClient.updateParams(
                host = baseUrl,
                sessionId = "s1",
                multiplier = 1.2f,
                convergence = 0.1f,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                inpaint = false,
                authToken = null,
                vsrMode = "anime",
                vfiMode = "off",
            )
            assertTrue(updated)
            val paramsReq = server.takeRequest()
            assertEquals("/session/s1/params", paramsReq.path)
            val paramsJson = JSONObject(paramsReq.body.readUtf8())
            assertEquals("anime", paramsJson.getString("vsrMode"))
            assertEquals("off", paramsJson.getString("vfiMode"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webConsoleUiExposesSgsrVsrAndRifeControls() {
        val html = PhoneRemoteWebUi.renderIndexHtml("Quest 3S")
        assertTrue(html.contains("Qualcomm SGSR v1"))
        // Tab 1 (Playback Control) first-screen quick enhancement card
        assertTrue(html.contains("id=\"quickEnhanceCard\""))
        assertTrue(html.contains("id=\"grpQuickVsr\""))
        assertTrue(html.contains("id=\"chkQuickVfi\""))
        assertTrue(html.contains("id=\"chkQuickSgsr\""))
        // Tab 3 (Full Settings) synced controls
        assertTrue(html.contains("id=\"grpRemoteVsr\""))
        assertTrue(html.contains("id=\"chkOffloadVfi\""))
        assertTrue(html.contains("setQuickVsr('live_action')"))
        assertTrue(html.contains("setQuickVsr('anime')"))
        assertTrue(html.contains("setQuickVsr('cg')"))
        assertTrue(html.contains("setQuickVsr('fast')"))
        assertTrue(html.contains("setQuickVfi("))
        assertTrue(html.contains("rife_2x"))
        // Tab 1 quality/resolution, aspect ratio, single loop controls
        assertTrue(html.contains("id=\"qualityCard\""))
        assertTrue(html.contains("id=\"resolutionBadge\""))
        assertTrue(html.contains("id=\"qualityChips\""))
        assertTrue(html.contains("id=\"grpAspectRatio\""))
        assertTrue(html.contains("id=\"chkSingleLoop\""))
        assertTrue("Static Web UI must remain hardware-agnostic", html.contains("远程 GPU"))
    }

    @Test
    fun phase7dRemoteOffloadReconnectPolicyAndCommands() {
        // P0 Bug #3 ratchet: quality switch on eligible remote source MUST reconnect; local fallback MUST NOT.
        assertTrue(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = true,
                sourceEligibleForRemote = true,
                configuredEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                configuredHost = "http://192.168.1.50:9979",
            ),
        )
        assertFalse(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = false,
                sourceEligibleForRemote = true,
                configuredEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                configuredHost = "http://192.168.1.50:9979",
            ),
        )
        assertFalse(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = true,
                sourceEligibleForRemote = false,
                configuredEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                configuredHost = "http://192.168.1.50:9979",
            ),
        )
        assertFalse(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = true,
                sourceEligibleForRemote = true,
                configuredEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL,
                configuredHost = "http://192.168.1.50:9979",
            ),
        )
        assertFalse(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = true,
                sourceEligibleForRemote = true,
                configuredEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                configuredHost = "",
            ),
        )

        // F1 regression: verify end-to-end PaletteController + OffloadStereoState transition:
        // (a) Plugin quality swap tears down old remote session WITHOUT mutating palette.global.renderEngine
        //     to LOCAL, so post-commit reconnect MUST return true and keep remote engine + VSR/VFI intact.
        // (b) True local fallback mutates palette.setRenderEngine(LOCAL), so reconnect MUST return false.
        val pal = com.limelight.local.PaletteController(
            initialGlobal = com.limelight.local.GlobalPaletteSettings(
                renderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                offloadHost = "http://192.168.1.50:9979",
                offloadVsrMode = "real",
                offloadVfiMode = "rife_2x",
            ),
        )
        val stereoState = com.limelight.local.OffloadStereoTransitionState()
        stereoState.armStartupHold()
        stereoState.beginReturningToLocal()
        // Swap path preserves palette.global.renderEngine (does NOT call palette.setRenderEngine(LOCAL))
        assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2, pal.global.renderEngine)
        assertTrue(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = true,
                sourceEligibleForRemote = true,
                configuredEngine = pal.global.renderEngine,
                configuredHost = pal.global.offloadHost,
            ),
        )
        assertEquals("real", pal.global.offloadVsrMode)
        assertEquals("rife_2x", pal.global.offloadVfiMode)
        // Abandon clears startupHold cleanly without hanging video picture hold
        stereoState.armStartupHold()
        assertTrue(stereoState.clearStartupHold())
        assertFalse(stereoState.isStartupHoldActive())

        // True local fallback flips palette to LOCAL -> reconnect MUST stay false
        pal.setRenderEngine(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL)
        assertFalse(
            RemoteOffloadReconnectPolicy.shouldReconnectAfterPluginSwap(
                reconnectAllowed = true,
                sourceEligibleForRemote = true,
                configuredEngine = pal.global.renderEngine,
                configuredHost = pal.global.offloadHost,
            ),
        )

        // :9978 command parsing & state serialization for quality / aspect / singleLoop
        assertEquals(
            PhoneRemoteCommand.SelectQuality("720p"),
            PhoneRemoteServer.parseCommand("select_quality", "720p"),
        )
        assertEquals(
            PhoneRemoteCommand.SetAspectRatio("21:9"),
            PhoneRemoteServer.parseCommand("aspect_ratio", "21:9"),
        )
        assertEquals(
            PhoneRemoteCommand.SetSingleLoop(true),
            PhoneRemoteServer.parseCommand("single_loop", "1"),
        )
        val json = JSONObject(
            PhoneRemoteServer.serializeState(
                RemotePlaybackState(
                    title = "Sintel",
                    qualities = listOf(
                        RemoteQualityOption("direct", "原画直连"),
                        RemoteQualityOption("720p", "720P"),
                    ),
                    activeQualityId = "direct",
                    resolutionBadge = "4K · 3840×2160",
                    aspectRatio = "21:9",
                    singleLoop = true,
                ),
            ),
        )
        assertEquals("direct", json.getString("activeQualityId"))
        assertEquals("4K · 3840×2160", json.getString("resolutionBadge"))
        assertEquals("21:9", json.getString("aspectRatio"))
        assertTrue(json.getBoolean("singleLoop"))
        assertEquals(2, json.getJSONArray("qualities").length())
    }
}
