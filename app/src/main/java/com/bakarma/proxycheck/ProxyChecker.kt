package com.bakarma.proxycheck

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.system.measureTimeMillis

/**
 * Checks a proxy by really using it: asks the proxy to fetch
 * http://ip-api.com/json/ and reads back the exit IP + geolocation.
 * A proxy that only opens the port but stalls is reported DEAD.
 *
 * No third-party HTTP library: plain sockets, so HTTP / SOCKS4 / SOCKS5
 * (with optional username/password) are all handled the same way.
 */
object ProxyChecker {

    private const val CHECK_HOST = "ip-api.com"
    private const val CHECK_PORT = 80
    private const val CHECK_PATH =
        "/json/?fields=status,message,country,countryCode,regionName,city,isp,as,query"

    data class Result(
        val live: Boolean,
        val latencyMs: Long = -1,
        val detectedType: ProxyType? = null,
        val exitIp: String? = null,
        val country: String? = null,
        val countryCode: String? = null,
        val city: String? = null,
        val isp: String? = null,
        val asn: String? = null,
        val error: String? = null
    )

    fun check(entry: ProxyEntry, timeoutMs: Int = 10_000): Result {
        // UNKNOWN type: try SOCKS5 first (most common in free lists), then HTTP, then SOCKS4.
        val candidates = if (entry.type == ProxyType.UNKNOWN)
            listOf(ProxyType.SOCKS5, ProxyType.HTTP, ProxyType.SOCKS4)
        else listOf(entry.type)

        var lastError: String? = null
        for (type in candidates) {
            val r = try {
                when (type) {
                    ProxyType.SOCKS5 -> checkSocks5(entry, timeoutMs)
                    ProxyType.SOCKS4 -> checkSocks4(entry, timeoutMs)
                    ProxyType.HTTP -> checkHttp(entry, timeoutMs)
                    ProxyType.UNKNOWN -> Result(false, error = "unknown type")
                }
            } catch (e: Exception) {
                Result(false, error = e.message ?: e.javaClass.simpleName)
            }
            if (r.live) return r.copy(detectedType = type)
            lastError = r.error
        }
        return Result(false, error = lastError ?: "no response")
    }

    // ---------- shared: read the ip-api JSON over an already-tunneled socket ----------

    private fun fetchGeo(socket: Socket, timeoutMs: Int): Result {
        socket.soTimeout = timeoutMs
        val req = "GET $CHECK_PATH HTTP/1.1\r\nHost: $CHECK_HOST\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val sb = StringBuilder()
        var line: String?
        var inBody = false
        while (reader.readLine().also { line = it } != null) {
            if (!inBody) {
                if (line!!.isEmpty()) inBody = true
                continue
            }
            sb.append(line)
            if (sb.length > 8192) break
        }
        if (sb.isEmpty()) return Result(false, error = "empty response")
        val json = JSONObject(sb.toString())
        if (json.optString("status") != "success") {
            return Result(false, error = json.optString("message", "geo lookup failed"))
        }
        return Result(
            live = true,
            exitIp = json.optString("query").ifEmpty { null },
            country = json.optString("country").ifEmpty { null },
            countryCode = json.optString("countryCode").ifEmpty { null },
            city = json.optString("city").ifEmpty { null },
            isp = json.optString("isp").ifEmpty { null },
            asn = json.optString("as").ifEmpty { null }
        )
    }

    private fun openTcp(entry: ProxyEntry, timeoutMs: Int): Socket {
        val s = Socket()
        s.connect(InetSocketAddress(entry.host, entry.port), timeoutMs)
        return s
    }

    // ---------- HTTP proxy: absolute-URI GET ----------

    private fun checkHttp(entry: ProxyEntry, timeoutMs: Int): Result {
        var latency = -1L
        openTcp(entry, timeoutMs).use { socket ->
            socket.soTimeout = timeoutMs
            val auth = basicAuth(entry)
            val req = buildString {
                append("GET http://$CHECK_HOST$CHECK_PATH HTTP/1.1\r\n")
                append("Host: $CHECK_HOST\r\n")
                if (auth != null) append("Proxy-Authorization: Basic $auth\r\n")
                append("Connection: close\r\n\r\n")
            }
            val result: Result
            val elapsed = measureTimeMillis {
                socket.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
            }
            // latency is measured on the geo fetch below; use full round trip instead
            val r = fetchGeoOverWritten(socket, timeoutMs)
            latency = elapsed + r.latencyMs
            result = r
            return result.copy(latencyMs = if (result.live) latency else -1)
        }
    }

    // fetchGeo variant where the request line differs; here the request was already
    // written by checkHttp, so only the body is read.
    private fun fetchGeoOverWritten(socket: Socket, timeoutMs: Int): Result {
        var body: Result
        val elapsed = measureTimeMillis {
            body = readGeoBody(socket, timeoutMs)
        }
        return body.copy(latencyMs = elapsed)
    }

