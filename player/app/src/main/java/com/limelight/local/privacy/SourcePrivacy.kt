package com.limelight.local.privacy

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BadParcelableException
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.limelight.LimeLog
import com.limelight.local.LocalPlayerXR
import com.limelight.local.WebDav
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WebDavSource
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.smb.SmbPaths
import com.limelight.local.smb.SmbStore
import com.limelight.local.usb.UsbVolumeHelper
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The process-wide source privacy runtime: one [PrivacyController] over `wall.db`, plus what
 * locks it — the last activity stopping (the app went to the background), the screen turning
 * off (the headset came off), and a 10 minute idle timer fed by the wall's input events. No
 * unlock happens while no activity is started or the screen is off.
 *
 * 忘记密码 runs here too, on this process-wide scope: an activity that closes does not stop it,
 * and one the process lost half way is carried on as soon as the stored state is read.
 *
 * Started from `MoonlightApplication.onCreate`, before any activity can ask.
 */
object SourcePrivacy {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val unloaded = MutableStateFlow(PrivacySnapshot.UNLOADED)

    @Volatile
    private var controller: PrivacyController? = null

    @Volatile
    private var appContext: Context? = null

    private val resetListeners = CopyOnWriteArrayList<ForgottenPinReset.Listener>()
    private var resetJob: Deferred<Set<String>>? = null
    private val _resetRunning = MutableStateFlow(false)

    /** Whether a 忘记密码 is running in this process right now (one carried on at start too). */
    val resetRunning: StateFlow<Boolean> = _resetRunning.asStateFlow()

    /**
     * Stamped on the player intents the app builds itself, so the exported player can tell them
     * from intents other apps send. New for every process and never written anywhere.
     */
    val launchToken: String by lazy {
        val bytes = ByteArray(16).also(SecureRandom()::nextBytes)
        bytes.joinToString("") { "%02x".format(it) }
    }

    val state: StateFlow<PrivacySnapshot> get() = controller?.state ?: unloaded

    @JvmStatic
    val isInitialized: Boolean get() = controller != null

    fun controller(): PrivacyController = controller ?: error("SourcePrivacy.initialize was not called")

