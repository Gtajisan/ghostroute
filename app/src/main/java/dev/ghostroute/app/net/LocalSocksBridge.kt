package dev.ghostroute.app.net

import dev.ghostroute.app.core.ExitNode
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback SOCKS5 endpoint used by the WebView proxy override.
 *
 * WebView's ProxyController cannot carry proxy credentials, so the container talks to this
 * local no-auth endpoint and the bridge opens authenticated connections to the real exit.
 * The bridge resolves the exit on every connection, meaning a rotation applies to the very
 * next request without restarting the container.
 */
class LocalSocksBridge(
    private val nodeProvider: () -> ExitNode?,
    private val protect: (Socket) -> Unit,
    private val log: (String) -> Unit
) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)

    @Volatile var port: Int = 0
        private set

    val isRunning: Boolean get() = running.get()

    fun start(): Int {
        stop()
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        server = ss
        port = ss.localPort
        running.set(true)
        Thread({ acceptLoop(ss) }, "ghost-socks-accept").apply { isDaemon = true }.start()
        return port
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        port = 0
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val client = try {
                ss.accept()
            } catch (e: Exception) {
                break
            }
            pool.execute { handle(client) }
        }
    }

    private fun handle(client: Socket) {
        try {
            client.tcpNoDelay = true
            val inp = DataInputStream(client.getInputStream())
            val out = client.getOutputStream()

            // greeting
            val ver = inp.readUnsignedByte()
            if (ver != 5) return
            val nmethods = inp.readUnsignedByte()
            val methods = ByteArray(nmethods)
            inp.readFully(methods)
            out.write(byteArrayOf(5, 0)) // no auth on loopback
            out.flush()

            // request
            val rver = inp.readUnsignedByte()
            if (rver != 5) return
            val cmd = inp.readUnsignedByte()
            inp.readUnsignedByte()
            val atyp = inp.readUnsignedByte()
            val host = when (atyp) {
                1 -> {
                    val b = ByteArray(4)
                    inp.readFully(b)
                    b.joinToString(".") { (it.toInt() and 0xFF).toString() }
                }
                3 -> {
                    val len = inp.readUnsignedByte()
                    val b = ByteArray(len)
                    inp.readFully(b)
                    String(b, Charsets.UTF_8)
                }
                4 -> {
                    val b = ByteArray(16)
                    inp.readFully(b)
                    // The tunnel is IPv4 only; let the exit resolve IPv6-literal hosts.
                    InetAddress.getByAddress(b).hostAddress ?: ""
                }
                else -> return
            }
            val port = inp.readUnsignedShort()

            if (cmd != 1) {
                out.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                return
            }
            val node = nodeProvider()
            if (node == null) {
                log("bridge: no exit configured")
                out.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
                out.flush()
                return
            }

            val upstream = try {
                ProxyTunnel.open(node, host, port, 20_000, protect)
            } catch (e: Exception) {
                log("bridge: exit refused $host:$port (${e.message})")
                out.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                out.flush()
                client.close()
                return
            }

            out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()

            val t1 = Thread({ pump(client, upstream) }, "ghost-pipe-c2u").apply { isDaemon = true }
            val t2 = Thread({ pump(upstream, client) }, "ghost-pipe-u2c").apply { isDaemon = true }
            t1.start()
            t2.start()
        } catch (e: Exception) {
            runCatching { client.close() }
        }
    }

    private fun pump(from: Socket, to: Socket) {
        try {
            val inp: InputStream = from.getInputStream()
            val out: OutputStream = to.getOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                out.flush()
            }
            runCatching { to.shutdownOutput() }
        } catch (e: Exception) {
            runCatching { from.close() }
            runCatching { to.close() }
        }
    }
}
