package com.limelight.testing

/**
 * Wall-clock budgets in tests are tuned on a developer machine. Shared CI
 * runners are several times slower and noisier, so a budget there is scaled.
 *
 * The scale is `DREAMA_TEST_TIME_SCALE` when set (a positive number), else 4
 * when `CI` is set (GitHub Actions sets `CI=true`), else 1. Subprocesses that
 * a test starts inherit the environment, so they scale the same way.
 */
object TestTiming {
    val scale: Double by lazy {
        System.getenv("DREAMA_TEST_TIME_SCALE")?.toDoubleOrNull()?.takeIf { it > 0 }
            ?: if (!System.getenv("CI").isNullOrBlank()) 4.0 else 1.0
    }

    fun ms(budgetMs: Long): Long = (budgetMs * scale).toLong()

    fun ms(budgetMs: Double): Double = budgetMs * scale
}
