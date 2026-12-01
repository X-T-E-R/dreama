package com.limelight.local.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.limelight.LimeLog
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.PrefsStore
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Pure representation of an active Android audio output device (testable on plain JVM). */
data class AudioOutputDevice(
    val id: Int,
    val type: Int,
    val productName: String,
    val address: String = "",
) {
    val isBluetooth: Boolean
        get() = type == TYPE_BLUETOOTH_A2DP ||
            type == TYPE_BLUETOOTH_SCO ||
            type == TYPE_BLE_HEADSET ||
            type == TYPE_BLE_SPEAKER ||
            type == TYPE_BLE_BROADCAST

    val isBuiltInSpeaker: Boolean
        get() = type == TYPE_BUILTIN_SPEAKER || type == TYPE_BUILTIN_EARPIECE

    val storageKey: String
        get() {
            val cleanName = productName.trim().lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9._-]+"), "_")
                .trim('_')
                .ifEmpty { "unknown" }
            val cleanAddr = address.trim().lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9:_-]+"), "")
            val prefix = when {
                isBluetooth -> "bt"
                isBuiltInSpeaker -> "builtin"
                else -> "wired"
            }
            return if (cleanAddr.isNotEmpty() && isBluetooth) {
                "$prefix:$cleanName:$cleanAddr"
            } else {
                "$prefix:$cleanName"
            }
        }

    val displayName: String
        get() = productName.trim().ifEmpty {
            when {
                isBluetooth -> "Bluetooth Audio"
                isBuiltInSpeaker -> "Headset Speakers"
                else -> "Audio Output"
            }
        }

    companion object {
        // Mirror android.media.AudioDeviceInfo constants so JVM tests need no Android runtime
        const val TYPE_BUILTIN_EARPIECE = 1
        const val TYPE_BUILTIN_SPEAKER = 2
        const val TYPE_WIRED_HEADSET = 3
        const val TYPE_WIRED_HEADPHONES = 4
        const val TYPE_BLUETOOTH_SCO = 7
        const val TYPE_BLUETOOTH_A2DP = 8
        const val TYPE_USB_DEVICE = 11
        const val TYPE_USB_HEADSET = 22
        const val TYPE_BLE_HEADSET = 26
        const val TYPE_BLE_SPEAKER = 27
        const val TYPE_BLE_BROADCAST = 30
    }
}

/** Enumerates active output devices (injectable for deterministic JVM tests). */
fun interface AudioOutputProbe {
    fun listOutputDevices(): List<AudioOutputDevice>
}

/**
 * Per-headset Bluetooth A2DP / LE Audio lip-sync latency compensation store for Meta Quest 3S.
 *
 * Because Quest 3S removed the 3.5 mm jack, Bluetooth earbuds (A2DP / LE Audio) are common and
 * typically exhibit 150-250 ms of uncompensated DSP lag. This store:
 * - Detects active Bluetooth A2DP / LE Audio outputs via [AudioManager.getDevices].
 * - Assigns a sensible first-seen default (`180 ms` for BT earbuds, `0 ms` for Quest 3S strap
 *   speakers or wired USB audio).
 * - Persists user adjustments (`±25 ms` steps within `[-500, +500] ms`) keyed by headset identity.
 */
