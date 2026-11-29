package com.limelight.local.library

import kotlin.math.abs
import kotlin.math.roundToLong

enum class MatchLevel {
    /** Score >= 0.85: direct automatic match, no warning shown. */
    CONFIDENT,
    /** Score in [0.60, 0.85): matched, detail page shows "自动认的，不太有把握". */
    LOW_CONFIDENCE,
    /** Score < threshold: treated as unmatched. */
    UNMATCHED,
}

data class MatchQuery(
    val title: String,
    val altTitle: String? = null,
    val year: Int? = null,
)

data class MatchCandidate(
    val id: String,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
)

data class ScoredCandidate(
    val candidate: MatchCandidate,
    val score: Float,
    val level: MatchLevel,
    val exactTitleMatch: Boolean,
)

/**
 * Pure-Kotlin confidence scorer for TMDB / metadata-plugin candidates implementing
 * the scoring rules in `docs/specs/09-infuse-home.md` and `design-opus/ux-spec.md` §3.10.3.
 */
object MatchScorer {

    const val CONFIDENCE_EXACT_ID = 1.0f
    const val THRESHOLD_CONFIDENT = 0.85f
    const val THRESHOLD_MATCH = 0.60f
    const val AMBIGUITY_CAP = 0.75f

    private const val YEAR_DIFF_1_PENALTY = 0.05
    private const val YEAR_DIFF_MORE_PENALTY = 0.30
    private const val MISSING_YEAR_PENALTY = 0.05
    private const val CONTAINMENT_MIN_RATIO = 0.8
    private const val CONTAINMENT_SCORE = 0.9

    fun normalizeTitle(raw: String): String = TitleNormalizer.normalizeForMatch(raw)

    /**
     * Computes normalized title similarity in `[0.0, 1.0]`:
     * - Exact match after normalization -> `1.0`
     * - One contains the other AND `minLen / maxLen >= 0.8` -> `0.9`
     * - Otherwise -> `1 - editDistance / maxLen`
     */
    fun titleSimilarity(a: String, b: String): Double {
        val na = normalizeTitle(a)
        val nb = normalizeTitle(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val minLen = minOf(na.length, nb.length)
        val maxLen = maxOf(na.length, nb.length)
        if ((na.contains(nb) || nb.contains(na)) && minLen.toDouble() / maxLen.toDouble() >= CONTAINMENT_MIN_RATIO) {
            return CONTAINMENT_SCORE
        }
        val dist = levenshtein(na, nb)
        return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    /**
     * Scores a single [candidate] against [query], optionally applying the ambiguity cap
     * when [ambiguousExactMatch] is true (query has no year and multiple distinct candidates
     * have an exact normalized title match).
     */
    fun scoreCandidate(
        query: MatchQuery,
        candidate: MatchCandidate,
        ambiguousExactMatch: Boolean = false,
        minMatchThreshold: Float = THRESHOLD_MATCH,
    ): ScoredCandidate {
        val bestSim = bestTitleSimilarity(query, candidate)
        val exact = bestSim >= 1.0
        val yearPenalty = yearPenalty(query.year, candidate.year)
        var raw = (bestSim - yearPenalty).coerceIn(0.0, 1.0)
        if (ambiguousExactMatch && query.year == null) {
            raw = minOf(raw, AMBIGUITY_CAP.toDouble())
        }
        val rounded = roundScore(raw)
        return ScoredCandidate(
            candidate = candidate,
            score = rounded,
            level = classify(rounded, minMatchThreshold),
            exactTitleMatch = exact,
        )
    }

    /**
     * Scores all [candidates] for [query], automatically detecting ambiguity when
     * `query.year == null` and more than one candidate matches the query title exactly.
     *
     * Results are sorted by descending score, preserving the provider's original order on ties.
     */
    fun scoreAll(
        query: MatchQuery,
        candidates: List<MatchCandidate>,
        minMatchThreshold: Float = THRESHOLD_MATCH,
    ): List<ScoredCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val exactIds = HashSet<String>()
        if (query.year == null) {
            for (c in candidates) {
                if (bestTitleSimilarity(query, c) >= 1.0) {
                    exactIds += c.id
                }
            }
        }
        val ambiguous = query.year == null && exactIds.size > 1
        return candidates
            .mapIndexed { idx, c -> idx to scoreCandidate(query, c, ambiguous, minMatchThreshold) }
            .sortedWith(compareByDescending<Pair<Int, ScoredCandidate>> { it.second.score }.thenBy { it.first })
            .map { it.second }
    }

    /**
     * Picks the best matching candidate if its score meets [minMatchThreshold], or `null` if unmatched.
     * For [GuessKind.UNKNOWN] queries that look like titles, pass `minMatchThreshold = THRESHOLD_CONFIDENT`.
     */
    fun pickBest(
        query: MatchQuery,
        candidates: List<MatchCandidate>,
        minMatchThreshold: Float = THRESHOLD_MATCH,
    ): ScoredCandidate? {
        val top = scoreAll(query, candidates, minMatchThreshold).firstOrNull() ?: return null
        return if (top.level != MatchLevel.UNMATCHED) top else null
    }

    fun classify(score: Float, minMatchThreshold: Float = THRESHOLD_MATCH): MatchLevel = when {
        score >= THRESHOLD_CONFIDENT -> MatchLevel.CONFIDENT
        score >= minMatchThreshold -> MatchLevel.LOW_CONFIDENCE
        else -> MatchLevel.UNMATCHED
    }

    private fun bestTitleSimilarity(query: MatchQuery, candidate: MatchCandidate): Double {
        val qNames = buildList(2) {
            if (query.title.isNotBlank()) add(query.title)
            if (!query.altTitle.isNullOrBlank()) add(query.altTitle)
        }
        val cNames = buildList(2) {
            if (candidate.title.isNotBlank()) add(candidate.title)
            if (!candidate.originalTitle.isNullOrBlank()) add(candidate.originalTitle)
        }
        var best = 0.0
        for (q in qNames) {
            for (c in cNames) {
                val sim = titleSimilarity(q, c)
                if (sim > best) best = sim
                if (best >= 1.0) return 1.0
            }
        }
        return best
    }

    private fun yearPenalty(queryYear: Int?, candidateYear: Int?): Double = when {
        queryYear == null -> MISSING_YEAR_PENALTY
        candidateYear == null -> MISSING_YEAR_PENALTY
        else -> when (abs(queryYear - candidateYear)) {
            0 -> 0.0
            1 -> YEAR_DIFF_1_PENALTY
            else -> YEAR_DIFF_MORE_PENALTY
        }
    }

    private fun roundScore(raw: Double): Float =
        ((raw.coerceIn(0.0, 1.0) * 10_000.0).roundToLong() / 10_000.0).toFloat()

    internal fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        // Use the shorter string for the DP row to minimize memory
        val (s, t) = if (a.length <= b.length) a to b else b to a
        val m = s.length
        val n = t.length
        var prev = IntArray(m + 1) { it }
        var curr = IntArray(m + 1)
        for (j in 1..n) {
            curr[0] = j
            val tj = t[j - 1]
            for (i in 1..m) {
                val cost = if (s[i - 1] == tj) 0 else 1
                curr[i] = minOf(
                    curr[i - 1] + 1,
                    prev[i] + 1,
                    prev[i - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[m]
    }
}
