package dev.ghostroute.app.core

import java.util.SplittableRandom

/**
 * Builds coherent fake devices. Pools are matched so that the reported model, GPU, screen
 * geometry, Android version and browser build are plausible for one another.
 */
object IdentityFactory {

    private data class DeviceTemplate(
        val model: String,
        val android: String,
        val gpuVendor: String,
        val gpuRenderer: String,
        val width: Int,
        val height: Int,
        val dpr: Float,
        val ram: Float,
        val cores: Int
    )

    private data class RegionTemplate(
        val locale: String,
        val timezone: String,
        val lat: Double,
        val lon: Double
    )

    private val devices = listOf(
        DeviceTemplate("Pixel 8", "14", "Qualcomm", "Adreno (TM) 750", 412, 915, 2.625f, 8f, 8),
        DeviceTemplate("Pixel 7", "14", "ARM", "Mali-G710 MC10", 412, 915, 2.625f, 8f, 8),
        DeviceTemplate("Pixel 6a", "13", "ARM", "Mali-G78 MP20", 412, 892, 2.625f, 6f, 8),
        DeviceTemplate("SM-S918B", "14", "Qualcomm", "Adreno (TM) 740", 360, 780, 3.0f, 8f, 8),
        DeviceTemplate("SM-A546E", "14", "ARM", "Mali-G68 MP4", 384, 854, 2.8125f, 6f, 8),
        DeviceTemplate("SM-G991B", "13", "ARM", "Mali-G78 MP14", 360, 800, 3.0f, 8f, 8),
        DeviceTemplate("OnePlus LE2121", "13", "Qualcomm", "Adreno (TM) 660", 412, 919, 3.0f, 8f, 8),
        DeviceTemplate("OnePlus CPH2449", "14", "Qualcomm", "Adreno (TM) 740", 412, 919, 2.75f, 8f, 8),
        DeviceTemplate("Xiaomi 2211133G", "14", "Qualcomm", "Adreno (TM) 740", 393, 873, 2.75f, 8f, 8),
        DeviceTemplate("Redmi 23021RAA2Y", "13", "ARM", "Mali-G57 MC2", 393, 873, 2.75f, 6f, 8),
        DeviceTemplate("M2101K6G", "13", "Qualcomm", "Adreno (TM) 618", 393, 873, 2.75f, 6f, 8),
        DeviceTemplate("CPH2591", "14", "ARM", "Mali-G615 MC6", 412, 919, 2.5f, 8f, 8),
        DeviceTemplate("moto g84 5G", "14", "Qualcomm", "Adreno (TM) 619", 393, 873, 2.75f, 8f, 8),
        DeviceTemplate("Moto G Power", "13", "Qualcomm", "Adreno (TM) 619", 393, 893, 2.75f, 4f, 8),
        DeviceTemplate("Nothing Phone (2a)", "14", "ARM", "Mali-G615 MC2", 393, 873, 2.75f, 8f, 8),
        DeviceTemplate("RMX3708", "14", "MediaTek", "Mali-G615 MC6", 412, 919, 2.5f, 8f, 8)
    )

    private val regions = listOf(
        RegionTemplate("en-US", "America/Los_Angeles", 34.0522, -118.2437),
        RegionTemplate("en-US", "America/New_York", 40.7128, -74.0060),
        RegionTemplate("en-US", "America/Chicago", 41.8781, -87.6298),
        RegionTemplate("en-US", "America/Phoenix", 33.4484, -112.0740),
        RegionTemplate("en-CA", "America/Toronto", 43.6532, -79.3832),
        RegionTemplate("en-GB", "Europe/London", 51.5072, -0.1276),
        RegionTemplate("de-DE", "Europe/Berlin", 52.5200, 13.4050),
        RegionTemplate("fr-FR", "Europe/Paris", 48.8566, 2.3522),
        RegionTemplate("nl-NL", "Europe/Amsterdam", 52.3676, 4.9041),
        RegionTemplate("es-ES", "Europe/Madrid", 40.4168, -3.7038),
        RegionTemplate("pt-BR", "America/Sao_Paulo", -23.5505, -46.6333),
        RegionTemplate("en-AU", "Australia/Sydney", -33.8688, 151.2093),
        RegionTemplate("en-IN", "Asia/Kolkata", 28.6139, 77.2090),
        RegionTemplate("en-SG", "Asia/Singapore", 1.3521, 103.8198),
        RegionTemplate("ja-JP", "Asia/Tokyo", 35.6762, 139.6503),
        RegionTemplate("en-PH", "Asia/Manila", 14.5995, 120.9842)
    )

    private val chromeMajors = intArrayOf(128, 129, 130, 131, 132, 133, 134, 135, 136, 137, 138, 139, 140)

    fun create(name: String = "", seed: Long = System.nanoTime(), regionHint: String? = null): IdentityProfile {
        val rng = SplittableRandom(seed)
        val device = devices[rng.nextInt(devices.size)]
        val region = regionHint
            ?.let { hint -> regions.firstOrNull { it.timezone == hint || it.locale == hint } }
            ?: regions[rng.nextInt(regions.size)]

        val jitterLat = (rng.nextDouble() - 0.5) * 0.35
        val jitterLon = (rng.nextDouble() - 0.5) * 0.35

        return IdentityProfile(
            name = name.ifBlank { "identity-" + seed.toString(36).takeLast(5) },
            seed = seed,
            deviceModel = device.model,
            androidVersion = device.android,
            chromeMajor = chromeMajors[rng.nextInt(chromeMajors.size)],
            locale = region.locale,
            timezone = region.timezone,
            screenWidth = device.width,
            screenHeight = device.height,
            dpr = device.dpr,
            latitude = region.lat + jitterLat,
            longitude = region.lon + jitterLon,
            accuracyMeters = 8f + rng.nextInt(28),
            webglVendor = device.gpuVendor,
            webglRenderer = device.gpuRenderer,
            hardwareConcurrency = device.cores,
            deviceMemoryGb = device.ram,
            touchPoints = 5 + rng.nextInt(5),
            canvasSeed = rng.nextInt(1, Int.MAX_VALUE),
            audioSeed = rng.nextInt(1, Int.MAX_VALUE)
        )
    }

    /** Fresh seed, same human-friendly name. */
    fun regenerate(old: IdentityProfile): IdentityProfile =
        create(old.name, System.nanoTime() xor old.seed)
}