class BluetoothLatencyStore(
    private val prefs: PrefsStore,
    private val probe: AudioOutputProbe,
) {
    private val listeners = CopyOnWriteArrayList<(ActiveAudioLatency) -> Unit>()

    @Volatile
    var current: ActiveAudioLatency = refreshActiveDevice()
        private set

    data class ActiveAudioLatency(
        val device: AudioOutputDevice,
        val lagMs: Long,
        val isCustomOverride: Boolean,
    )

    fun addListener(listener: (ActiveAudioLatency) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ActiveAudioLatency) -> Unit) {
        listeners.remove(listener)
    }

    /** Re-queries connected audio outputs and resolves the active headset's stored/default lag. */
    fun refreshActiveDevice(): ActiveAudioLatency {
        val device = selectActiveDevice(probe.listOutputDevices())
        val key = prefKey(device)
        val hasSaved = prefs.getBoolean(savedFlagKey(device), false)
        val lagMs = if (hasSaved) {
            clampLagMs(prefs.getInt(key, defaultLagFor(device).toInt()).toLong())
        } else {
            defaultLagFor(device)
        }
        val state = ActiveAudioLatency(device = device, lagMs = lagMs, isCustomOverride = hasSaved)
        val changed = state != current
        current = state
        if (changed) {
            for (l in listeners) {
                runCatching { l(state) }
            }
        }
        return state
    }

    /** Adjusts the current device's latency offset by [deltaMs] (typically ±25 ms) and persists it. */
    fun adjustCurrentLagMs(deltaMs: Long): ActiveAudioLatency {
        val active = current
        return setLagMsForDevice(active.device, active.lagMs + deltaMs)
    }

    /** Persists an explicit latency offset for the current output device. */
    fun setCurrentLagMs(lagMs: Long): ActiveAudioLatency =
        setLagMsForDevice(current.device, lagMs)

    /** Persists an explicit latency offset for [device]. */
    fun setLagMsForDevice(device: AudioOutputDevice, lagMs: Long): ActiveAudioLatency {
        val clamped = clampLagMs(lagMs)
        prefs.batch { p ->
            p.putInt(prefKey(device), clamped.toInt())
            p.putBoolean(savedFlagKey(device), true)
        }
        val state = ActiveAudioLatency(device = device, lagMs = clamped, isCustomOverride = true)
        if (device.storageKey == current.device.storageKey) {
            current = state
            for (l in listeners) {
                runCatching { l(state) }
            }
        }
        return state
    }

    /** Resets the current output device back to its default lag (180 ms for BT, 0 ms otherwise). */
    fun resetCurrentLag(): ActiveAudioLatency {
        val device = current.device
        prefs.batch { p ->
            p.remove(prefKey(device))
            p.remove(savedFlagKey(device))
        }
        val state = ActiveAudioLatency(device = device, lagMs = defaultLagFor(device), isCustomOverride = false)
        current = state
        for (l in listeners) {
            runCatching { l(state) }
        }
        return state
    }

    /** Returns the effective lag in ms for [device] without mutating active state. */
    fun lagMsFor(device: AudioOutputDevice): Long {
        val hasSaved = prefs.getBoolean(savedFlagKey(device), false)
        return if (hasSaved) {
            clampLagMs(prefs.getInt(prefKey(device), defaultLagFor(device).toInt()).toLong())
        } else {
            defaultLagFor(device)
        }
    }

    /** Registers live [AudioDeviceCallback] updates on Android; close the handle in `onDestroy`. */
    fun attachAndroidMonitor(context: Context): Closeable {
        val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return Closeable {}
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val updated = refreshActiveDevice()
                LimeLog.info("depth3d: audio output changed -> ${updated.device.displayName} (bt=${updated.device.isBluetooth}, lagMs=${updated.lagMs})")
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val updated = refreshActiveDevice()
                LimeLog.info("depth3d: audio output changed -> ${updated.device.displayName} (bt=${updated.device.isBluetooth}, lagMs=${updated.lagMs})")
            }
        }
        am.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        refreshActiveDevice()
        return Closeable {
            runCatching { am.unregisterAudioDeviceCallback(callback) }
        }
    }

    companion object {
        const val PREFS_NAME = "depth3d_bt_audio_latency"
        const val DEFAULT_BT_LAG_MS = 180L
        const val DEFAULT_BUILTIN_LAG_MS = 0L
        const val STEP_MS = 25L
        const val MIN_LAG_MS = -500L
        const val MAX_LAG_MS = 500L

        private val BUILTIN_FALLBACK = AudioOutputDevice(
            id = 0,
            type = AudioOutputDevice.TYPE_BUILTIN_SPEAKER,
            productName = "Quest Speakers",
        )

        @JvmStatic
        fun clampLagMs(lagMs: Long): Long = lagMs.coerceIn(MIN_LAG_MS, MAX_LAG_MS)

        @JvmStatic
        fun defaultLagFor(device: AudioOutputDevice): Long =
            if (device.isBluetooth) DEFAULT_BT_LAG_MS else DEFAULT_BUILTIN_LAG_MS

        /**
         * Prioritizes Bluetooth A2DP / LE Audio headsets over wired USB headsets over built-in
         * strap speakers when Android reports multiple simultaneous output routes.
         */
        @JvmStatic
        fun selectActiveDevice(devices: List<AudioOutputDevice>): AudioOutputDevice {
            if (devices.isEmpty()) return BUILTIN_FALLBACK
            return devices.firstOrNull { it.type == AudioOutputDevice.TYPE_BLUETOOTH_A2DP }
                ?: devices.firstOrNull { it.type == AudioOutputDevice.TYPE_BLE_HEADSET }
                ?: devices.firstOrNull { it.type == AudioOutputDevice.TYPE_BLE_SPEAKER }
                ?: devices.firstOrNull { it.isBluetooth }
                ?: devices.firstOrNull {
                    it.type == AudioOutputDevice.TYPE_USB_HEADSET ||
                        it.type == AudioOutputDevice.TYPE_WIRED_HEADSET ||
                        it.type == AudioOutputDevice.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioOutputDevice.TYPE_USB_DEVICE
                }
                ?: devices.firstOrNull { it.isBuiltInSpeaker }
                ?: devices.first()
        }

        @JvmStatic
        fun create(context: Context): BluetoothLatencyStore {
            val app = context.applicationContext
            val prefs = AndroidPrefsStore(app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
            val probe = AudioOutputProbe { queryAndroidOutputDevices(app) }
            return BluetoothLatencyStore(prefs, probe)
        }

        @JvmStatic
        fun queryAndroidOutputDevices(context: Context): List<AudioOutputDevice> {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptyList()
            val infos = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
                ?: return emptyList()
            return infos.map { info ->
                val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { info.address }.getOrNull().orEmpty()
                } else {
                    ""
                }
                AudioOutputDevice(
                    id = info.id,
                    type = info.type,
                    productName = info.productName?.toString().orEmpty(),
                    address = addr,
                )
            }
        }

        private fun prefKey(device: AudioOutputDevice): String = "lag.${device.storageKey}"
        private fun savedFlagKey(device: AudioOutputDevice): String = "saved.${device.storageKey}"
    }
}
