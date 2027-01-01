package dev.ghostroute.app.vpn

/**
 * Minimal IPv4 / TCP / UDP serialisation used by the TUN relay.
 * No Android dependencies so the arithmetic can be unit tested on the JVM.
 */
object Ipv4Tcp {

    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10

    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    data class IpHeader(
        val headerLength: Int,
        val totalLength: Int,
        val protocol: Int,
        val srcIp: Int,
        val dstIp: Int,
        val ttl: Int
    )

    data class TcpHeader(
        val srcPort: Int,
        val dstPort: Int,
        val seq: Long,
        val ack: Long,
        val dataOffset: Int,
        val flags: Int,
        val window: Int,
        val payloadOffset: Int,
        val payloadLength: Int
    )

    data class UdpHeader(
        val srcPort: Int,
        val dstPort: Int,
        val payloadOffset: Int,
        val payloadLength: Int
    )

    fun u8(b: ByteArray, off: Int): Int = b[off].toInt() and 0xFF
    fun u16(b: ByteArray, off: Int): Int = (u8(b, off) shl 8) or u8(b, off + 1)
    fun u32(b: ByteArray, off: Int): Long =
        (u8(b, off).toLong() shl 24) or (u8(b, off + 1).toLong() shl 16) or
            (u8(b, off + 2).toLong() shl 8) or u8(b, off + 3).toLong()

