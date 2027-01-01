package dev.ghostroute.app.vpn

import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.net.ProxyTunnel
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Userspace IPv4 relay feeding the VpnService TUN device.
 *
 * TCP connections are terminated here and forwarded through the active exit (SOCKS5 / HTTP
 * CONNECT), so the exit performs the real connection and the device never talks to the target
 * directly. UDP is only used for DNS, which is answered over TCP through the exit (no local
 * resolver involvement, no plaintext DNS leak).
 *
 * This is a v1 stack: single-segment retransmission with exponential backoff, no SACK, no
 * window scaling. It is deliberately small and deterministic rather than a full TCP stack.
 */
class TunEngine(
    private val tunFd: FileDescriptor,
    private val nodeProvider: () -> ExitNode?,
    private val protect: (Socket) -> Unit,
    private val log: (String) -> Unit
) {
    private val running = AtomicBoolean(true)
    private val input = FileInputStream(tunFd)
    private val output = FileOutputStream(tunFd)
    private val writeLock = Any()
    private val connections = ConcurrentHashMap<String, TcpConnection>()
    private val dnsPool = Executors.newFixedThreadPool(4)
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    val bytesUp = AtomicLong()
    val bytesDown = AtomicLong()

    private val poison = ByteArray(0)
    private val mss = 1400

    fun run() {
        scheduler.scheduleAtFixedRate({ tick() }, 250, 250, TimeUnit.MILLISECONDS)
        val buf = ByteArray(32767)
        try {
            while (running.get()) {
                val n = try {
                    input.read(buf)
                } catch (e: IOException) {
                    break
                }
                if (n <= 0) continue
                try {
                    handlePacket(buf, n)
                } catch (e: Exception) {
                    log("packet error: ${e.message}")
                }
            }
        } finally {
            shutdown()
        }
    }

    fun shutdown() {
        if (!running.compareAndSet(true, false)) return
        connections.values.forEach { runCatching { it.close() } }
        connections.clear()
        runCatching { scheduler.shutdownNow() }
        runCatching { dnsPool.shutdownNow() }
        runCatching { input.close() }
        runCatching { output.close() }
    }

    fun connectionCount(): Int = connections.size

    // ------------------------------------------------------------- dispatch

    private fun handlePacket(buf: ByteArray, len: Int) {
        val ip = Ipv4Tcp.parseIp(buf, len) ?: return
        when (ip.protocol) {
            Ipv4Tcp.PROTO_TCP -> {
                val tcp = Ipv4Tcp.parseTcp(buf, ip) ?: return
                handleTcp(buf, ip, tcp)
            }
            Ipv4Tcp.PROTO_UDP -> {
                val udp = Ipv4Tcp.parseUdp(buf, ip) ?: return
                if (udp.dstPort == 53) handleDns(buf, ip, udp)
            }
        }
    }

    private fun handleTcp(buf: ByteArray, ip: Ipv4Tcp.IpHeader, tcp: Ipv4Tcp.TcpHeader) {
        val key = connKey(ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort)
        val isSyn = (tcp.flags and Ipv4Tcp.SYN) != 0 && (tcp.flags and Ipv4Tcp.ACK) == 0
        val existing = connections[key]

        if (isSyn) {
            if (existing != null) {
                existing.resendSynAck()
            } else {
                val conn = TcpConnection(key, ip, tcp)
                connections[key] = conn
                conn.start()
            }
            return
        }

        if (existing == null) {
            if ((tcp.flags and Ipv4Tcp.RST) == 0) sendRst(ip, tcp)
            return
        }
        existing.onClientPacket(tcp, buf)
    }

    private fun connKey(srcIp: Int, srcPort: Int, dstIp: Int, dstPort: Int): String =
        "$srcIp:$srcPort>$dstIp:$dstPort"

    private fun handleDns(buf: ByteArray, ip: Ipv4Tcp.IpHeader, udp: Ipv4Tcp.UdpHeader) {
        if (udp.payloadLength < 12) return
        val query = buf.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        dnsPool.execute {
            try {
                val node = nodeProvider() ?: return@execute
                ProxyTunnel.open(node, "1.1.1.1", 53, 8000, protect).use { s ->
                    val out = DataOutputStream(s.getOutputStream())
                    out.writeShort(query.size)
                    out.write(query)
                    out.flush()
                    val inp = DataInputStream(s.getInputStream())
                    val respLen = inp.readUnsignedShort()
                    val resp = ByteArray(respLen)
                    inp.readFully(resp)
                    val pkt = Ipv4Tcp.buildUdp(ip.dstIp, ip.srcIp, udp.dstPort, udp.srcPort, resp)
                    write(pkt)
                    bytesDown.addAndGet(resp.size.toLong())
                }
            } catch (e: Exception) {
                log("dns error: ${e.message}")
            }
        }
    }

    private fun write(pkt: ByteArray) {
        if (!running.get()) return
        synchronized(writeLock) {
            try {
                output.write(pkt)
            } catch (e: IOException) {
                log("tun write failed: ${e.message}")
            }
        }
    }

    private fun sendRst(ip: Ipv4Tcp.IpHeader, tcp: Ipv4Tcp.TcpHeader) {
        val pkt = Ipv4Tcp.buildTcp(
            ip.dstIp, ip.srcIp, tcp.dstPort, tcp.srcPort,
            tcp.ack, Ipv4Tcp.seqAdd(tcp.seq, tcp.payloadLength.toLong()),
            Ipv4Tcp.RST or Ipv4Tcp.ACK, 0
        )
        write(pkt)
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val iterator = connections.entries.iterator()
        while (iterator.hasNext()) {
            val conn = iterator.next().value
            if (conn.onTick(now)) {
                iterator.remove()
            }
        }
    }

    private data class Segment(
        val seq: Long,
        val data: ByteArray,
        val flags: Int,
        var lastSent: Long
    )

    // ------------------------------------------------------------ connection

    private inner class TcpConnection(
        private val key: String,
        ip: Ipv4Tcp.IpHeader,
        syn: Ipv4Tcp.TcpHeader
    ) {
        private val clientIp = ip.srcIp
        private val clientPort = syn.srcPort
        private val serverIp = ip.dstIp
        private val serverPort = syn.dstPort
        private val serverHost = Ipv4Tcp.ipToString(ip.dstIp)

        private var seqOut: Long = (java.util.Random().nextInt().toLong() and 0xFFFFFFFFL)
        private var ackIn: Long = Ipv4Tcp.seqAdd(syn.seq, 1L)

        private val closed = AtomicBoolean(false)
        private val outQueue = LinkedBlockingQueue<ByteArray>()
        private var peerSocket: Socket? = null
        private var established = false

        private val unacked = ArrayDeque<Segment>()
        private var rto = 400L
        private var finalAckAt = 0L
        private var clientFin = false
        private var serverFin = false
        private var finSentAt = 0L

        fun start() {
            resendSynAck()
            Thread({ writerLoop() }, "ghost-tx-$clientPort").apply { isDaemon = true }.start()
        }

        fun resendSynAck() {
            val pkt = Ipv4Tcp.buildTcp(
                serverIp, clientIp, serverPort, clientPort,
                seqOut, ackIn, Ipv4Tcp.SYN or Ipv4Tcp.ACK, 65535, mss = mss
            )
            write(pkt)
        }

        private fun writerLoop() {
            val node = nodeProvider()
            if (node == null) {
                fail("no exit configured")
                return
            }
            try {
                val socket = ProxyTunnel.open(node, serverHost, serverPort, 20_000, protect)
                socket.tcpNoDelay = true
                peerSocket = socket
                established = true
                Thread({ readerLoop(socket) }, "ghost-rx-$clientPort").apply { isDaemon = true }.start()

                val out = socket.getOutputStream()
                while (!closed.get()) {
                    val data = outQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    if (data === poison) {
                        runCatching { socket.shutdownOutput() }
                        break
                    }
                    out.write(data)
                    out.flush()
                }
            } catch (e: Exception) {
                if (!closed.get()) fail("connect ${serverHost}:$serverPort failed: ${e.message}")
            }
        }

        private fun readerLoop(socket: Socket) {
            val buf = ByteArray(16 * 1024)
            try {
                val inp = socket.getInputStream()
                while (!closed.get()) {
                    val n = inp.read(buf)
                    if (n < 0) {
                        sendFin()
                        break
                    }
                    if (n > 0) {
                        bytesDown.addAndGet(n.toLong())
                        var off = 0
                        while (off < n) {
                            val chunk = minOf(mss, n - off)
                            sendData(buf, off, chunk)
                            off += chunk
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) {
                    sendRstToClient()
                    finish()
                }
            }
        }

        private fun sendData(buf: ByteArray, off: Int, len: Int) {
            if (closed.get()) return
            // Backpressure: let the client drain before piling more bytes into the window.
            var waited = 0
            while (unackedBytes() > 512 * 1024 && waited < 5000 && !closed.get()) {
                Thread.sleep(10)
                waited += 10
            }
            val payload = buf.copyOfRange(off, off + len)
            val seq = seqOut
            seqOut = Ipv4Tcp.seqAdd(seqOut, len.toLong())
            val pkt = Ipv4Tcp.buildTcp(
                serverIp, clientIp, serverPort, clientPort,
                seq, ackIn, Ipv4Tcp.PSH or Ipv4Tcp.ACK, 65535, payload, len
            )
            write(pkt)
            bytesUp.addAndGet(len.toLong())
            unacked.addLast(Segment(seq, payload, Ipv4Tcp.PSH or Ipv4Tcp.ACK, System.currentTimeMillis()))
        }

        private fun unackedBytes(): Long {
            var total = 0L
            for (s in unacked) total += s.data.size
            return total
        }

        private fun sendAck() {
            val pkt = Ipv4Tcp.buildTcp(
                serverIp, clientIp, serverPort, clientPort,
                seqOut, ackIn, Ipv4Tcp.ACK, 65535
            )
            write(pkt)
        }

        private fun sendFin() {
            if (serverFin) return
            serverFin = true
            finSentAt = System.currentTimeMillis()
            val seq = seqOut
            seqOut = Ipv4Tcp.seqAdd(seqOut, 1L)
            val pkt = Ipv4Tcp.buildTcp(
                serverIp, clientIp, serverPort, clientPort,
                seq, ackIn, Ipv4Tcp.FIN or Ipv4Tcp.ACK, 65535
            )
            write(pkt)
            unacked.addLast(Segment(seq, ByteArray(0), Ipv4Tcp.FIN or Ipv4Tcp.ACK, System.currentTimeMillis()))
        }

        private fun sendRstToClient() {
            val pkt = Ipv4Tcp.buildTcp(
                serverIp, clientIp, serverPort, clientPort,
                seqOut, ackIn, Ipv4Tcp.RST or Ipv4Tcp.ACK, 0
            )
            write(pkt)
        }

        fun onClientPacket(tcp: Ipv4Tcp.TcpHeader, buf: ByteArray) {
            if (closed.get()) return

            if ((tcp.flags and Ipv4Tcp.RST) != 0) {
                finish()
                return
            }

            if ((tcp.flags and Ipv4Tcp.ACK) != 0) {
                processAck(tcp.ack)
            }

            if (tcp.payloadLength > 0) {
                val seq = tcp.seq
                val diff = Ipv4Tcp.seqDiff(seq, ackIn)
                if (diff == 0L) {
                    ackIn = Ipv4Tcp.seqAdd(ackIn, tcp.payloadLength.toLong())
                    bytesUp.addAndGet(tcp.payloadLength.toLong())
                    val data = buf.copyOfRange(tcp.payloadOffset, tcp.payloadOffset + tcp.payloadLength)
                    outQueue.offer(data)
                    sendAck()
                } else {
                    // Duplicate or out-of-order: re-advertise what we expect next.
                    sendAck()
                }
            } else if (tcp.payloadLength == 0 && (tcp.flags and (Ipv4Tcp.SYN or Ipv4Tcp.FIN)) == 0 &&
                (tcp.flags and Ipv4Tcp.ACK) != 0 && unacked.isEmpty()
            ) {
                // Pure ACK with nothing pending: drop it quietly (no keepalive storm).
                finalAckAt = System.currentTimeMillis()
            }

            if ((tcp.flags and Ipv4Tcp.FIN) != 0) {
                ackIn = Ipv4Tcp.seqAdd(ackIn, 1L)
                clientFin = true
                sendAck()
                outQueue.offer(poison)
                if (serverFin) finish()
            }
        }

        private fun processAck(ackNum: Long) {
            if (unacked.isEmpty()) return
            var acked = false
            while (unacked.isNotEmpty()) {
                val head = unacked.first()
                val segEnd = Ipv4Tcp.seqAdd(head.seq, head.data.size.toLong() + if ((head.flags and Ipv4Tcp.FIN) != 0) 1L else 0L)
                val diff = Ipv4Tcp.seqDiff(ackNum, segEnd)
                if (diff >= 0) {
                    unacked.removeFirst()
                    acked = true
                    if ((head.flags and Ipv4Tcp.FIN) != 0) {
                        // Client acknowledged our FIN.
                        if (clientFin) finish()
                    }
                } else break
            }
            if (acked) {
                rto = 400L
            }
        }

        /** Returns true when the connection should be dropped from the table. */
        fun onTick(now: Long): Boolean {
            if (closed.get()) return true
            if (unacked.isNotEmpty()) {
                val head = unacked.first()
                if (now - head.lastSent > rto) {
                    val pkt = Ipv4Tcp.buildTcp(
                        serverIp, clientIp, serverPort, clientPort,
                        head.seq, ackIn, head.flags, 65535,
                        head.data.takeIf { it.isNotEmpty() }, head.data.size
                    )
                    write(pkt)
                    head.lastSent = now
                    rto = (rto * 2).coerceAtMost(4000)
                }
            }
            if (finSentAt > 0 && now - finSentAt > 15_000) {
                finish()
                return true
            }
            if (established && outQueue.isEmpty() && unacked.isEmpty() && now - finalAckAt > 120_000 && finalAckAt > 0) {
                finish()
                return true
            }
            return false
        }

        private fun fail(reason: String) {
            log(reason)
            sendRstToClient()
            finish()
        }

        fun close() {
            closed.set(true)
            runCatching { peerSocket?.close() }
            outQueue.clear()
        }

        private fun finish() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { peerSocket?.close() }
            connections.remove(key)
        }
    }
}
