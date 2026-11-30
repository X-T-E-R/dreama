package com.limelight.local.dreamahost.app

import android.content.Context
import android.content.Intent
import com.limelight.LimeLog
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.headset.Headsets
import com.limelight.local.dreamahost.ClientIdentity
import com.limelight.local.dreamahost.DecoderSupport
import com.limelight.local.dreamahost.DreamaEndKind
import com.limelight.local.dreamahost.DreamaHostEndpoint
import com.limelight.local.dreamahost.DreamaHostException
import com.limelight.local.dreamahost.DreamaHostListener
import com.limelight.local.dreamahost.DreamaHostSession
import com.limelight.local.dreamahost.ManualHost
import com.limelight.local.dreamahost.ManualHostStore
import com.limelight.local.dreamahost.PinProvider
import com.limelight.local.dreamahost.PinRequest
import com.limelight.local.dreamahost.SharedPrefsTrustStore
import com.limelight.local.dreamahost.TrustStore
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.DiscoveredLanService
import com.limelight.local.stream.DreamaHostCard
import com.limelight.local.stream.DreamaHostCardMerger
import com.limelight.local.stream.NsdServiceBrowser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.PrivateKey
import java.security.cert.X509Certificate

/** The headset's TLS client identity: the app's existing certificate and key, read only. */
class AndroidClientIdentity private constructor(
    override val certificate: X509Certificate,
    override val privateKey: PrivateKey,
) : ClientIdentity {
    companion object {
        /** Reads (or, on a fresh install, lets the provider create) the identity. Call off the main thread. */
        fun load(context: Context): AndroidClientIdentity? {
            val p = AndroidCryptoProvider(context.applicationContext)
            val cert = p.clientCertificate ?: return null
            val key = p.clientPrivateKey ?: return null
            return AndroidClientIdentity(cert, key)
        }
    }
}

/** What the cast page shows while it pairs with, or checks, a Mac. */
sealed class DreamaPairState {
    object Idle : DreamaPairState()
    data class Connecting(val name: String) : DreamaPairState()
    /** The Mac shows a PIN; [wrongBefore] when the previous one did not match. */
    data class NeedPin(val name: String, val digits: Int, val timeoutSec: Int, val wrongBefore: Boolean) : DreamaPairState()
    data class Failed(val name: String, val kind: DreamaEndKind) : DreamaPairState()
}

/**
 * Dreama Host on the cast page: Macs found over mDNS (`_dreama-host._tcp`), Macs added by address, and the
 * pairing flow. One per process; the cast page starts and stops discovery while it is shown.
 */
object DreamaHostDirectory {
    const val SERVICE_TYPE = "_dreama-host._tcp"
    private const val PREFS = "dreama_host"

    // A coroutine that still throws shows a pairing failure instead of taking the process down.
    private val crashHandler = CoroutineExceptionHandler { _, e ->
        LimeLog.severe("depth3d: dreama-host: directory coroutine failed: $e")
        val name = when (val p = _pair.value) {
            is DreamaPairState.Connecting -> p.name
            is DreamaPairState.NeedPin -> p.name
            else -> null
        }
        if (name != null) _pair.value = DreamaPairState.Failed(name, DreamaEndKind.PROTOCOL_ERROR)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashHandler)
    private var browser: NsdServiceBrowser? = null
    private var browserJob: Job? = null
    private var users = 0
    private var appContext: Context? = null

    private val discovered = MutableStateFlow<List<DiscoveredLanService>>(emptyList())
    private val _cards = MutableStateFlow<List<DreamaHostCard>>(emptyList())
    val cards: StateFlow<List<DreamaHostCard>> = _cards.asStateFlow()

    private val _pair = MutableStateFlow<DreamaPairState>(DreamaPairState.Idle)
    val pair: StateFlow<DreamaPairState> = _pair.asStateFlow()
    private var pinAnswer: CompletableDeferred<String?>? = null
    private var pairJob: Job? = null
    @Volatile private var pairSession: DreamaHostSession? = null

    @Volatile private var identity: ClientIdentity? = null
    @Volatile private var decoderSupport: DecoderSupport? = null

    /** hostIds of trusted Macs that said they no longer know this headset (this process only). */
    private val repairHostIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The decoders this headset has; the codec list is read once, off the main thread. */
    suspend fun decoders(): DecoderSupport = decoderSupport ?: withContext(Dispatchers.IO) {
        HostVideoDecoder.probe()
    }.also { decoderSupport = it }

    fun prefs(context: Context) = AndroidPrefsStore.namedPrefs(context, PREFS)
    fun trustStore(context: Context): TrustStore = SharedPrefsTrustStore(prefs(context))
    fun manualStore(context: Context) = ManualHostStore(prefs(context))

    /** The device name sent in HELLO: the headset model only, never a user or account name. */
    fun deviceName(): String = try {
        Headsets.current().name
    } catch (_: RuntimeException) {
        "Headset"
    }

    suspend fun identity(context: Context): ClientIdentity? = identity ?: withContext(Dispatchers.IO) {
        try {
            AndroidClientIdentity.load(context)
        } catch (e: Exception) {
            LimeLog.warning("depth3d: dreama-host: client identity unavailable: ${e.javaClass.simpleName}")
            null
        }
    }?.also { identity = it }

