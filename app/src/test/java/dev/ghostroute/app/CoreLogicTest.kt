package dev.ghostroute.app

import dev.ghostroute.app.core.BanDetector
import dev.ghostroute.app.core.BanSignal
import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.core.FingerprintScript
import dev.ghostroute.app.core.IdentityFactory
import dev.ghostroute.app.core.ProtocolKind
import dev.ghostroute.app.core.SignalKind
import dev.ghostroute.app.net.ExitProbe
import dev.ghostroute.app.net.ProbeResult
import dev.ghostroute.app.net.RotationEngine
import dev.ghostroute.app.vpn.Ipv4Tcp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream

class CoreLogicTest {

    // ------------------------------------------------------------- identity

    @Test
    fun identityIsDeterministicForSameSeed() {
        val a = IdentityFactory.create("alpha", 42L)
        val b = IdentityFactory.create("alpha", 42L)
        assertEquals(a.deviceModel, b.deviceModel)
        assertEquals(a.timezone, b.timezone)
        assertEquals(a.canvasSeed, b.canvasSeed)
        assertEquals(a.userAgent, b.userAgent)
    }

    @Test
    fun regenerateKeepsNameButChangesFingerprint() {
        val a = IdentityFactory.create("alpha", 42L)
        val b = IdentityFactory.regenerate(a)
        assertEquals(a.name, b.name)
        assertNotEquals(a.seed, b.seed)
        assertTrue(b.userAgent.startsWith("Mozilla/5.0 (Linux; Android "))
    }

    @Test
    fun fingerprintScriptCarriesIdentityConstants() {
        val p = IdentityFactory.create("alpha", 7L)
        val js = FingerprintScript.build(p)
        assertTrue(js.contains("var SEED = ${p.canvasSeed};"))
        assertTrue(js.contains(p.timezone))
        assertTrue(js.contains("getTimezoneOffset"))
        assertTrue(js.contains("webgl_debug_renderer_info"))
        assertTrue(js.contains("RTCPeerConnection"))
        assertTrue(js.contains("toDataURL"))
    }

    // ----------------------------------------------------------- ban signal

    @Test
    fun checkpointUrlIsAChallenge() {
        val s = BanDetector.fromUrl("https://www.facebook.com/checkpoint/?next=https%3A%2F%2Fwww.facebook.com")
        assertTrue(s.isBan)
        assertEquals(SignalKind.CHALLENGE, s.kind)
    }

    @Test
    fun accountLockTextAsksForIdentitySwap() {
        val s = BanDetector.fromText("Your account has been locked. We need to verify it's you.")
        assertTrue(s.isBan)
        assertTrue(s.requiresIdentitySwap)
    }

    @Test
    fun rateLimitTextIsRecognised() {
        val s = BanDetector.fromText("You're Temporarily Blocked. Please try again later.")
        assertEquals(SignalKind.RATE_LIMIT, s.kind)
        assertTrue(s.fatalForExit)
    }

    @Test
    fun ordinaryPageTextIsNotABan() {
        val s = BanDetector.fromText("Welcome to Facebook. Log in to see photos and updates from friends.")
        assertFalse(s.isBan)
    }

    @Test
    fun status429IsRateLimited() {
        val s = BanDetector.fromUrl("https://www.instagram.com/", 429)
        assertEquals(SignalKind.RATE_LIMIT, s.kind)
    }

    @Test
    fun combineKeepsMostSevereSignal() {
        val s = BanDetector.combine(
            "https://www.facebook.com/checkpoint/",
            "Your account has been suspended"
        )
        assertEquals(SignalKind.ACCOUNT_BLOCK, s.kind)
        assertTrue(s.requiresIdentitySwap)
    }

    @Test
    fun watchedHosts() {
        assertTrue(BanDetector.isWatchedHost("m.facebook.com"))
        assertTrue(BanDetector.isWatchedHost("www.instagram.com"))
        assertTrue(BanDetector.isWatchedHost("static.cdninstagram.com"))
        assertFalse(BanDetector.isWatchedHost("example.com"))
    }

    // ------------------------------------------------------------- rotation

    private fun node(
        id: String,
        region: String = "",
        latency: Int = -1,
        cooldown: Long = 0L,
        banned: Int = 0,
        enabled: Boolean = true
    ) = ExitNode(
        id = id, label = id, host = "10.0.0.${id.hashCode() and 0xFF}", port = 1080,
        protocol = ProtocolKind.SOCKS5, expectedRegion = region,
        latencyMs = latency, cooldownUntil = cooldown, bannedCount = banned, enabled = enabled
    )

    @Test
    fun rankingPrefersMeasuredFastExits() {
        val now = 1_000_000L
        val nodes = listOf(
            node("slow", latency = 900),
            node("fast", latency = 50),
            node("unknown", latency = -1),
            node("cooling", latency = 10, cooldown = now + 60_000)
        )
        val ranked = RotationEngine.rank(nodes, now)
        assertEquals(listOf("fast", "slow", "unknown", "cooling"), ranked.map { it.id })
    }

    @Test
    fun pickSkipsCoolingNodes() {
        val now = 1_000_000L
        val nodes = listOf(
            node("a", cooldown = now + 5000),
            node("b", latency = 200)
        )
        assertEquals("b", RotationEngine.pick(nodes, now)?.id)
    }

