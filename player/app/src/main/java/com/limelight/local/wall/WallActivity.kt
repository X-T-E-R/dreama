package com.limelight.local.wall

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.limelight.LimeLog
import com.limelight.local.LocalPlayerXR
import com.limelight.local.PluginPlayerLaunch
import com.limelight.local.WebDav
import com.limelight.local.airplay.AirPlayService
import com.limelight.local.dlna.CastReceiver
import com.limelight.local.library.LibraryScanner
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.StereoHint
import com.limelight.local.playback.VrLaunchHelper
import com.limelight.local.plugin.PluginHostGuards
import com.limelight.local.privacy.PrivacyLaunchGate
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.remote.PhonePushPayload
import com.limelight.local.remote.PhoneRemoteBridge
import com.limelight.local.remote.PhoneRemoteCommand
import com.limelight.local.remote.PhoneRemoteHandler
import com.limelight.local.remote.RemoteActionResult
import com.limelight.local.remote.RemoteConsoleDiscovery
import com.limelight.local.remote.RemoteOpenTarget
import com.limelight.local.remote.RemotePlaybackState
import com.limelight.local.stream.StreamSessionBridge
import com.limelight.local.usb.UsbVolumeHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * depth3d's single 2D entry point: Home, Library, Cast & PC Streaming, and Settings.
 */
class WallActivity : ComponentActivity(), WallActions {
    private val model: WallModel by viewModels()
    private val pendingTab = MutableStateFlow<Tab?>(null)
    private val pendingPlayback = MutableStateFlow<Bundle?>(null)
    private val _pendingRemoteTarget = MutableStateFlow<RemoteOpenTarget?>(null)

    override val pendingRemoteTarget: StateFlow<RemoteOpenTarget?>
        get() = _pendingRemoteTarget.asStateFlow()

    override fun consumePendingRemoteTarget() {
        _pendingRemoteTarget.value = null
    }

    override fun remoteConsoleDiscovery(): RemoteConsoleDiscovery =
        PhoneRemoteBridge.consoleDiscovery(this)