    private fun readGeoBody(socket: Socket, timeoutMs: Int): Result {
        socket.soTimeout = timeoutMs
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val header = reader.readLine() ?: return Result(false, error = "no HTTP response")
        if (!header.contains(" 200")) return Result(false, error = "HTTP ${header.trim()}")
        val sb = StringBuilder()
        var line: String?
        var inBody = false
        while (reader.readLine().also { line = it } != null) {
            if (!inBody) {
                if (line!!.isEmpty()) inBody = true
                continue
            }
            sb.append(line)
            if (sb.length > 8192) break
        }
        if (sb.isEmpty()) return Result(false, error = "empty response")
        val json = JSONObject(sb.toString())
        if (json.optString("status") != "success") {
            return Result(false, error = json.optString("message", "geo lookup failed"))
        }
        return Result(
            live = true,
            exitIp = json.optString("query").ifEmpty { null },
            country = json.optString("country").ifEmpty { null },
            countryCode = json.optString("countryCode").ifEmpty { null },
            city = json.optString("city").ifEmpty { null },
            isp = json.optString("isp").ifEmpty { null },
            asn = json.optString("as").ifEmpty { null }
        )
    }

    private fun basicAuth(entry: ProxyEntry): String? {
        val u = entry.username ?: return null
        val raw = "$u:${entry.password ?: ""}"
        return android.util.Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
    }

    // ---------- SOCKS5 ----------

    private fun checkSocks5(entry: ProxyEntry, timeoutMs: Int): Result {
        openTcp(entry, timeoutMs).use { socket ->
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream()
            val inp = socket.getInputStream()
            val hasAuth = !entry.username.isNullOrEmpty()
            // greeting
            if (hasAuth) out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            else out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val g = ByteArray(2)
            readFully(inp, g)
            if (g[0] != 0x05.toByte()) return Result(false, error = "not SOCKS5")
            when (g[1]) {
                0x02.toByte() -> {
                    val u = entry.username?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
                    val p = entry.password?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
                    val msg = ByteArray(3 + u.size + p.size)
                    msg[0] = 0x01; msg[1] = u.size.toByte()
                    u.copyInto(msg, 2); msg[2 + u.size] = p.size.toByte()
                    p.copyInto(msg, 3 + u.size)
                    out.write(msg); out.flush()
                    val a = ByteArray(2); readFully(inp, a)
                    if (a[1] != 0x00.toByte()) return Result(false, error = "SOCKS5 auth rejected")
                }
                0x00.toByte() -> Unit
                else -> return Result(false, error = "SOCKS5 method 0x${(g[1].toInt() and 0xFF).toString(16)}")
            }
            // CONNECT to ip-api.com:80 by domain name
            val hostBytes = CHECK_HOST.toByteArray(Charsets.US_ASCII)
            val req = ByteArray(4 + 1 + hostBytes.size + 2)
            req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x03
            req[4] = hostBytes.size.toByte()
            hostBytes.copyInto(req, 5)
            req[5 + hostBytes.size] = (CHECK_PORT shr 8).toByte()
            req[6 + hostBytes.size] = (CHECK_PORT and 0xFF).toByte()
            var result: Result
            val elapsed = measureTimeMillis {
                out.write(req); out.flush()
                val head = ByteArray(4); readFully(inp, head)
                if (head[1] != 0x00.toByte())
                    throw IllegalStateException("SOCKS5 connect failed code ${head[1]}")
                skipSocksAddress(inp, head[3])
                result = fetchGeo(socket, timeoutMs)
            }
            return result.copy(latencyMs = if (result.live) elapsed else -1)
        }
    }

    private fun skipSocksAddress(inp: java.io.InputStream, atyp: Byte) {
        when (atyp) {
            0x01.toByte() -> readFully(inp, ByteArray(4 + 2))
            0x04.toByte() -> readFully(inp, ByteArray(16 + 2))
            0x03.toByte() -> {
                val len = inp.read()
                if (len < 0) throw IllegalStateException("SOCKS5 short reply")
                readFully(inp, ByteArray(len + 2))
            }
            else -> throw IllegalStateException("SOCKS5 bad atyp $atyp")
        }
    }

    // ---------- SOCKS4 / 4a ----------

    private fun checkSocks4(entry: ProxyEntry, timeoutMs: Int): Result {
        openTcp(entry, timeoutMs).use { socket ->
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream()
            val inp = socket.getInputStream()
            // SOCKS4a: 0.0.0.1 + domain after userid, so no local DNS is needed.
            val req = mutableListOf<Byte>()
            req += 0x04.toByte(); req += 0x01.toByte() // VN=4, CD=CONNECT
            req += ((CHECK_PORT shr 8) and 0xFF).toByte(); req += (CHECK_PORT and 0xFF).toByte()
            req += 0.toByte(); req += 0.toByte(); req += 0.toByte(); req += 1.toByte() // 0.0.0.1 => SOCKS4a
            (entry.username ?: "").forEach { req += it.code.toByte() }
            req += 0.toByte()
            CHECK_HOST.forEach { req += it.code.toByte() }
            req += 0.toByte()
            var result: Result
            val elapsed = measureTimeMillis {
                out.write(req.toByteArray()); out.flush()
                val resp = ByteArray(8); readFully(inp, resp)
                if (resp[1] != 0x5A.toByte())
                    throw IllegalStateException("SOCKS4 rejected code ${resp[1]}")
                result = fetchGeo(socket, timeoutMs)
            }
            return result.copy(latencyMs = if (result.live) elapsed else -1)
        }
    }

    private fun MutableList<Byte>.toByteArray(): ByteArray {
        val b = ByteArray(size)
        for (i in indices) b[i] = this[i]
        return b
    }

    private fun readFully(inp: java.io.InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw IllegalStateException("connection closed")
            off += n
        }
    }
}
