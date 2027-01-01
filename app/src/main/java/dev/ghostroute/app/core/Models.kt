package dev.ghostroute.app.core

import org.json.JSONObject
import java.util.UUID

enum class ProtocolKind { SOCKS5, HTTP_CONNECT }

/** One exit endpoint used to leave the local network. */
data class ExitNode(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val host: String = "",
    val port: Int = 1080,
    val protocol: ProtocolKind = ProtocolKind.SOCKS5,
    val username: String = "",
    val password: String = "",
    val tlsToProxy: Boolean = false,
    val expectedRegion: String = "",
    val enabled: Boolean = true,
    val latencyMs: Int = -1,
    val exitIp: String = "",
    val exitCountry: String = "",
    val bannedCount: Int = 0,
    val cooldownUntil: Long = 0L,
    val lastCheckedAt: Long = 0L
) {
    val endpoint: String get() = "$host:$port"

    fun isCooling(now: Long = System.currentTimeMillis()): Boolean = cooldownUntil > now

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("host", host)
        put("port", port)
        put("protocol", protocol.name)
        put("username", username)
        put("password", password)
        put("tlsToProxy", tlsToProxy)
        put("expectedRegion", expectedRegion)
        put("enabled", enabled)
        put("latencyMs", latencyMs)
        put("exitIp", exitIp)
        put("exitCountry", exitCountry)
        put("bannedCount", bannedCount)
        put("cooldownUntil", cooldownUntil)
        put("lastCheckedAt", lastCheckedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): ExitNode = ExitNode(
            id = o.optString("id", UUID.randomUUID().toString()),
            label = o.optString("label"),
            host = o.optString("host"),
            port = o.optInt("port", 1080),
            protocol = runCatching { ProtocolKind.valueOf(o.optString("protocol", "SOCKS5")) }
                .getOrDefault(ProtocolKind.SOCKS5),
            username = o.optString("username"),
            password = o.optString("password"),
            tlsToProxy = o.optBoolean("tlsToProxy", false),
            expectedRegion = o.optString("expectedRegion"),
            enabled = o.optBoolean("enabled", true),
            latencyMs = o.optInt("latencyMs", -1),
            exitIp = o.optString("exitIp"),
            exitCountry = o.optString("exitCountry"),
            bannedCount = o.optInt("bannedCount", 0),
            cooldownUntil = o.optLong("cooldownUntil", 0L),
            lastCheckedAt = o.optLong("lastCheckedAt", 0L)
        )
    }
}

/**
 * A fake device identity. Everything the web layer can see is derived from here so that
 * repeated sessions look like one consistent device instead of a random soup.
 */
data class IdentityProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val seed: Long = 0L,
    val deviceModel: String = "",
    val androidVersion: String = "",
    val chromeMajor: Int = 132,
    val locale: String = "en-US",
    val timezone: String = "America/Los_Angeles",
    val screenWidth: Int = 412,
    val screenHeight: Int = 915,
    val dpr: Float = 2.625f,
    val latitude: Double = 34.0522,
    val longitude: Double = -118.2437,
    val accuracyMeters: Float = 12f,
    val webglVendor: String = "Qualcomm",
    val webglRenderer: String = "Adreno (TM) 750",
    val hardwareConcurrency: Int = 8,
    val deviceMemoryGb: Float = 8f,
    val touchPoints: Int = 5,
    val canvasSeed: Int = 1337,
    val audioSeed: Int = 4242,
    val createdAt: Long = System.currentTimeMillis()
) {
    val userAgent: String
        get() = "Mozilla/5.0 (Linux; Android ${androidVersion}; ${deviceModel}) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/${chromeMajor}.0.0.0 Mobile Safari/537.36"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("seed", seed)
        put("deviceModel", deviceModel)
        put("androidVersion", androidVersion)
        put("chromeMajor", chromeMajor)
        put("locale", locale)
        put("timezone", timezone)
        put("screenWidth", screenWidth)
        put("screenHeight", screenHeight)
        put("dpr", dpr.toDouble())
        put("latitude", latitude)
        put("longitude", longitude)
        put("accuracyMeters", accuracyMeters.toDouble())
        put("webglVendor", webglVendor)
        put("webglRenderer", webglRenderer)
        put("hardwareConcurrency", hardwareConcurrency)
        put("deviceMemoryGb", deviceMemoryGb.toDouble())
        put("touchPoints", touchPoints)
        put("canvasSeed", canvasSeed)
        put("audioSeed", audioSeed)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject): IdentityProfile = IdentityProfile(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name"),
            seed = o.optLong("seed"),
            deviceModel = o.optString("deviceModel"),
            androidVersion = o.optString("androidVersion"),
            chromeMajor = o.optInt("chromeMajor", 132),
            locale = o.optString("locale", "en-US"),
            timezone = o.optString("timezone", "America/Los_Angeles"),
            screenWidth = o.optInt("screenWidth", 412),
            screenHeight = o.optInt("screenHeight", 915),
            dpr = o.optDouble("dpr", 2.625).toFloat(),
            latitude = o.optDouble("latitude", 34.0522),
            longitude = o.optDouble("longitude", -118.2437),
            accuracyMeters = o.optDouble("accuracyMeters", 12.0).toFloat(),
            webglVendor = o.optString("webglVendor", "Qualcomm"),
            webglRenderer = o.optString("webglRenderer", "Adreno (TM) 750"),
            hardwareConcurrency = o.optInt("hardwareConcurrency", 8),
            deviceMemoryGb = o.optDouble("deviceMemoryGb", 8.0).toFloat(),
            touchPoints = o.optInt("touchPoints", 5),
            canvasSeed = o.optInt("canvasSeed", 1337),
            audioSeed = o.optInt("audioSeed", 4242),
            createdAt = o.optLong("createdAt", System.currentTimeMillis())
        )
    }
}

enum class TunnelMode { CONTAINER_ONLY, FULL_DEVICE }

enum class SignalKind { NONE, RATE_LIMIT, CHALLENGE, ACCOUNT_BLOCK, NETWORK_BLOCK }

/** Result of inspecting a page/response for a Meta-style block wall. */
data class BanSignal(
    val kind: SignalKind,
    val reason: String,
    val fatalForExit: Boolean = true,
    val requiresIdentitySwap: Boolean = false
) {
    val isBan: Boolean get() = kind != SignalKind.NONE
}

data class LogEvent(
    val at: Long = System.currentTimeMillis(),
    val level: String = "INFO",
    val tag: String = "app",
    val message: String = ""
)