    fun put16(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v shr 8) and 0xFF).toByte()
        b[off + 1] = (v and 0xFF).toByte()
    }

    fun put32(b: ByteArray, off: Int, v: Long) {
        b[off] = ((v shr 24) and 0xFF).toByte()
        b[off + 1] = ((v shr 16) and 0xFF).toByte()
        b[off + 2] = ((v shr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    fun parseIp(buf: ByteArray, length: Int): IpHeader? {
        if (length < 20) return null
        if ((u8(buf, 0) shr 4) != 4) return null
        val ihl = (u8(buf, 0) and 0x0F) * 4
        if (ihl < 20 || length < ihl) return null
        val total = u16(buf, 2)
        if (total < ihl) return null
        return IpHeader(
            headerLength = ihl,
            totalLength = minOf(total, length),
            protocol = u8(buf, 9),
            srcIp = u32(buf, 12).toInt(),
            dstIp = u32(buf, 16).toInt(),
            ttl = u8(buf, 8)
        )
    }

    fun parseTcp(buf: ByteArray, ip: IpHeader): TcpHeader? {
        if (ip.protocol != PROTO_TCP) return null
        val off = ip.headerLength
        if (ip.totalLength < off + 20) return null
        val dataOffset = (u8(buf, off + 12) shr 4) * 4
        if (dataOffset < 20) return null
        val payloadOffset = off + dataOffset
        if (payloadOffset > ip.totalLength) return null
        return TcpHeader(
            srcPort = u16(buf, off),
            dstPort = u16(buf, off + 2),
            seq = u32(buf, off + 4),
            ack = u32(buf, off + 8),
            dataOffset = dataOffset,
            flags = u8(buf, off + 13),
            window = u16(buf, off + 14),
            payloadOffset = payloadOffset,
            payloadLength = ip.totalLength - payloadOffset
        )
    }

    fun parseUdp(buf: ByteArray, ip: IpHeader): UdpHeader? {
        if (ip.protocol != PROTO_UDP) return null
        val off = ip.headerLength
        if (ip.totalLength < off + 8) return null
        return UdpHeader(
            srcPort = u16(buf, off),
            dstPort = u16(buf, off + 2),
            payloadOffset = off + 8,
            payloadLength = ip.totalLength - off - 8
        )
    }

    /** Checksum of an IPv4 pseudo header + segment. Returns the value to write into the field. */
    fun transportChecksum(
        srcIp: Int,
        dstIp: Int,
        protocol: Int,
        buf: ByteArray,
        offset: Int,
        segmentLen: Int
    ): Int {
        var sum = 0
        sum += (srcIp ushr 16) and 0xFFFF
        sum += srcIp and 0xFFFF
        sum += (dstIp ushr 16) and 0xFFFF
        sum += dstIp and 0xFFFF
        sum += protocol and 0xFFFF
        sum += segmentLen and 0xFFFF
        var i = offset
        val end = offset + segmentLen
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (buf[i].toInt() and 0xFF) shl 8
        while ((sum shr 16) != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    fun buildTcp(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int,
        payload: ByteArray? = null,
        payloadLen: Int = payload?.size ?: 0,
        mss: Int = 0,
        ttl: Int = 64
    ): ByteArray {
        val optLen = if (mss > 0 && (flags and SYN) != 0) 4 else 0
        val tcpHeaderLen = 20 + optLen
        val totalLen = 20 + tcpHeaderLen + payloadLen
        val pkt = ByteArray(totalLen)

        // IPv4 header
        pkt[0] = 0x45
        pkt[1] = 0
        put16(pkt, 2, totalLen)
        put16(pkt, 4, 0) // id
        put16(pkt, 6, 0x4000) // DF
        pkt[8] = ttl.toByte()
        pkt[9] = PROTO_TCP.toByte()
        put16(pkt, 10, 0)
        put32(pkt, 12, srcIp.toLong() and 0xFFFFFFFFL)
        put32(pkt, 16, dstIp.toLong() and 0xFFFFFFFFL)
        put16(pkt, 10, ipChecksum(pkt, 20))

        val t = 20
        put16(pkt, t, srcPort)
        put16(pkt, t + 2, dstPort)
        put32(pkt, t + 4, seq and 0xFFFFFFFFL)
        put32(pkt, t + 8, ack and 0xFFFFFFFFL)
        pkt[t + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
        pkt[t + 13] = flags.toByte()
        put16(pkt, t + 14, window)
        put16(pkt, t + 16, 0)
        put16(pkt, t + 18, 0)
        if (optLen == 4) {
            pkt[t + 20] = 2
            pkt[t + 21] = 4
            put16(pkt, t + 22, mss)
        }
        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, 0, pkt, t + tcpHeaderLen, payloadLen)
        }
        val segLen = tcpHeaderLen + payloadLen
        val csum = transportChecksum(srcIp, dstIp, PROTO_TCP, pkt, t, segLen)
        put16(pkt, t + 16, csum)
        return pkt
    }

    fun buildUdp(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        ttl: Int = 64
    ): ByteArray {
        val totalLen = 20 + 8 + payload.size
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        put16(pkt, 2, totalLen)
        put16(pkt, 6, 0x4000)
        pkt[8] = ttl.toByte()
        pkt[9] = PROTO_UDP.toByte()
        put32(pkt, 12, srcIp.toLong() and 0xFFFFFFFFL)
        put32(pkt, 16, dstIp.toLong() and 0xFFFFFFFFL)
        put16(pkt, 10, ipChecksum(pkt, 20))

        val u = 20
        put16(pkt, u, srcPort)
        put16(pkt, u + 2, dstPort)
        put16(pkt, u + 4, 8 + payload.size)
        put16(pkt, u + 6, 0)
        System.arraycopy(payload, 0, pkt, u + 8, payload.size)
        // A zero UDP checksum is legal for IPv4; only write a real one when it is non-zero.
        var csum = transportChecksum(srcIp, dstIp, PROTO_UDP, pkt, u, 8 + payload.size)
        if (csum == 0) csum = 0xFFFF
        put16(pkt, u + 6, csum)
        return pkt
    }

    fun ipChecksum(pkt: ByteArray, headerLen: Int): Int {
        var sum = 0
        var i = 0
        while (i + 1 < headerLen) {
            sum += ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
            i += 2
        }
        while ((sum shr 16) != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    // Sequence-number arithmetic (32-bit wrap-around)
    fun seqAdd(a: Long, b: Long): Long = (a + b) and 0xFFFFFFFFL
    fun seqDiff(a: Long, b: Long): Long {
        var d = a - b
        if (d > 0x7FFFFFFFL) d -= 0x100000000L
        if (d < -0x80000000L) d += 0x100000000L
        return d
    }

    fun ipToString(ip: Int): String =
        "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"
}