    @JvmStatic
    fun initialize(app: Application) {
        if (controller != null) return
        synchronized(this) {
            if (controller != null) return
            appContext = app
            val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            lateinit var counter: StartedActivityCounter
            val session = PrivacySession(
                clock = SystemClock::elapsedRealtime,
                // In front, with the screen on: a PIN check that ends after either went never opens it
                canUnlockNow = { counter.inForeground && power?.isInteractive != false },
            )
            val c = PrivacyController(
                repo = PrivacyRepository(WallDatabase.get(app).privacy()),
                session = session,
                monotonic = SystemClock::elapsedRealtime,
            )
            controller = c
            counter = StartedActivityCounter {
                if (session.onAppBackground()) scope.launch { c.syncSession() }
            }
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) = counter.onStart()
                override fun onActivityStopped(activity: Activity) = counter.onStop(activity.isChangingConfigurations)
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })
            // SCREEN_OFF is a protected broadcast only the system sends, and all it can do here is
            // lock. Exported, because below Android 13 ContextCompat builds NOT_EXPORTED from a
            // signature permission the sender must hold, and nothing is gained by relying on that.
            try {
                ContextCompat.registerReceiver(
                    app,
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            if (intent.action == Intent.ACTION_SCREEN_OFF && session.onScreenOff()) {
                                scope.launch { c.syncSession() }
                            }
                        }
                    },
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    ContextCompat.RECEIVER_EXPORTED,
                )
            } catch (e: RuntimeException) {
                // Leaves background and idle locking; the app must still start
                LimeLog.warning("depth3d: privacy: could not watch the screen turning off: ${e.javaClass.simpleName}")
            }
            scope.launch {
                try {
                    c.load()
                } catch (t: Throwable) {
                    // Stays unloaded, which shows nothing that could be protected
                    LimeLog.warning("depth3d: privacy: could not read source privacy: ${t.javaClass.simpleName}")
                    return@launch
                }
                if (c.state.value.resetPending) {
                    LimeLog.info("depth3d: privacy: carrying on with a 忘记密码 that was cut short")
                    resetForgottenPin()
                }
            }
            scope.launch { runIdleTimer(c) }
        }
    }

    /**
     * 忘记密码 (see [ForgottenPinReset]) on this process-wide scope; a call while one is running
     * returns that one. Awaiting the result from a UI scope is safe: cancelling the wait does not
     * cancel the reset. A reset that fails leaves its list stored and runs again at next start.
     */
    fun resetForgottenPin(): Deferred<Set<String>> = synchronized(this) {
        resetJob?.takeIf { it.isActive }?.let { return it }
        val c = controller()
        val app = appContext ?: error("SourcePrivacy.initialize was not called")
        _resetRunning.value = true
        val job = scope.async {
            try {
                ForgottenPinReset(c, AppForgottenPinOps(app) { resetListeners.toList() }).run()
            } catch (t: Throwable) {
                LimeLog.warning("depth3d: privacy: 忘记密码 stopped before it was done: ${t.javaClass.simpleName}")
                throw t
            }
        }
        resetJob = job
        job.invokeOnCompletion { synchronized(this) { if (resetJob === job) _resetRunning.value = false } }
        job
    }

    val isResetRunning: Boolean get() = synchronized(this) { resetJob?.isActive == true }

    /** The wall, while it is up, drops what it holds for the sources 忘记密码 deletes. */
    fun addResetListener(listener: ForgottenPinReset.Listener) {
        resetListeners += listener
    }

    fun removeResetListener(listener: ForgottenPinReset.Listener) {
        resetListeners -= listener
    }

    private suspend fun runIdleTimer(c: PrivacyController) {
        c.session.unlocked.collectLatest { unlocked ->
            if (!unlocked) return@collectLatest
            while (c.session.isUnlocked) {
                val remaining = c.session.idleRemainingMs()
                if (remaining <= 0L) {
                    if (c.checkIdle()) break
                } else {
                    delay(remaining.coerceIn(250L, 60_000L))
                }
            }
        }
    }

    /** Wall input (touch, ray hover): keeps an open session open, or locks one that ran out. */
    @JvmStatic
    fun onInteraction() {
        val c = controller ?: return
        if (c.session.onInteraction()) scope.launch { c.syncSession() }
    }

    fun lockNow() {
        val c = controller ?: return
        scope.launch { c.lock(LockReason.MANUAL) }
    }

    @JvmStatic
    fun isTrustedLaunch(token: String?): Boolean = token != null && token == launchToken

    /**
     * For the player's main thread: whether a playback of [sourceIds] may start (see
     * [PrivacySnapshot.launchVerdict]). Waits briefly for the first read on a cold start and
     * answers [LaunchVerdict.NEEDS_PIN] if it cannot tell, so the wall decides once it knows.
     */
    @JvmStatic
    fun launchVerdictBlocking(sourceIds: Collection<String>, timeoutMs: Long = 1_500L): LaunchVerdict {
        if (sourceIds.isEmpty()) return LaunchVerdict.PLAY
        val c = controller ?: return LaunchVerdict.NEEDS_PIN
        val snapshot = c.state.value.takeIf { it.loaded }
            ?: runBlocking { withTimeoutOrNull(timeoutMs) { c.awaitLoaded() } }
            ?: return LaunchVerdict.NEEDS_PIN
        return snapshot.launchVerdict(sourceIds)
    }
}

/**
 * Keeps intents from outside the app (another app, adb, a stale task) from playing a protected
 * source while the session is locked, or a hidden one at all. The player hands such an intent
 * to the wall (stamped, so the wall knows the hand-over is the app's own), which asks for the
 * PIN and then starts the player again with [EXTRA_TOKEN], or says the source is hidden.
 *
 * Only intents that name a configured source are checked: a plugin instance, a source id, an
 * `smb://` URL of a saved share, or a URL under the saved WebDAV server. A file another app
 * opens with the player, and a DLNA cast (stamped by the in-app receiver), name none.
 */
object PrivacyLaunchGate {
    const val EXTRA_TOKEN = "privacy_launch_token"

    /** On the wall's intent: the player extras to start again once the PIN is in. */
    const val EXTRA_PENDING_PLAYBACK = "privacy_pending_playback"
    private const val KEY_DATA = "data"

