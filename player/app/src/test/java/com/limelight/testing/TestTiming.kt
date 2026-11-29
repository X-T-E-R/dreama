package com.limelight.testing

import java.lang.management.ManagementFactory

/**
 * Wall-clock budgets in tests are tuned on a developer machine. Shared CI
 * runners are several times slower and noisier, so a budget there is scaled.
 *
 * The base scale is `DREAMA_TEST_TIME_SCALE` when set (a positive number), else
 * 4 when `CI` is set (GitHub Actions sets `CI=true`), else 1. Subprocesses that
 * a test starts inherit the environment, so they scale the same way.
 *
 * On top of that, when the machine is oversubscribed (the 1-minute load average
 * is above the core count, e.g. several Gradle builds at once) the budget grows
 * by load / cores, up to 16x. A budget still catches a real regression (the
 * parser going quadratic is far more than 16x), but parallel builds no longer
 * fail it. The load is read on every call, so it follows the machine.
 */
object TestTiming {
    private val baseScale: Double by lazy {
        System.getenv("DREAMA_TEST_TIME_SCALE")?.toDoubleOrNull()?.takeIf { it > 0 }
            ?: if (!System.getenv("CI").isNullOrBlank()) 4.0 else 1.0
    }

    private const val MAX_LOAD_FACTOR = 16.0

    private fun loadFactor(): Double {
        val load = ManagementFactory.getOperatingSystemMXBean().systemLoadAverage
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        if (load.isNaN() || load <= cores) return 1.0
        return (load / cores).coerceAtMost(MAX_LOAD_FACTOR)
    }

    val scale: Double get() = baseScale * loadFactor()

    fun ms(budgetMs: Long): Long = (budgetMs * scale).toLong()

    fun ms(budgetMs: Double): Double = budgetMs * scale
}
