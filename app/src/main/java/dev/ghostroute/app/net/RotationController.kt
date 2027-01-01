package dev.ghostroute.app.net

import android.content.Context
import dev.ghostroute.app.core.BanDetector
import dev.ghostroute.app.core.BanSignal
import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.core.IdentityFactory
import dev.ghostroute.app.core.IdentityProfile
import dev.ghostroute.app.core.SignalKind
import dev.ghostroute.app.data.ProfileStore
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** Process-wide switch for the VpnService's socket protection hook. */
object VpnBridge {
    @Volatile var protect: ((Socket) -> Unit)? = null
    @Volatile var tunnelUp: Boolean = false
}

/**
 * Owns exit selection and the reaction to a block signal. Both the tunnel engine and the
 * WebView container ask it for the current exit on every new connection, so a rotation takes
 * effect immediately for new sockets without restarting anything.
 */
object RotationController {

    private lateinit var repo: ProfileStore
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun init(context: Context) {
        if (!::repo.isInitialized) {
            repo = ProfileStore(context.applicationContext)
        }
    }

    fun store(): ProfileStore = repo

    fun addListener(l: (String) -> Unit) = listeners.add(l)
    fun removeListener(l: (String) -> Unit) = listeners.remove(l)
    private fun notify(what: String) = listeners.forEach { runCatching { it(what) } }

    fun currentNode(): ExitNode? {
        val all = repo.exits()
        val id = repo.activeNodeId
        return all.firstOrNull { it.id == id && it.enabled && !it.isCooling() }
            ?: RotationEngine.pick(all, System.currentTimeMillis())
    }

    fun currentProfile(): IdentityProfile? = repo.activeProfile()

    /** Ensures there is at least one usable exit / profile to start from. */
    fun bootstrap() {
        if (repo.profiles().isEmpty()) {
            val p = IdentityFactory.create("primary")
            repo.upsertProfile(p)
            repo.activeProfileId = p.id
        }
        if (repo.activeProfileId.isBlank() || repo.profiles().none { it.id == repo.activeProfileId }) {
            repo.activeProfileId = repo.profiles().first().id
        }
        if (repo.exits().isEmpty()) {
            repo.log("WARN", "exits", "No exits configured yet - add a SOCKS5/HTTP exit in Exits")
        } else if (repo.activeNodeId.isBlank() || repo.exits().none { it.id == repo.activeNodeId }) {
            RotationEngine.pick(repo.exits(), System.currentTimeMillis())?.let {
                repo.activeNodeId = it.id
            }
        }
    }

    fun selectNode(node: ExitNode) {
        repo.activeNodeId = node.id
        repo.log("INFO", "exits", "Active exit -> ${node.label.ifBlank { node.endpoint }}")
        notify("node")
    }

    fun selectProfile(profile: IdentityProfile) {
        repo.upsertProfile(profile)
        repo.activeProfileId = profile.id
        repo.log("INFO", "profile", "Active identity -> ${profile.name} (${profile.deviceModel})")
        notify("profile")
    }

    fun probeNode(node: ExitNode): ProbeResult {
        val protect = VpnBridge.protect
        val result = ExitProbe.probe(node, protect)
        val updated = if (result.ok) {
            RotationEngine.markHealthy(node, result, System.currentTimeMillis())
        } else {
            RotationEngine.markFailed(node, System.currentTimeMillis(), result.error)
        }
        repo.upsertExit(updated)
        return result
    }

    fun probeAll() {
        repo.exits().forEach { node ->
            val r = probeNode(node)
            repo.log(
                if (r.ok) "INFO" else "WARN", "probe",
                "${node.label.ifBlank { node.endpoint }} -> " +
                    if (r.ok) "${r.exitIp} ${r.country} ${r.latencyMs}ms" else "failed (${r.error})"
            )
        }
    }

    data class RotationResult(
        val next: ExitNode?,
        val previous: ExitNode?,
        val identitySwapped: Boolean,
        val message: String
    )

    /**
     * Reaction to a block wall: cool the burned exit, switch to a different region, and for
     * account-level blocks also swap the device identity so the next session starts clean.
     */
    fun rotateAfterBan(signal: BanSignal, urlHint: String = ""): RotationResult {
        val now = System.currentTimeMillis()
        val all = repo.exits()
        val current = currentNode()
        if (current == null) {
            repo.log("ERROR", "rotate", "No exit available to rotate to")
            return RotationResult(null, null, false, "No exit configured")
        }

        val penalized = RotationEngine.penalize(current, signal, now)
        repo.upsertExit(penalized)
        val coolSeconds = ((penalized.cooldownUntil - now) / 1000).coerceAtLeast(0)

        repo.log(
            "WARN", "rotate",
            "Block signal ${signal.kind}: ${signal.reason} @ ${urlHint.take(80)} - cooling exit " +
                "${current.label.ifBlank { current.endpoint }} for ${coolSeconds}s"
        )

        val next = RotationEngine.pickAfterBan(all.map { if (it.id == penalized.id) penalized else it }, penalized, now)
        var swapped = false
        if (next != null && next.id != repo.activeNodeId) {
            repo.activeNodeId = next.id
            repo.log("INFO", "rotate", "Switched exit -> ${next.label.ifBlank { next.endpoint }}")
            notify("node")
        }

        if (signal.requiresIdentitySwap && repo.rotateIdentityOnBlock) {
            val profile = repo.activeProfile()
            if (profile != null) {
                val fresh = IdentityFactory.regenerate(profile)
                repo.upsertProfile(fresh)
                repo.activeProfileId = fresh.id
                swapped = true
                repo.log("INFO", "rotate", "Device identity regenerated -> ${fresh.deviceModel} / ${fresh.timezone}")
                notify("profile")
            }
        }

        val msg = when {
            next == null -> "No healthy exit left; add another exit"
            swapped -> "Rotated exit -> ${next.label.ifBlank { next.endpoint }}, new identity issued"
            else -> "Rotated exit -> ${next.label.ifBlank { next.endpoint }}"
        }
        return RotationResult(next, penalized, swapped, msg)
    }

    /** Called when a session works again: clear the burn streak on the active exit. */
    fun reportHealthy(urlHint: String = "") {
        val node = currentNode() ?: return
        if (node.bannedCount == 0 && node.cooldownUntil == 0L) return
        repo.upsertExit(node.copy(bannedCount = 0, cooldownUntil = 0L))
        repo.log("INFO", "rotate", "Session healthy again on ${node.label.ifBlank { node.endpoint }} ($urlHint)")
        notify("node")
    }

    fun isBanUrl(url: String): BanSignal = BanDetector.fromUrl(url)
}