    /** The cast page is showing. */
    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        users++
        refresh()
        if (browser != null) return
        val b = NsdServiceBrowser(app, SERVICE_TYPE, logTag = "dreama-host mDNS")
        browser = b
        browserJob = scope.launch {
            b.services.collect {
                discovered.value = it
                refresh()
            }
        }
        b.start()
    }

    fun stop() {
        users = maxOf(0, users - 1)
        if (users > 0) return
        browserJob?.cancel()
        browserJob = null
        browser?.stop()
        browser = null
        discovered.value = emptyList()
    }

    fun refresh() {
        val ctx = appContext ?: return
        _cards.value = DreamaHostCardMerger.merge(discovered.value, manualStore(ctx).all(), trustStore(ctx).all())
            .map { if (it.paired && it.hostId in repairHostIds) it.copy(needsRepair = true) else it }
    }

    /**
     * The Mac [hostId] no longer knows this headset (the player ended with HOST_FORGOT_HEADSET or NOT_PAIRED):
     * its card now offers pairing, which the user starts by opening it. Main thread.
     */
    fun markNeedsRepair(hostId: String?) {
        if (hostId == null || !repairHostIds.add(hostId)) return
        LimeLog.info("depth3d: dreama-host: $hostId needs pairing again")
        refresh()
    }

    /** Adds a Mac by address; false when [text] is not an address. */
    fun addManual(context: Context, text: String): Boolean {
        val m = ManualHost.parse(text) ?: return false
        manualStore(context).put(m)
        refresh()
        return true
    }

    fun forget(context: Context, card: DreamaHostCard) {
        card.hostId?.let { id ->
            repairHostIds.remove(id)
            trustStore(context).remove(id)
            manualStore(context).removeHostId(id)
        }
        card.manualKey?.let { manualStore(context).remove(it) }
        refresh()
    }

    /**
     * Opens [card]: a paired Mac goes straight to the player; otherwise this connects first (the Mac shows a
     * PIN, the user types it in [submitPin]) and opens the player once paired. Opening a card that shows
     * 配对 (unpaired, or [DreamaHostCard.needsRepair]) is the user's explicit pair action, so a Mac this
     * headset already trusts is paired again here; the player never pairs.
     */
    fun open(context: Context, card: DreamaHostCard) {
        val address = card.address ?: run {
            _pair.value = DreamaPairState.Failed(card.name, DreamaEndKind.CONNECTION_FAILED)
            return
        }
        if (card.paired && card.hostId != null && !card.needsRepair) {
            launchPlayer(context, address, card.port, card.hostId, card.name)
            return
        }
        val app = context.applicationContext
        pairJob?.cancel()
        _pair.value = DreamaPairState.Connecting(card.name)
        pairJob = scope.launch {
            val id = identity(app)
            if (id == null) {
                _pair.value = DreamaPairState.Failed(card.name, DreamaEndKind.PROTOCOL_ERROR)
                return@launch
            }
            val session = DreamaHostSession(id, trustStore(app), deviceName(), decoders().clientCaps(),
                object : DreamaHostListener {})
            pairSession = session
            val pins = PinProvider { req: PinRequest ->
                val answer = CompletableDeferred<String?>()
                pinAnswer = answer
                _pair.value = DreamaPairState.NeedPin(req.hostName.ifEmpty { card.name }, req.digits, req.timeoutSec,
                    wrongBefore = req.attempt > 1)
                try {
                    answer.await()
                } finally {
                    pinAnswer = null
                    _pair.value = DreamaPairState.Connecting(req.hostName.ifEmpty { card.name })
                }
            }
            try {
                val info = session.connect(DreamaHostEndpoint(address, card.port, card.hostId), repair = true, pins)
                session.stop()
                repairHostIds.remove(info.hostId)
                card.manualKey?.let { manualStore(app).put(ManualHost(address, card.port, info.hostId, info.hostName)) }
                refresh()
                _pair.value = DreamaPairState.Idle
                launchPlayer(app, address, card.port, info.hostId, info.hostName)
            } catch (e: DreamaHostException) {
                val kind = DreamaEndKind.of(e.reason)
                LimeLog.info("depth3d: dreama-host: pairing with ${card.name} ended: $kind")
                _pair.value = if (kind == DreamaEndKind.PAIR_CANCELLED) DreamaPairState.Idle
                else DreamaPairState.Failed(card.name, kind)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LimeLog.severe("depth3d: dreama-host: pairing with ${card.name} failed: $e")
                _pair.value = DreamaPairState.Failed(card.name, DreamaEndKind.PROTOCOL_ERROR)
            } finally {
                session.stop()
                pairSession = null
                refresh()
            }
        }
    }

    fun submitPin(pin: String) {
        pinAnswer?.complete(pin)
    }

    fun cancelPairing() {
        pinAnswer?.complete(null)
        pairSession?.stop()
        pairJob?.cancel()
        pairJob = null
        _pair.value = DreamaPairState.Idle
    }

    fun dismissFailure() {
        if (_pair.value is DreamaPairState.Failed) _pair.value = DreamaPairState.Idle
    }

    fun launchPlayer(context: Context, host: String, port: Int, hostId: String?, name: String) {
        val i = Intent(context, DreamaHostPlayerActivity::class.java)
            .putExtra(DreamaHostPlayerActivity.EXTRA_HOST, host)
            .putExtra(DreamaHostPlayerActivity.EXTRA_PORT, port)
            .putExtra(DreamaHostPlayerActivity.EXTRA_HOST_ID, hostId)
            .putExtra(DreamaHostPlayerActivity.EXTRA_NAME, name)
        if (context !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
    }
}