    private val STRING_EXTRAS = listOf(
        LocalPlayerXR.EXTRA_TITLE,
        LocalPlayerXR.EXTRA_SOURCE_ID,
        LocalPlayerXR.EXTRA_ITEM_ID,
        LocalPlayerXR.EXTRA_PARENT_ID,
        LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID,
        LocalPlayerXR.EXTRA_AUTH,
        LocalPlayerXR.EXTRA_MIME,
        LocalPlayerXR.EXTRA_STEREO_HINT,
    )
    private val LONG_EXTRAS = listOf(LocalPlayerXR.EXTRA_START_MS, LocalPlayerXR.EXTRA_DURATION_MS)

    @JvmStatic
    fun stamp(intent: Intent): Intent = intent.putExtra(EXTRA_TOKEN, SourcePrivacy.launchToken)

    /**
     * The configured sources a player intent plays from (legacy single-WebDAV overload for tests).
     */
    fun candidateSourceIds(
        pluginInstanceId: String?,
        sourceIdExtra: String?,
        dataUri: String?,
        smbSourceIdFor: (String) -> String?,
        webDavBase: String?,
    ): Set<String> = candidateSourceIds(
        pluginInstanceId = pluginInstanceId,
        sourceIdExtra = sourceIdExtra,
        dataUri = dataUri,
        smbSourceIdFor = smbSourceIdFor,
        webDavServers = webDavBase?.let { listOf(WebDavSource.ID to it) }.orEmpty(),
        usbSourceIdsFor = { emptySet() },
    )

    /**
     * The configured sources a player intent or URI plays from across plugins, explicit sourceId,
     * SMB shares, ALL configured multi-WebDAV servers (by normalized origin, effective port, and
     * path segment), and mounted USB OTG / persisted SAF tree volumes. Overlapping matches all
     * contribute so strict protection wins.
     */
    fun candidateSourceIds(
        pluginInstanceId: String?,
        sourceIdExtra: String?,
        dataUri: String?,
        smbSourceIdFor: (String) -> String?,
        webDavServers: List<Pair<String, String>>,
        usbSourceIdsFor: (String) -> Set<String> = { emptySet() },
    ): Set<String> {
        val out = LinkedHashSet<String>()
        pluginInstanceId?.trim()?.takeIf { it.isNotEmpty() }?.let { out += PluginMediaSource.sourceIdFor(it) }
        sourceIdExtra?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        if (!dataUri.isNullOrBlank()) {
            if (dataUri.startsWith("smb://", ignoreCase = true)) {
                smbSourceIdFor(dataUri)?.let { out += it }
                SmbPaths.parse(dataUri)?.sourceId?.let { out += it }
            } else {
                for ((davId, davBase) in webDavServers) {
                    if (isUnderBase(dataUri, davBase)) {
                        out += davId
                    }
                }
                out += usbSourceIdsFor(dataUri)
            }
        }
        return out
    }

    /** Resolves all candidate source IDs for an app-side URI / source / plugin target. */
    @JvmStatic
    fun candidateSourceIdsForApp(
        context: Context,
        pluginInstanceId: String? = null,
        sourceIdExtra: String? = null,
        dataUri: String? = null,
    ): Set<String> {
        val app = context.applicationContext ?: context
        val smbStore = SmbStore.of(app)
        val davServers = WebDav.loadAll(app).map { it.id to it.base }
        return candidateSourceIds(
            pluginInstanceId = pluginInstanceId,
            sourceIdExtra = sourceIdExtra,
            dataUri = dataUri,
            smbSourceIdFor = { url -> SmbPaths.parse(url)?.let(smbStore::resolve)?.id },
            webDavServers = davServers,
            usbSourceIdsFor = { uri -> UsbVolumeHelper.resolveSourceIdsForUri(app, uri) },
        )
    }

    internal fun isUnderBase(url: String, base: String): Boolean {
        val b = base.trim().trimEnd('/')
        if (b.isEmpty()) return false
        val parsedUrl = runCatching { URI(url.trim()) }.getOrNull()
        val parsedBase = runCatching { URI(b) }.getOrNull()
        if (parsedUrl != null && parsedBase != null &&
            !parsedUrl.scheme.isNullOrEmpty() && !parsedBase.scheme.isNullOrEmpty() &&
            !parsedUrl.host.isNullOrEmpty() && !parsedBase.host.isNullOrEmpty()
        ) {
            if (!parsedUrl.scheme.equals(parsedBase.scheme, ignoreCase = true)) return false
            if (!parsedUrl.host.equals(parsedBase.host, ignoreCase = true)) return false
            val urlPort = effectivePort(parsedUrl)
            val basePort = effectivePort(parsedBase)
            if (urlPort != basePort) return false
            val basePath = (parsedBase.rawPath ?: "").trimEnd('/')
            val urlPath = (parsedUrl.rawPath ?: "")
            if (basePath.isEmpty()) {
                return urlPath.isEmpty() || urlPath.startsWith("/")
            }
            if (!urlPath.startsWith(basePath)) return false
            return urlPath.length == basePath.length || urlPath[basePath.length] == '/'
        }
        if (!url.regionMatches(0, b, 0, b.length, ignoreCase = true)) return false
        return url.length == b.length || url[b.length] == '/' || url[b.length] == '?'
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port > 0) return uri.port
        return when (uri.scheme?.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
    }

