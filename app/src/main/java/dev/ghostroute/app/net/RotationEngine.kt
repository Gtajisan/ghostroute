package dev.ghostroute.app.net

import dev.ghostroute.app.core.BanSignal
import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.core.SignalKind

/**
 * Pure scheduling policy for exits: ranking, cooldowns and selection.
 * Kept free of Android types so the behaviour is unit tested.
 */
object RotationEngine {

    const val BASE_COOLDOWN_MS = 60_000L
    const val MAX_COOLDOWN_MS = 30 * 60_000L
    private const val UNKNOWN_LATENCY = 4000

    fun isUsable(node: ExitNode, now: Long): Boolean = node.enabled && node.host.isNotBlank() && !node.isCooling(now)

    /** Healthy and unmeasured nodes first (cheapest signal), then measured by latency, cooling ones last. */
    fun rank(nodes: List<ExitNode>, now: Long): List<ExitNode> {
        val (usable, cooling) = nodes.partition { isUsable(it, now) }
        val sortedUsable = usable.sortedWith(
            compareBy<ExitNode>(
                { if (it.latencyMs < 0) 1 else 0 },
                { if (it.latencyMs < 0) UNKNOWN_LATENCY else it.latencyMs },
                { it.bannedCount },
                { it.label.lowercase() }
            )
        )
        return sortedUsable + cooling.sortedBy { it.cooldownUntil }
    }

    fun pick(nodes: List<ExitNode>, now: Long, excludeIds: Set<String> = emptySet()): ExitNode? =
        rank(nodes.filter { it.id !in excludeIds }, now).firstOrNull { isUsable(it, now) }

    /**
     * Applies backoff: 60s -> 120s -> 240s ... capped at 30 min.
     * A plain rate limit cools the exit for one base period; account-level blocks count double.
     */
    fun penalize(node: ExitNode, signal: BanSignal, now: Long): ExitNode {
        val nextCount = (node.bannedCount + 1).coerceAtMost(8)
        val weight = when (signal.kind) {
            SignalKind.ACCOUNT_BLOCK -> 2
            SignalKind.CHALLENGE -> 2
            SignalKind.RATE_LIMIT -> 1
            SignalKind.NETWORK_BLOCK -> 1
            SignalKind.NONE -> 1
        }
        val exp = (nextCount - 1).coerceAtMost(5)
        val cooldown = (BASE_COOLDOWN_MS * weight * (1L shl exp)).coerceAtMost(MAX_COOLDOWN_MS)
        return node.copy(
            bannedCount = nextCount,
            cooldownUntil = now + cooldown,
            lastCheckedAt = now
        )
    }

    /** A clean probe resets the ban streak but keeps the historical counter for visibility. */
    fun markHealthy(node: ExitNode, probe: ProbeResult, now: Long): ExitNode = node.copy(
        latencyMs = probe.latencyMs,
        exitIp = probe.exitIp.ifBlank { node.exitIp },
        exitCountry = probe.country.ifBlank { node.exitCountry },
        cooldownUntil = 0L,
        bannedCount = 0,
        lastCheckedAt = now
    )

    fun markFailed(node: ExitNode, now: Long, reason: String = ""): ExitNode =
        node.copy(lastCheckedAt = now, latencyMs = -1, cooldownUntil = maxOf(node.cooldownUntil, now + 30_000L))

    /** Picks the next exit after a ban, preferring one from a different region than the burned node. */
    fun pickAfterBan(
        nodes: List<ExitNode>,
        burned: ExitNode,
        now: Long
    ): ExitNode? {
        val candidates = nodes.filter { isUsable(it, now) && it.id != burned.id }
        if (candidates.isEmpty()) return null
        val region = burned.expectedRegion.ifBlank { burned.exitCountry }
        val differentRegion = candidates.filter {
            val r = it.expectedRegion.ifBlank { it.exitCountry }
            region.isBlank() || r.isBlank() || !r.equals(region, ignoreCase = true)
        }
        return pick(differentRegion.ifEmpty { candidates }, now)
    }
}