    // The storage prompt can be asked for from the wall, and Android stops
    // showing it once refused twice; then the wall's button opens app info
    private var askedByUser = false
    private val storage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            model.refresh(LocalVideoSource.ID)
            model.triggerStaleLibraryScans()
        } else if (askedByUser && !shouldShowRequestPermissionRationale(LocalVideoSource.permission)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        askedByUser = false
    }

    private val usbSafPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val treeUri = res.data?.data ?: return@registerForActivityResult
        UsbVolumeHelper.persistSafTreeUri(this, treeUri)
        model.reloadUsbSources()
    }

    private val wallRemoteFallback = object : PhoneRemoteHandler {
        override fun currentState(): RemotePlaybackState = RemotePlaybackState(title = "Dreama 片库")

        override fun onCommand(command: PhoneRemoteCommand): RemoteActionResult =
            RemoteActionResult(false, "当前未在播放，可先通过投喂推送视频链接")

        override fun onPush(payload: PhonePushPayload): RemoteActionResult {
            return when (payload) {
                is PhonePushPayload.DirectStream -> {
                    val first = payload.target
                    val allEntries = listOf(first) + payload.playlist
                    val allowed = allEntries.all { entry ->
                        PrivacyLaunchGate.isPlaybackAllowedNow(
                            context = this@WallActivity,
                            pluginInstanceId = null,
                            sourceIdExtra = null,
                            dataUri = entry.streamUri,
                        )
                    }
                    if (!allowed) {
                        return RemoteActionResult(false, "未找到指定播放源")
                    }
                    val play = Intent(this@WallActivity, LocalPlayerXR::class.java)
                        .setData(Uri.parse(first.streamUri))
                        .putExtra(LocalPlayerXR.EXTRA_TITLE, first.title ?: first.streamUri.substringAfterLast('/'))
                    first.mimeType?.let { play.putExtra(LocalPlayerXR.EXTRA_MIME, it) }
                    if (first.requestHeaders.isNotEmpty()) {
                        val headerBundle = Bundle()
                        first.requestHeaders.forEach { (k, v) -> headerBundle.putString(k, v) }
                        play.putExtra(LocalPlayerXR.EXTRA_HEADERS, headerBundle)
                        first.requestHeaders["Authorization"]?.let { play.putExtra(LocalPlayerXR.EXTRA_AUTH, it) }
                    }
                    if (payload.playlist.size > 1) {
                        play.putStringArrayListExtra(
                            LocalPlayerXR.EXTRA_QUEUE_URIS,
                            ArrayList(payload.playlist.map { it.streamUri }),
                        )
                        play.putStringArrayListExtra(
                            LocalPlayerXR.EXTRA_QUEUE_TITLES,
                            ArrayList(payload.playlist.map { it.title ?: it.streamUri.substringAfterLast('/') }),
                        )
                        play.putExtra(LocalPlayerXR.EXTRA_QUEUE_INDEX, 0)
                    }
                    VrLaunchHelper.applyVrLaunchFlags(play)
                    runOnUiThread { startActivity(PrivacyLaunchGate.stamp(play)) }
                    RemoteActionResult(true, "已推送至头显开始播放")
                }
                is PhonePushPayload.BilibiliVideo -> {
                    val biliSource = model.sources.value.firstOrNull {
                        it.source.id.contains("bilibili", ignoreCase = true) ||
                            it.source.name.contains("bilibili", ignoreCase = true) ||
                            it.source.name.contains("哔哩")
                    }
                    if (biliSource != null) {
                        val instanceId = (biliSource as? com.limelight.local.plugin.PluginMediaSource)?.instanceId
                            ?: biliSource.source.id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX)
                        runOnUiThread {
                            launchPluginPlayer(
                                instanceId = instanceId,
                                sourceId = biliSource.source.id,
                                itemId = payload.bvid,
                                title = payload.bvid,
                                startMs = 0L,
                                durationMs = null,
                                parentId = null,
                            )
                        }
                        RemoteActionResult(true, "已向 B 站插件推送 ${payload.bvid}")
                    } else {
                        RemoteActionResult(false, "未找到已启用的 B 站插件实例 (${payload.bvid})")
                    }
                }
            }
        }

        override fun onUploadSubtitle(filename: String, content: ByteArray): RemoteActionResult =
            RemoteActionResult(false, "请先开始播放视频再上传字幕")
    }

    private var loggedHover = false
    private var loggedTouch = false

    override val hostActivity: Activity get() = this

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The wall is exported: extras another app built by hand must not crash it
        PrivacyLaunchGate.dropUnreadableExtras(intent)
        // Debug builds only: adb can hand over a WebDAV server (see WallDebugExtras)
        WallDebugExtras.takeWebDavServer(intent)?.let { WebDav.save(this, it) }
        applyInitialTab(intent)
        takePendingPlayback(intent)
        debugInstallPlugin(intent)
        if (savedInstanceState == null && !LocalVideoSource.hasPermission(this)) {
            storage.launch(LocalVideoSource.permission)
        }
        setContent { WallApp(model, this, pendingTab, pendingPlayback) }
        // The AirPlay receiver & :9978 Phone Remote Console run while the wall is open
        AirPlayService.start(this)
        PhoneRemoteBridge.attachWallFallback(wallRemoteFallback)
        PhoneRemoteBridge.registerWallOpenCallbacks(
            handler = wallRemoteFallback,
            onTarget = { target -> runOnUiThread { _pendingRemoteTarget.value = target } },
            onPlayNonPlugin = { target -> dispatchNonPluginPlayFromRemote(target) },
        )
        PhoneRemoteBridge.ensureStarted(this)
        drainPendingRemoteTarget()
        // The mockups assume a 1280 wide panel at about 24 px per degree;
        // what the headset really gives is worth knowing (ux-spec §8 #1)
        window.decorView.post {
            val v = window.decorView
            LimeLog.info(
                "depth3d: wall window ${v.width}x${v.height} px, density ${resources.displayMetrics.density}, " +
                    "${v.width / DESIGN_WIDTH} px per design unit",
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        PrivacyLaunchGate.dropUnreadableExtras(intent)
        setIntent(intent)
        applyInitialTab(intent)
        takePendingPlayback(intent)
        debugInstallPlugin(intent)
        drainPendingRemoteTarget()
    }

    private fun takePendingPlayback(intent: Intent?) {
        val pending = PrivacyLaunchGate.takePendingPlayback(intent) ?: return
        pendingPlayback.value = pending
    }

    override fun consumePendingPlayback() {
        pendingPlayback.value = null
    }

    override fun startPendingPlayback(pending: Bundle) {
        try {
            val intent = PrivacyLaunchGate.playerIntent(this, pending)
            VrLaunchHelper.applyVrLaunchFlags(intent)
            startActivity(intent)
        } catch (e: RuntimeException) {
            LimeLog.warning("depth3d: privacy: could not start the held playback: ${e.javaClass.simpleName}")
        }
    }

    private fun drainPendingRemoteTarget() {
        val pending = PhoneRemoteBridge.consumePendingWallTarget() ?: return
        if (pending is RemoteOpenTarget.PlaySourceItem) {
            CoroutineScope(Dispatchers.IO).launch {
                val res = dispatchNonPluginPlayFromRemote(pending)
                if (!res.ok) {
                    runOnUiThread { toast(res.message) }
                }
            }
        } else {
            _pendingRemoteTarget.value = pending
        }
    }

    private fun dispatchNonPluginPlayFromRemote(target: RemoteOpenTarget.PlaySourceItem): RemoteActionResult {
        if (SourcePrivacy.state.value.isExcluded(target.sourceId)) {
            return RemoteActionResult(false, "未找到播放源：${target.sourceId}")
        }
        val src = model.sources.value.firstOrNull { it.source.id == target.sourceId }
            ?: return RemoteActionResult(false, "未找到播放源：${target.sourceId}")
        if (PluginHostGuards.isPluginSource(src.source.kind)) {
            val instanceId = (src as? com.limelight.local.plugin.PluginMediaSource)?.instanceId
                ?: src.source.id.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX)
            runOnUiThread {
                launchPluginPlayer(
                    instanceId = instanceId,
                    sourceId = src.source.id,
                    itemId = target.itemId,
                    title = target.title,
                    startMs = target.startMs,
                    durationMs = null,
                    parentId = target.parentId,
                    siblingQueue = target.siblingQueue,
                )
            }
            return RemoteActionResult(true, "已在头显启动播放")
        }
        val resolved = try {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(6_000L) {
                    val info = src.playback(target.itemId)
                    PluginHostGuards.requireNonPluginPlayback(info)
                    info
                }
            }
        } catch (err: Throwable) {
            LimeLog.warning("depth3d: remote non-plugin play failed: ${err.javaClass.simpleName}")
            return RemoteActionResult(false, "无法解析该视频：${err.message ?: err.javaClass.simpleName}")
        } ?: return RemoteActionResult(false, "解析播放地址超时，请重试")

        val adjusted = if (target.startMs > 0L) resolved.copy(startPositionMs = target.startMs) else resolved
        runOnUiThread {
            launchPlayer(adjusted, target.sourceId, target.itemId, target.parentId)
        }
        return RemoteActionResult(true, "已在头显启动播放")
    }

    /**
     * Debug builds only: install a plugin package that adb pushed into this app's own
     * `files/plugins/` folder, without the in-headset confirmation card:
     *   am start -n …/com.limelight.local.wall.WallActivity --es install_plugin name.d3plugin
     * Release builds ignore the extra, so the permission card stays the only way in there.
     * The source still has to be signed in from the headset afterwards.
     */
    private fun debugInstallPlugin(intent: Intent?) {
        if (!com.limelight.BuildConfig.DEBUG) return
        val name = intent?.getStringExtra("install_plugin") ?: return
        intent.removeExtra("install_plugin")
        val dir = java.io.File(getExternalFilesDir(null), "plugins")
        val file = java.io.File(dir, name)
        if (name.contains('/') || name.contains("..") || !file.isFile) {
            LimeLog.warning("depth3d: debug plugin install: no such file in files/plugins: $name")
            return
        }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                model.pluginHost.awaitBuiltInReady()
                val pm = model.pluginHost.packageManager()
                val res = pm.installFromFile(file)
                pm.confirmPermissions(res.manifest.id)
                val created = if (model.pluginHost.store.listInstancesForPlugin(res.manifest.id).isEmpty()) {
                    pm.createInstance(pluginId = res.manifest.id, displayName = res.entity.name)
                    true
                } else {
                    false
                }
                model.pluginHost.notifyChanged()
                LimeLog.info(
                    "depth3d: debug plugin install ok: ${res.manifest.id} ${res.manifest.version}" +
                        " update=${res.isUpdate} instanceCreated=$created",
                )
            } catch (t: Throwable) {
                LimeLog.warning(
                    "depth3d: debug plugin install failed: ${t.javaClass.simpleName}: ${t.message?.take(200)}",
                )
            }
        }
    }

    // The DLNA cast receiver runs while the wall is in front (and the player
    // holds it while a film plays), never once the app is closed
    override fun onStart() {
        super.onStart()
        CastReceiver.hold(this)
        model.streaming.onStart()
        model.triggerStaleLibraryScans()
    }

    override fun onResume() {
        super.onResume()
        PhoneRemoteBridge.setWallForeground(wallRemoteFallback, true)
        drainPendingRemoteTarget()
    }

    override fun onPause() {
        PhoneRemoteBridge.setWallForeground(wallRemoteFallback, false)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        model.streaming.onStop()
        CastReceiver.release(this)
    }

    override fun onDestroy() {
        PhoneRemoteBridge.releaseWallFallback(wallRemoteFallback)
        if (isFinishing) {
            LibraryScanner.getIfInitialized()?.cancelAll()
            AirPlayService.stop(this)
        }
        super.onDestroy()
    }

    override fun onRestart() {
        super.onRestart()
        // Back from the player, streaming session or system settings: files may have
        // been added and a server may have come up; recompute Home once on return (§3.11.4).
        model.refreshAll()
        model.refreshHomeImmediate()
    }

    private fun applyInitialTab(intent: Intent?) {
        if (intent?.getStringExtra(StreamSessionBridge.EXTRA_INITIAL_TAB) == StreamSessionBridge.TAB_CAST) {
            pendingTab.value = Tab.Cast
        }
    }

    override fun consumePendingTab() {
        pendingTab.value = null
    }

    // Whether the controller ray reaches Compose as hover at all is the one
    // thing the hover design rests on (ux-spec §8 #9), so the first of each is logged
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        SourcePrivacy.onInteraction()
        if (!loggedHover && ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            loggedHover = true
            LimeLog.info("depth3d: first hover ${ev.x},${ev.y} source=0x${Integer.toHexString(ev.source)} tool=${ev.getToolType(0)}")
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        SourcePrivacy.onInteraction()
        if (!loggedTouch && ev.actionMasked == MotionEvent.ACTION_DOWN) {
            loggedTouch = true
            LimeLog.info("depth3d: first touch ${ev.x},${ev.y} source=0x${Integer.toHexString(ev.source)} tool=${ev.getToolType(0)}")
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun launchPlayer(
        info: PlaybackInfo,
        sourceId: String,
        itemId: String,
        parentId: String?,
        queueItems: List<Pair<String, PlaybackInfo>>,
        queueIndex: Int,
    ) {
        PluginHostGuards.requireNonPluginPlayback(info)
        val play = Intent(this, LocalPlayerXR::class.java)
            .setData(Uri.parse(info.url))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(LocalPlayerXR.EXTRA_TITLE, info.title)
            .putExtra(LocalPlayerXR.EXTRA_START_MS, info.startPositionMs)
            .putExtra(LocalPlayerXR.EXTRA_SOURCE_ID, sourceId)
            .putExtra(LocalPlayerXR.EXTRA_ITEM_ID, itemId)
        info.mimeType?.takeIf { it.isNotBlank() }?.let { play.putExtra(LocalPlayerXR.EXTRA_MIME, it) }
        parentId?.takeIf { it.isNotBlank() }?.let { play.putExtra(LocalPlayerXR.EXTRA_PARENT_ID, it) }
        if (info.stereoHint != StereoHint.MONO) {
            play.putExtra(LocalPlayerXR.EXTRA_STEREO_HINT, info.stereoHint.name)
        }
        if (info.headers.isNotEmpty()) {
            val headerBundle = Bundle()
            info.headers.forEach { (k, v) -> headerBundle.putString(k, v) }
            play.putExtra(LocalPlayerXR.EXTRA_HEADERS, headerBundle)
            info.headers["Authorization"]?.let { play.putExtra(LocalPlayerXR.EXTRA_AUTH, it) }
        }
        if (queueItems.size > 1) {
            play.putStringArrayListExtra(
                LocalPlayerXR.EXTRA_QUEUE_URIS,
                ArrayList(queueItems.map { it.second.url }),
            )
            play.putStringArrayListExtra(
                LocalPlayerXR.EXTRA_QUEUE_TITLES,
                ArrayList(queueItems.map { it.second.title }),
            )
            play.putStringArrayListExtra(
                LocalPlayerXR.EXTRA_QUEUE_IDS,
                ArrayList(queueItems.map { it.first }),
            )
            play.putExtra(LocalPlayerXR.EXTRA_QUEUE_INDEX, queueIndex.coerceIn(0, queueItems.lastIndex))
        }
        VrLaunchHelper.applyVrLaunchFlags(play)
        startActivity(PrivacyLaunchGate.stamp(play))
    }

    override fun launchPluginPlayer(
        instanceId: String,
        sourceId: String,
        itemId: String,
        title: String?,
        startMs: Long,
        durationMs: Long?,
        parentId: String?,
        stereoHint: StereoHint,
    ) {
        launchPluginPlayer(
            instanceId = instanceId,
            sourceId = sourceId,
            itemId = itemId,
            title = title,
            startMs = startMs,
            durationMs = durationMs,
            parentId = parentId,
            siblingQueue = emptyList(),
            stereoHint = stereoHint,
        )
    }

    override fun launchPluginPlayer(
        instanceId: String,
        sourceId: String,
        itemId: String,
        title: String?,
        startMs: Long,
        durationMs: Long?,
        parentId: String?,
        siblingQueue: List<Pair<String, String>>,
        stereoHint: StereoHint,
    ) {
        val intent = PluginPlayerLaunch.createIntent(
            context = this,
            instanceId = instanceId,
            sourceId = sourceId,
            itemId = itemId,
            title = title,
            startMs = startMs,
            durationMs = durationMs,
            parentId = parentId,
            siblingQueue = siblingQueue,
            stereoHint = stereoHint,
        )
        VrLaunchHelper.applyVrLaunchFlags(intent)
        startActivity(PrivacyLaunchGate.stamp(intent))
    }

    fun openUsbSafPicker() {
        usbSafPicker.launch(UsbVolumeHelper.createSafTreePickerIntent())
    }

    override fun requestStorage() {
        askedByUser = true
        storage.launch(LocalVideoSource.permission)
    }

    override fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