    /**
     * Checks whether playing [dataUri] / [sourceIdExtra] / [pluginInstanceId] is allowed under the
     * current privacy state (used for DLNA cast re-verification, `onNewIntent`, and queue switches).
     */
    @JvmStatic
    fun isPlaybackAllowedNow(
        context: Context,
        pluginInstanceId: String? = null,
        sourceIdExtra: String? = null,
        dataUri: String? = null,
    ): Boolean {
        if (!SourcePrivacy.isInitialized) return true
        val ids = candidateSourceIdsForApp(
            context = context,
            pluginInstanceId = pluginInstanceId,
            sourceIdExtra = sourceIdExtra,
            dataUri = dataUri,
        )
        if (ids.isEmpty()) return true
        return SourcePrivacy.launchVerdictBlocking(ids) == LaunchVerdict.PLAY
    }

    /**
     * First thing the player does with an intent. True when the intent was not built by this
     * app (or carries a LAN DLNA cast URI) and targets a locked or hidden source: it has been
     * handed to the wall (which asks for the PIN, or says the source is hidden) and must not be
     * played. An intent whose extras cannot even be read is refused the same way.
     */
    @JvmStatic
    fun interceptIfLocked(activity: Activity, intent: Intent?): Boolean {
        if (intent == null) return false
        val pending: Bundle
        val ids: Set<String>
        try {
            val isDlnaCast = intent.hasExtra(LocalPlayerXR.EXTRA_CAST_ID)
            if (!isDlnaCast && SourcePrivacy.isTrustedLaunch(intent.getStringExtra(EXTRA_TOKEN))) return false
            val app = activity.applicationContext
            ids = candidateSourceIdsForApp(
                context = app,
                pluginInstanceId = intent.getStringExtra(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID),
                sourceIdExtra = intent.getStringExtra(LocalPlayerXR.EXTRA_SOURCE_ID),
                dataUri = intent.dataString,
            )
            pending = sanitize(intent)
        } catch (e: RuntimeException) {
            LimeLog.warning("depth3d: privacy: refused a player intent whose extras could not be read: ${e.javaClass.simpleName}")
            return true
        }
        if (SourcePrivacy.launchVerdictBlocking(ids) == LaunchVerdict.PLAY) return false
        LimeLog.info("depth3d: privacy: a player intent targets a locked or hidden source; handing it to the wall")
        val wall = stamp(
            Intent(activity, com.limelight.local.wall.WallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_PENDING_PLAYBACK, pending),
        )
        try {
            activity.startActivity(wall)
        } catch (e: RuntimeException) {
            LimeLog.warning("depth3d: privacy: could not hand the intent to the wall: ${e.javaClass.simpleName}")
        }
        return true
    }

    /**
     * The wall's side of the hand-over: the pending playback on [intent], or null. Only the
     * player's own hand-over counts (it carries this process's [EXTRA_TOKEN]); one from anywhere
     * else, or one whose extras cannot be read, is dropped. Either way both extras are removed,
     * so the same intent is never taken twice.
     */
    fun takePendingPlayback(intent: Intent?): Bundle? {
        if (intent == null) return null
        val pending = try {
            if (!intent.hasExtra(EXTRA_PENDING_PLAYBACK)) return null
            if (SourcePrivacy.isTrustedLaunch(intent.getStringExtra(EXTRA_TOKEN))) {
                intent.getBundleExtra(EXTRA_PENDING_PLAYBACK)?.let(::copyKnown)
            } else {
                LimeLog.warning("depth3d: privacy: dropped a held playback the player did not hand over")
                null
            }
        } catch (e: RuntimeException) {
            // BadParcelableException and the like, from a sender that built the extras by hand
            LimeLog.warning("depth3d: privacy: dropped a held playback that could not be read: ${e.javaClass.simpleName}")
            null
        }
        try {
            intent.removeExtra(EXTRA_PENDING_PLAYBACK)
            intent.removeExtra(EXTRA_TOKEN)
        } catch (_: RuntimeException) {
            intent.replaceExtras(null as Bundle?)
        }
        return pending
    }

