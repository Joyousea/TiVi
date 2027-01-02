package com.example.player

import com.example.model.EngineType
import com.example.model.StreamSource
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.min

/**
 * In-memory real-time source quality scorer and circuit breaker.
 * Tracks TTFF (time to first frame), rebuffer jitter, consecutive failures,
 * and host-level health so channel start and failover always pick the fastest
 * healthy stream while skipping dead lines with exponential backoff.
 */
class SourceHealthTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    data class SourceMetrics(
        val url: String,
        val ewmaTtffMs: Double = 0.0,
        val totalSuccesses: Int = 0,
        val totalFailures: Int = 0,
        val consecutiveFailures: Int = 0,
        val rebufferCount: Int = 0,
        val lastSuccessMs: Long = 0L,
        val lastFailureMs: Long = 0L,
        val cooldownUntilMs: Long = 0L
    ) {
        val isCoolingDown: Boolean
            get() = cooldownUntilMs > 0L

        fun isInCooldown(nowMs: Long): Boolean = nowMs < cooldownUntilMs
    }

    private data class HostMetrics(
        val consecutiveFailures: Int = 0,
        val lastFailureMs: Long = 0L,
        val lastSuccessMs: Long = 0L
    )

    private val sourceStats = ConcurrentHashMap<String, SourceMetrics>()
    private val hostStats = ConcurrentHashMap<String, HostMetrics>()

    fun recordSuccess(rawUrl: String, ttffMs: Long, rebuffers: Int = 0) {
        val url = normalizeKey(rawUrl) ?: return
        val now = clockMs()
        val clampedTtff = ttffMs.coerceIn(50L, 20_000L).toDouble()

        sourceStats.compute(url) { _, prev ->
            val nextEwma = if (prev == null || prev.ewmaTtffMs <= 0.0) {
                clampedTtff
            } else {
                prev.ewmaTtffMs * (1.0 - EWMA_ALPHA) + clampedTtff * EWMA_ALPHA
            }
            SourceMetrics(
                url = url,
                ewmaTtffMs = nextEwma,
                totalSuccesses = (prev?.totalSuccesses ?: 0) + 1,
                totalFailures = prev?.totalFailures ?: 0,
                consecutiveFailures = 0,
                rebufferCount = ((prev?.rebufferCount ?: 0) + rebuffers.coerceAtLeast(0)).coerceAtMost(50),
                lastSuccessMs = now,
                lastFailureMs = prev?.lastFailureMs ?: 0L,
                cooldownUntilMs = 0L
            )
        }

        extractHost(url)?.let { host ->
            hostStats.compute(host) { _, prev ->
                HostMetrics(
                    consecutiveFailures = 0,
                    lastFailureMs = prev?.lastFailureMs ?: 0L,
                    lastSuccessMs = now
                )
            }
        }
    }

    fun recordRebuffer(rawUrl: String) {
        val url = normalizeKey(rawUrl) ?: return
        val now = clockMs()
        sourceStats.computeIfPresent(url) { _, prev ->
            prev.copy(
                rebufferCount = (prev.rebufferCount + 1).coerceAtMost(50),
                lastSuccessMs = if (prev.lastSuccessMs == 0L) now else prev.lastSuccessMs
            )
        }
    }

    fun recordFailure(rawUrl: String, severe: Boolean = false) {
        val url = normalizeKey(rawUrl) ?: return
        val now = clockMs()

        sourceStats.compute(url) { _, prev ->
            val nextConsecutive = (prev?.consecutiveFailures ?: 0) + if (severe) 2 else 1
            val cooldownMs = computeCooldownDurationMs(nextConsecutive)
            SourceMetrics(
                url = url,
                ewmaTtffMs = prev?.ewmaTtffMs ?: 0.0,
                totalSuccesses = prev?.totalSuccesses ?: 0,
                totalFailures = (prev?.totalFailures ?: 0) + 1,
                consecutiveFailures = nextConsecutive,
                rebufferCount = prev?.rebufferCount ?: 0,
                lastSuccessMs = prev?.lastSuccessMs ?: 0L,
                lastFailureMs = now,
                cooldownUntilMs = now + cooldownMs
            )
        }

        extractHost(url)?.let { host ->
            hostStats.compute(host) { _, prev ->
                HostMetrics(
                    consecutiveFailures = (prev?.consecutiveFailures ?: 0) + 1,
                    lastFailureMs = now,
                    lastSuccessMs = prev?.lastSuccessMs ?: 0L
                )
            }
        }
    }

    fun getMetrics(rawUrl: String): SourceMetrics? {
        val url = normalizeKey(rawUrl) ?: return null
        return sourceStats[url]
    }

    fun isInCooldown(rawUrl: String): Boolean {
        val url = normalizeKey(rawUrl) ?: return false
        val stats = sourceStats[url] ?: return false
        return stats.isInCooldown(clockMs())
    }

    /**
     * Higher score means better candidate.
     * Unseen sources start neutral (base score) so original source ordering is preserved
     * until real playback telemetry proves a line is faster or unhealthy.
     */
    fun computeScore(source: StreamSource, originalIndex: Int): Double {
        val now = clockMs()
        val url = normalizeKey(source.url) ?: return -1_000.0
        val stats = sourceStats[url]
        val host = extractHost(url)
        val hStats = host?.let { hostStats[it] }

        // Keep slight tie-breaker preference for original source order.
        var score = BASE_SCORE - (originalIndex * 0.5)

        if (stats != null) {
            if (stats.isInCooldown(now)) {
                val remainingSec = (stats.cooldownUntilMs - now) / 1000.0
                score -= COOLDOWN_PENALTY + min(remainingSec, 300.0) * 0.15
            }
            if (stats.totalSuccesses > 0 && stats.ewmaTtffMs > 0.0) {
                // Fast TTFF bonus (up to +40 points for <= 500ms, smoothly decaying)
                val speedBonus = 40.0 * exp(-stats.ewmaTtffMs / 2500.0)
                score += speedBonus

                // Reliability ratio bonus
                val total = stats.totalSuccesses + stats.totalFailures
                val successRate = stats.totalSuccesses.toDouble() / total.toDouble()
                score += (successRate - 0.5) * 30.0
            }
            // Jitter penalty per recent rebuffer event
            score -= min(stats.rebufferCount * 3.5, 28.0)

            // Recency bonus for a source that succeeded recently
            if (stats.lastSuccessMs > 0L && stats.consecutiveFailures == 0) {
                val ageMin = (now - stats.lastSuccessMs) / 60_000.0
                if (ageMin < 15.0) {
                    score += (15.0 - ageMin) * 0.4
                }
            }
        } else {
            // Slight bias for direct native streams over generic pages only when comparing known failures
            if (source.engine == EngineType.EXO) {
                score += 1.0
            }
        }

        // Mild host-level penalty when a CDN host is actively failing across channels
        if (hStats != null && hStats.consecutiveFailures >= HOST_FAILURE_THRESHOLD) {
            val ageMs = now - hStats.lastFailureMs
            if (ageMs in 0..HOST_PENALTY_WINDOW_MS) {
                score -= min((hStats.consecutiveFailures - HOST_FAILURE_THRESHOLD + 1) * 12.0, 48.0)
            }
        }

        return score
    }

    /**
     * Picks the best starting source index for a channel.
     * If no telemetry exists yet for any source in the channel, preserves [preferredIndex].
     */
    fun selectBestInitialIndex(sources: List<StreamSource>, preferredIndex: Int = 0): Int {
        if (sources.isEmpty()) return 0
        val safePreferred = preferredIndex.coerceIn(0, sources.lastIndex)
        val hasAnyTelemetry = sources.any { src ->
            val key = normalizeKey(src.url)
            key != null && (sourceStats.containsKey(key) ||
                extractHost(key)?.let { h ->
                    val hs = hostStats[h]
                    hs != null && hs.consecutiveFailures >= HOST_FAILURE_THRESHOLD
                } == true)
        }
        if (!hasAnyTelemetry) return safePreferred

        var bestIndex = safePreferred
        var bestScore = computeScore(sources[safePreferred], safePreferred)
        for (i in sources.indices) {
            val s = computeScore(sources[i], i)
            if (s > bestScore + 0.01) {
                bestScore = s
                bestIndex = i
            }
        }
        return bestIndex
    }

    /**
     * Picks the highest-scoring unattempted backup source index.
     * Avoids sources in active circuit-breaker cooldown unless every remaining line is cooling down.
     */
    fun selectBestNextIndex(
        sources: List<StreamSource>,
        currentIndex: Int,
        attemptedIndices: Set<Int>
    ): Int? {
        if (sources.size <= 1) return null
        val candidates = buildList {
            for (offset in 1 until sources.size) {
                val idx = (currentIndex + offset) % sources.size
                if (idx !in attemptedIndices) add(idx)
            }
        }
        if (candidates.isEmpty()) return null

        val now = clockMs()
        val healthyCandidates = candidates.filter { idx ->
            val key = normalizeKey(sources[idx].url)
            val stats = key?.let { sourceStats[it] }
            stats == null || !stats.isInCooldown(now)
        }
        val pool = healthyCandidates.ifEmpty { candidates }
        return pool.maxByOrNull { idx -> computeScore(sources[idx], idx) }
    }

    /**
     * Formats a concise status tag for the source picker UI.
     */
    fun formatHealthLabel(rawUrl: String): String {
        val now = clockMs()
        val stats = getMetrics(rawUrl) ?: return ""
        if (stats.isInCooldown(now)) return "暂避"
        if (stats.totalSuccesses <= 0 || stats.ewmaTtffMs <= 0.0) return ""
        val ms = stats.ewmaTtffMs.toInt()
        val latency = if (ms < 1000) "${ms}ms" else String.format("%.1fs", ms / 1000.0)
        return when {
            stats.rebufferCount >= 3 -> "抖动 · $latency"
            ms <= 1200 -> "极速 $latency"
            ms <= 3000 -> "流畅 $latency"
            else -> "较慢 $latency"
        }
    }

    fun clear() {
        sourceStats.clear()
        hostStats.clear()
    }

    private fun computeCooldownDurationMs(consecutiveFailures: Int): Long = when {
        consecutiveFailures <= 1 -> 20_000L
        consecutiveFailures == 2 -> 60_000L
        consecutiveFailures == 3 -> 180_000L
        else -> 600_000L
    }

    private fun normalizeKey(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        return trimmed.ifBlank { null }
    }

    private fun extractHost(rawUrl: String): String? = runCatching {
        URI(rawUrl).host?.lowercase()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    companion object {
        private const val BASE_SCORE = 100.0
        private const val COOLDOWN_PENALTY = 120.0
        private const val EWMA_ALPHA = 0.40
        private const val HOST_FAILURE_THRESHOLD = 3
        private const val HOST_PENALTY_WINDOW_MS = 90_000L
    }
}
