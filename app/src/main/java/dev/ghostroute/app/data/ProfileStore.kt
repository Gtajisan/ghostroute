package dev.ghostroute.app.data

import android.content.Context
import android.content.SharedPreferences
import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.core.IdentityProfile
import dev.ghostroute.app.core.LogEvent
import dev.ghostroute.app.core.TunnelMode
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single source of truth for profiles, exits, settings and the in-memory event log.
 * SharedPreferences is plenty here: the payload is a few KB of JSON.
 */
class ProfileStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("ghostroute", Context.MODE_PRIVATE)

    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val log = ArrayDeque<LogEvent>()
    private val logListeners = CopyOnWriteArrayList<(LogEvent) -> Unit>()
    private val lock = Any()

    // ------------------------------------------------------------- settings

    var activeProfileId: String
        get() = prefs.getString("active_profile", "") ?: ""
        set(value) = prefs.edit().putString("active_profile", value).apply()

    var activeNodeId: String
        get() = prefs.getString("active_node", "") ?: ""
        set(value) = prefs.edit().putString("active_node", value).apply()

    var tunnelMode: TunnelMode
        get() = runCatching { TunnelMode.valueOf(prefs.getString("tunnel_mode", "CONTAINER_ONLY")!!) }
            .getOrDefault(TunnelMode.CONTAINER_ONLY)
        set(value) = prefs.edit().putString("tunnel_mode", value.name).apply()

    var autoRotate: Boolean
        get() = prefs.getBoolean("auto_rotate", true)
        set(value) = prefs.edit().putBoolean("auto_rotate", value).apply()

    var rotateIdentityOnBlock: Boolean
        get() = prefs.getBoolean("rotate_identity", true)
        set(value) = prefs.edit().putBoolean("rotate_identity", value).apply()

    var dnsThroughTunnel: Boolean
        get() = prefs.getBoolean("dns_tunnel", true)
        set(value) = prefs.edit().putBoolean("dns_tunnel", value).apply()

    var webrtcBlock: Boolean
        get() = prefs.getBoolean("webrtc_block", true)
        set(value) = prefs.edit().putBoolean("webrtc_block", value).apply()

    // ------------------------------------------------------------- profiles

    fun profiles(): List<IdentityProfile> {
        val raw = prefs.getString("profiles", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return (0 until arr.length()).map { IdentityProfile.fromJson(arr.getJSONObject(it)) }
    }

    private fun saveProfiles(list: List<IdentityProfile>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("profiles", arr.toString()).apply()
        notifyChanged("profiles")
    }

    fun upsertProfile(profile: IdentityProfile) {
        val list = profiles().toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(profile)
        saveProfiles(list)
    }

    fun deleteProfile(id: String) {
        saveProfiles(profiles().filterNot { it.id == id })
        if (activeProfileId == id) activeProfileId = ""
    }

    fun activeProfile(): IdentityProfile? {
        val all = profiles()
        return all.firstOrNull { it.id == activeProfileId } ?: all.firstOrNull()
    }

    // ---------------------------------------------------------------- exits

    fun exits(): List<ExitNode> {
        val raw = prefs.getString("exits", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return (0 until arr.length()).map { ExitNode.fromJson(arr.getJSONObject(it)) }
    }

    private fun saveExits(list: List<ExitNode>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("exits", arr.toString()).apply()
        notifyChanged("exits")
    }

    fun upsertExit(node: ExitNode) {
        val list = exits().toMutableList()
        val idx = list.indexOfFirst { it.id == node.id }
        if (idx >= 0) list[idx] = node else list.add(node)
        saveExits(list)
    }

    fun deleteExit(id: String) {
        saveExits(exits().filterNot { it.id == id })
    }

    fun exitsSnapshot(): List<ExitNode> = exits()

    // ------------------------------------------------------------------ log

    fun log(level: String, tag: String, message: String) {
        val event = LogEvent(level = level, tag = tag, message = message)
        synchronized(lock) {
            log.addFirst(event)
            while (log.size > 400) log.removeLast()
        }
        logListeners.forEach { runCatching { it(event) } }
    }

    fun logs(): List<LogEvent> = synchronized(lock) { log.toList() }

    fun clearLogs() = synchronized(lock) { log.clear() }

    fun addLogListener(l: (LogEvent) -> Unit) = logListeners.add(l)
    fun removeLogListener(l: (LogEvent) -> Unit) = logListeners.remove(l)
    fun addListener(l: (String) -> Unit) = listeners.add(l)
    fun removeListener(l: (String) -> Unit) = listeners.remove(l)

    private fun notifyChanged(what: String) = listeners.forEach { runCatching { it(what) } }

    fun toExportJson(): String = JSONObject().apply {
        put("version", 1)
        put("exits", JSONArray().also { a -> exits().forEach { a.put(it.toJson()) } })
        put("profiles", JSONArray().also { a -> profiles().forEach { a.put(it.toJson()) } })
    }.toString()
}