    /**
     * Reads the extras of an intent from outside right away, and drops them all when that fails
     * (a malformed Parcelable), so the activity reading them later cannot crash on them. True
     * when they were dropped.
     */
    @JvmStatic
    fun dropUnreadableExtras(intent: Intent?): Boolean {
        if (intent == null) return false
        return try {
            intent.extras?.size()
            false
        } catch (e: RuntimeException) {
            val kind = if (e is BadParcelableException) "a malformed Parcelable" else e.javaClass.simpleName
            LimeLog.warning("depth3d: dropped intent extras that could not be read: $kind")
            intent.replaceExtras(null as Bundle?)
            true
        }
    }

    /** Only the player's own known extras, as plain values: nothing else crosses over. */
    fun sanitize(intent: Intent): Bundle = Bundle().apply {
        for (key in STRING_EXTRAS) intent.getStringExtra(key)?.let { putString(key, it) }
        for (key in LONG_EXTRAS) if (intent.hasExtra(key)) putLong(key, intent.getLongExtra(key, 0L))
        intent.dataString?.let { putString(KEY_DATA, it) }
    }

    /** [sanitize] for a held bundle: the known keys, with values of the right type only. */
    internal fun copyKnown(held: Bundle): Bundle = Bundle().apply {
        for (key in STRING_EXTRAS + KEY_DATA) {
            @Suppress("DEPRECATION")
            (held.get(key) as? String)?.let { putString(key, it) }
        }
        for (key in LONG_EXTRAS) {
            @Suppress("DEPRECATION")
            (held.get(key) as? Long)?.let { putLong(key, it) }
        }
    }

    /** The source a pending playback belongs to, for the unlock prompt and the re-check. */
    fun pendingSourceIds(context: Context, pending: Bundle): Set<String> =
        candidateSourceIdsForApp(
            context = context,
            pluginInstanceId = pending.getString(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID),
            sourceIdExtra = pending.getString(LocalPlayerXR.EXTRA_SOURCE_ID),
            dataUri = pending.getString(KEY_DATA),
        )

    /** The player intent for a pending playback, stamped as the app's own. */
    fun playerIntent(context: Context, pending: Bundle): Intent {
        val intent = Intent(context, LocalPlayerXR::class.java)
        for (key in STRING_EXTRAS) pending.getString(key)?.let { intent.putExtra(key, it) }
        for (key in LONG_EXTRAS) if (pending.containsKey(key)) intent.putExtra(key, pending.getLong(key))
        pending.getString(KEY_DATA)?.let { intent.data = android.net.Uri.parse(it) }
        return stamp(intent)
    }

    /** True when [intent]'s target source is currently allowed to play (not excluded/locked/resetting). */
    @JvmStatic
    fun isIntentAllowedNow(context: Context, intent: Intent?): Boolean {
        if (intent == null) return true
        return try {
            val candidates = candidateSourceIdsForApp(
                context = context,
                pluginInstanceId = intent.getStringExtra(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID),
                sourceIdExtra = intent.getStringExtra(LocalPlayerXR.EXTRA_SOURCE_ID),
                dataUri = intent.dataString,
            )
            if (candidates.isEmpty()) return true
            if (!SourcePrivacy.isInitialized) return true
            val state = SourcePrivacy.state.value
            if (!state.loaded || state.resetPending) return false
            candidates.none { it in state.excludedSourceIds }
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Subscribes [onChange] on Main whenever [SourcePrivacy.state] changes; close in onDestroy. */
    @JvmStatic
    fun watchStateOnMain(onChange: Runnable): java.io.Closeable {
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
        )
        scope.launch {
            var first = true
            SourcePrivacy.state.collect {
                if (first) {
                    first = false
                } else {
                    onChange.run()
                }
            }
        }
        return java.io.Closeable { scope.cancel() }
    }
}
