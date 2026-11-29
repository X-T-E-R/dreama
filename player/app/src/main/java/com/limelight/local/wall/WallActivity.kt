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
import com.limelight.local.plugin.PluginHostGuards
import com.limelight.local.privacy.PrivacyLaunchGate
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.stream.StreamSessionBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * depth3d's single 2D entry point: Home, Library, Cast & PC Streaming, and Settings.
 */
class WallActivity : ComponentActivity(), WallActions {
    private val model: WallModel by viewModels()
    private val pendingTab = MutableStateFlow<Tab?>(null)

    /** A player intent from outside that waits for the 隐私密码 (see [PrivacyLaunchGate]). */
    private val pendingPlayback = MutableStateFlow<Bundle?>(null)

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
        // The AirPlay receiver runs while the wall is open
        AirPlayService.start(this)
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
    }

    /** Only the player's own hand-over (see [PrivacyLaunchGate.takePendingPlayback]). */
    private fun takePendingPlayback(intent: Intent?) {
        val pending = PrivacyLaunchGate.takePendingPlayback(intent) ?: return
        pendingPlayback.value = pending
    }

    override fun consumePendingPlayback() {
        pendingPlayback.value = null
    }

    override fun startPendingPlayback(pending: Bundle) {
        try {
            startActivity(PrivacyLaunchGate.playerIntent(this, pending))
        } catch (e: RuntimeException) {
            LimeLog.warning("depth3d: privacy: could not start the held playback: ${e.javaClass.simpleName}")
        }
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

    override fun onStop() {
        super.onStop()
        model.streaming.onStop()
        CastReceiver.release(this)
    }

    override fun onDestroy() {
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

    override fun launchPlayer(info: PlaybackInfo, sourceId: String, itemId: String, parentId: String?) {
        PluginHostGuards.requireNonPluginPlayback(info)
        val play = Intent(this, LocalPlayerXR::class.java)
            .setData(Uri.parse(info.url))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(LocalPlayerXR.EXTRA_TITLE, info.title)
            .putExtra(LocalPlayerXR.EXTRA_START_MS, info.startPositionMs)
            .putExtra(LocalPlayerXR.EXTRA_SOURCE_ID, sourceId)
            .putExtra(LocalPlayerXR.EXTRA_ITEM_ID, itemId)
        parentId?.takeIf { it.isNotBlank() }?.let { play.putExtra(LocalPlayerXR.EXTRA_PARENT_ID, it) }
        if (info.stereoHint != StereoHint.MONO) {
            play.putExtra(LocalPlayerXR.EXTRA_STEREO_HINT, info.stereoHint.name)
        }
        // The player takes one header, which is all WebDAV needs
        info.headers["Authorization"]?.let { play.putExtra(LocalPlayerXR.EXTRA_AUTH, it) }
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
        startActivity(
            PrivacyLaunchGate.stamp(
                PluginPlayerLaunch.createIntent(
                    context = this,
                    instanceId = instanceId,
                    sourceId = sourceId,
                    itemId = itemId,
                    title = title,
                    startMs = startMs,
                    durationMs = durationMs,
                    parentId = parentId,
                    stereoHint = stereoHint,
                ),
            ),
        )
    }

    override fun requestStorage() {
        askedByUser = true
        storage.launch(LocalVideoSource.permission)
    }

    override fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
