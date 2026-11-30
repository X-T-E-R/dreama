package com.limelight.local.dreamahost

import com.limelight.LimeLog

/** Monotonic nanosecond clock; the headset domain is `System.nanoTime()` (CLOCK_MONOTONIC). */
fun interface MonotonicClock {
    fun nowNs(): Long

    companion object {
        val SYSTEM: MonotonicClock = MonotonicClock { System.nanoTime() }
    }
}

/**
 * Logging sink. Implementations must keep the `depth3d:` prefix; callers never pass keys, PINs,
 * nonces or certificate bodies, and fingerprints only as [Hex.shortFingerprint].
 */
interface DreamaLog {
    fun info(msg: String)
    fun warn(msg: String)

    companion object {
        val NONE: DreamaLog = object : DreamaLog {
            override fun info(msg: String) {}
            override fun warn(msg: String) {}
        }

        /** Routes to [LimeLog] (java.util.logging; logcat on device) with the project prefix. */
        val LIME: DreamaLog = object : DreamaLog {
            override fun info(msg: String) = LimeLog.info("depth3d: dreama-host: $msg")
            override fun warn(msg: String) = LimeLog.warning("depth3d: dreama-host: $msg")
        }
    }
}

internal const val NS_PER_MS = 1_000_000L
internal const val NS_PER_S = 1_000_000_000L
