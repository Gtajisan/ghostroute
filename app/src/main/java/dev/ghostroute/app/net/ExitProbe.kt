package dev.ghostroute.app.net

import dev.ghostroute.app.core.ExitNode
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket

data class ProbeResult(
    val ok: Boolean,
    val exitIp: String = "",
    val country: String = "",
    val countryCode: String = "",
    val latencyMs: Int = -1,
    val error: String = ""
)

/** Checks what the outside world sees when traffic leaves through a node. */
object ExitProbe {

    private val endpoints = listOf(
        "ip-api.com" to "/json/?fields=status,country,countryCode,query",
        "ipinfo.io" to "/json"
    )

    fun probe(node: ExitNode, protect: ((Socket) -> Unit)? = null, timeoutMs: Int = 12_000): ProbeResult {
        var lastError = ""
        for ((host, path) in endpoints) {
            try {
                val started = System.currentTimeMillis()
                ProxyTunnel.open(node, host, 80, timeoutMs, protect).use { socket ->
                    val req = "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: GhostRoute/1.0\r\n" +
                        "Accept: application/json\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(req.toByteArray())
                    socket.getOutputStream().flush()

                    val body = readHttpBody(BufferedInputStream(socket.getInputStream()))
                    val json = JSONObject(body)
                    val ip = json.optString("query").ifBlank { json.optString("ip") }
                    if (ip.isBlank()) throw java.io.IOException("no ip in response")
                    val country = json.optString("country")
                    val cc = json.optString("countryCode")
                    return ProbeResult(
                        ok = true,
                        exitIp = ip,
                        country = country,
                        countryCode = cc,
                        latencyMs = (System.currentTimeMillis() - started).toInt()
                    )
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        return ProbeResult(ok = false, error = lastError)
    }

    /** Very small HTTP/1.x client helper: handles Content-Length and chunked bodies. */
    fun readHttpBody(input: BufferedInputStream): String {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (state < 4) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                else -> 0
            }
        }
        val headers = headerBuf.toString("ISO-8859-1")
        val head = headers.split("\r\n\r\n").firstOrNull() ?: ""
        val lines = head.split("\r\n")
        val status = lines.firstOrNull() ?: ""
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (code == 429) throw java.io.IOException("rate limited (429)")
        if (code >= 400) throw java.io.IOException("http $code")

        val contentLength = lines.drop(1)
            .firstOrNull { it.lowercase().startsWith("content-length:") }
            ?.substringAfter(":")
            ?.trim()
            ?.toIntOrNull()
        val chunked = lines.drop(1).any { it.lowercase().startsWith("transfer-encoding:") && it.lowercase().contains("chunked") }

        return when {
            chunked -> readChunked(input)
            contentLength != null -> {
                val buf = ByteArray(contentLength.coerceAtMost(1 shl 20))
                var readTotal = 0
                while (readTotal < buf.size) {
                    val r = input.read(buf, readTotal, buf.size - readTotal)
                    if (r == -1) break
                    readTotal += r
                }
                String(buf, 0, readTotal, Charsets.UTF_8)
            }
            else -> {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val r = input.read(buf)
                    if (r == -1) break
                    out.write(buf, 0, r)
                    if (out.size() > (1 shl 20)) break
                }
                out.toString("UTF-8")
            }
        }
    }

    private fun readChunked(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) break
            val buf = ByteArray(size)
            var got = 0
            while (got < size) {
                val r = input.read(buf, got, size - got)
                if (r == -1) break
                got += r
            }
            out.write(buf, 0, got)
            readLine(input)
        }
        return out.toString("UTF-8")
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }
}
