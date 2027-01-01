package dev.ghostroute.app.net

import dev.ghostroute.app.core.ExitNode
import dev.ghostroute.app.core.ProtocolKind
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class ProxyException(message: String) : IOException(message)

/**
 * A tunnel abstraction: opens a TCP stream to an arbitrary target through an exit node.
 * DNS for the target is resolved by the exit (domain is sent as-is), so the local resolver
 * never sees visited hostnames.
 */
object ProxyTunnel {

    fun open(
        node: ExitNode,
        targetHost: String,
        targetPort: Int,
        timeoutMs: Int = 15_000,
        protect: ((Socket) -> Unit)? = null
    ): Socket {
        val raw = Socket()
        protect?.invoke(raw)
        raw.tcpNoDelay = true
        raw.soTimeout = timeoutMs
        raw.connect(InetSocketAddress(node.host, node.port), timeoutMs)

        val socket: Socket = if (node.tlsToProxy) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(raw, node.host, node.port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            ssl
        } else raw

        try {
            when (node.protocol) {
                ProtocolKind.SOCKS5 -> socks5Handshake(socket, node, targetHost, targetPort)
                ProtocolKind.HTTP_CONNECT -> httpConnectHandshake(socket, node, targetHost, targetPort)
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw if (e is ProxyException) e else ProxyException("exit handshake failed: ${e.message}")
        }
        return socket
    }

    // ---------------------------------------------------------------- SOCKS5

    private fun socks5Handshake(socket: Socket, node: ExitNode, host: String, port: Int) {
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        val hasAuth = node.username.isNotEmpty()

        // greeting
        if (hasAuth) {
            out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        } else {
            out.write(byteArrayOf(0x05, 0x01, 0x00))
        }
        out.flush()
        val ver = input.readUnsignedByte()
        if (ver != 0x05) throw ProxyException("not a SOCKS5 exit")
        val method = input.readUnsignedByte()
        when (method) {
            0x00 -> Unit
            0x02 -> {
                if (!hasAuth) throw ProxyException("exit requires username/password")
                val user = node.username.toByteArray(Charsets.UTF_8)
                val pass = node.password.toByteArray(Charsets.UTF_8)
                if (user.size > 255 || pass.size > 255) throw ProxyException("credentials too long")
                val buf = ByteArrayOutputStream()
                buf.write(0x01)
                buf.write(user.size)
                buf.write(user)
                buf.write(pass.size)
                buf.write(pass)
                out.write(buf.toByteArray())
                out.flush()
                input.readUnsignedByte()
                val status = input.readUnsignedByte()
                if (status != 0x00) throw ProxyException("SOCKS5 auth rejected")
            }
            0xFF -> throw ProxyException("exit rejected all auth methods")
            else -> throw ProxyException("unsupported SOCKS5 auth method $method")
        }

        // CONNECT with domain name (remote DNS)
        val hostBytes = host.toByteArray(Charsets.UTF_8)
        val req = ByteArrayOutputStream()
        req.write(0x05)
        req.write(0x01)
        req.write(0x00)
        req.write(0x03)
        req.write(hostBytes.size)
        req.write(hostBytes)
        req.write((port shr 8) and 0xFF)
        req.write(port and 0xFF)
        out.write(req.toByteArray())
        out.flush()

        val rver = input.readUnsignedByte()
        val rep = input.readUnsignedByte()
        input.readUnsignedByte() // rsv
        val atyp = input.readUnsignedByte()
        if (rver != 0x05) throw ProxyException("bad SOCKS5 reply version")
        if (rep != 0x00) throw ProxyException("SOCKS5 CONNECT refused (code $rep)")
        when (atyp) {
            0x01 -> skipFully(input, 4)
            0x03 -> skipFully(input, input.readUnsignedByte())
            0x04 -> skipFully(input, 16)
            else -> throw ProxyException("bad SOCKS5 address type $atyp")
        }
        skipFully(input, 2) // bound port
    }

    private fun skipFully(input: InputStream, n: Int) {
        var left = n
        while (left > 0) {
            val skipped = input.skip(left.toLong())
            if (skipped <= 0) {
                if (input.read() == -1) throw ProxyException("unexpected EOF from exit")
                left -= 1
            } else left -= skipped.toInt()
        }
    }

    // ---------------------------------------------------------- HTTP CONNECT

    private fun httpConnectHandshake(socket: Socket, node: ExitNode, host: String, port: Int) {
        val out: OutputStream = socket.getOutputStream()
        val sb = StringBuilder()
        sb.append("CONNECT ").append(host).append(':').append(port).append(" HTTP/1.1\r\n")
        sb.append("Host: ").append(host).append(':').append(port).append("\r\n")
        sb.append("Proxy-Connection: keep-alive\r\n")
        if (node.username.isNotEmpty()) {
            val token = android.util.Base64.encodeToString(
                "${node.username}:${node.password}".toByteArray(Charsets.UTF_8),
                android.util.Base64.NO_WRAP
            )
            sb.append("Proxy-Authorization: Basic ").append(token).append("\r\n")
        }
        sb.append("User-Agent: curl/8.6.0\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        out.flush()

        val input = socket.getInputStream()
        val header = ByteArrayOutputStream()
        var last4 = 0
        var total = 0
        while (total < 16 * 1024) {
            val b = input.read()
            if (b == -1) throw ProxyException("exit closed during CONNECT")
            header.write(b)
            total++
            last4 = ((last4 shl 8) or b) and 0xFFFFFFFF.toInt()
            if (last4 == 0x0D0A0D0A) break
        }
        val text = header.toString("ISO-8859-1")
        val statusLine = text.lineSequence().firstOrNull() ?: ""
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw ProxyException("malformed proxy reply")
        if (code !in 200..299) throw ProxyException("HTTP CONNECT refused ($code)")
    }
}