    @Test
    fun penalizeAppliesExponentialBackoffCappedAt30Min() {
        val now = 0L
        var n = node("x")
        var total = 0L
        repeat(9) {
            n = RotationEngine.penalize(n, BanSignal(SignalKind.RATE_LIMIT, "test"), now)
        }
        total = n.cooldownUntil - now
        assertTrue("cooldown should be capped at 30min, was $total", total <= RotationEngine.MAX_COOLDOWN_MS)
        assertEquals(RotationEngine.MAX_COOLDOWN_MS, total)

        val first = RotationEngine.penalize(node("y"), BanSignal(SignalKind.RATE_LIMIT, "t"), now)
        assertEquals(60_000L, first.cooldownUntil)
        val second = RotationEngine.penalize(first, BanSignal(SignalKind.RATE_LIMIT, "t"), now)
        assertEquals(120_000L, second.cooldownUntil)
    }

    @Test
    fun pickAfterBanPrefersDifferentRegion() {
        val now = 1_000_000L
        val burned = node("us1", region = "us", cooldown = now + 60_000, banned = 1)
        val sameRegion = node("us2", region = "us", latency = 10)
        val otherRegion = node("de1", region = "de", latency = 80)
        val next = RotationEngine.pickAfterBan(listOf(burned, sameRegion, otherRegion), burned, now)
        assertEquals("de1", next?.id)
    }

    @Test
    fun healthyProbeResetsBurnStreak() {
        val now = 5_000L
        val burned = node("a", cooldown = now + 60_000, banned = 3, latency = 900)
        val healed = RotationEngine.markHealthy(burned, ProbeResult(true, "1.2.3.4", "Germany", "DE", 120), now)
        assertEquals(0, healed.bannedCount)
        assertEquals(0L, healed.cooldownUntil)
        assertEquals(120, healed.latencyMs)
        assertEquals("1.2.3.4", healed.exitIp)
    }

    // ------------------------------------------------------------- packets

    @Test
    fun ipv4HeaderChecksumIsValid() {
        val pkt = Ipv4Tcp.buildTcp(
            srcIp = 0x0A420001, dstIp = 0x0A420002,
            srcPort = 443, dstPort = 40000,
            seq = 100, ack = 200, flags = Ipv4Tcp.SYN or Ipv4Tcp.ACK, window = 65535, mss = 1400
        )
        // Recomputing the checksum over the finished header yields 0.
        val sum = Ipv4Tcp.ipChecksum(pkt, 20)
        assertEquals(0, sum)
        val ip = Ipv4Tcp.parseIp(pkt, pkt.size)!!
        assertEquals(20, ip.headerLength)
        assertEquals(Ipv4Tcp.PROTO_TCP, ip.protocol)
        assertEquals(pkt.size, ip.totalLength)
    }

    @Test
    fun tcpSegmentRoundTrips() {
        val payload = "hello ghost".toByteArray()
        val pkt = Ipv4Tcp.buildTcp(
            srcIp = 0x0A420001, dstIp = 0x0A420002,
            srcPort = 443, dstPort = 40000,
            seq = 500, ack = 900, flags = Ipv4Tcp.PSH or Ipv4Tcp.ACK,
            window = 65535, payload = payload, payloadLen = payload.size
        )
        val ip = Ipv4Tcp.parseIp(pkt, pkt.size)!!
        val tcp = Ipv4Tcp.parseTcp(pkt, ip)!!
        assertEquals(payload.size, tcp.payloadLength)
        assertEquals(500L, tcp.seq)
        assertEquals(900L, tcp.ack)
        assertEquals("hello ghost", String(pkt, tcp.payloadOffset, tcp.payloadLength))
    }

    @Test
    fun tcpChecksumIsValid() {
        val payload = "abc".toByteArray()
        val pkt = Ipv4Tcp.buildTcp(
            srcIp = 0x0A420001, dstIp = 0x0A420002,
            srcPort = 443, dstPort = 40000,
            seq = 1, ack = 1, flags = Ipv4Tcp.ACK,
            window = 65535, payload = payload, payloadLen = payload.size
        )
        val segLen = pkt.size - 20
        val verify = Ipv4Tcp.transportChecksum(0x0A420001, 0x0A420002, Ipv4Tcp.PROTO_TCP, pkt, 20, segLen)
        assertEquals(0, verify)
    }

    @Test
    fun sequenceArithmeticWraps() {
        val near = 0xFFFFFFFEL
        val wrapped = Ipv4Tcp.seqAdd(near, 4L)
        assertEquals(2L, wrapped)
        assertEquals(4L, Ipv4Tcp.seqDiff(2L, 0xFFFFFFFEL))
        assertTrue(Ipv4Tcp.seqDiff(0xFFFFFFFEL, 2L) < 0)
    }

    // ----------------------------------------------------------- http read

    @Test
    fun readsContentLengthBody() {
        val raw = "HTTP/1.1 200 OK\r\nContent-Length: 11\r\n\r\n{\"ip\":\"x\"}!"
        val body = ExitProbe.readHttpBody(BufferedInputStream(ByteArrayInputStream(raw.toByteArray())))
        assertEquals("{\"ip\":\"x\"}!", body)
    }

    @Test
    fun readsChunkedBody() {
        val raw = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        val body = ExitProbe.readHttpBody(BufferedInputStream(ByteArrayInputStream(raw.toByteArray())))
        assertEquals("hello world", body)
    }

    @Test(expected = java.io.IOException::class)
    fun rateLimitedHttpResponseThrows() {
        val raw = "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\n\r\n"
        ExitProbe.readHttpBody(BufferedInputStream(ByteArrayInputStream(raw.toByteArray())))
    }
}
