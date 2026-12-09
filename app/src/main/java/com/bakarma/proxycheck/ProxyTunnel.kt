package com.bakarma.proxycheck

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Opens a raw TCP tunnel to host:port THROUGH the given proxy
 * (SOCKS5 / SOCKS4a / HTTP CONNECT). Caller wraps it with TLS if needed.
 * Throws on failure.
 */
object ProxyTunnel {

    fun openTunnel(entry: ProxyEntry, host: String, port: Int, timeoutMs: Int = 10_000): Socket {
        val s = Socket()
        s.connect(InetSocketAddress(entry.host, entry.port), timeoutMs)
        s.soTimeout = timeoutMs
        val ok = when (entry.type) {
            ProxyType.SOCKS5 -> socks5(s, entry, host, port)
            ProxyType.SOCKS4 -> socks4(s, entry, host, port)
            ProxyType.HTTP, ProxyType.UNKNOWN -> httpConnect(s, entry, host, port)
        }
        if (!ok) {
            try { s.close() } catch (_: Exception) {}
            throw IllegalStateException("proxy refused CONNECT to $host:$port")
        }
        return s
    }

    private fun socks5(s: Socket, entry: ProxyEntry, host: String, port: Int): Boolean {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val hasAuth = !entry.username.isNullOrEmpty()
        if (hasAuth) out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        else out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val g = ByteArray(2); readFully(inp, g)
        if (g[0] != 0x05.toByte()) return false
        if (g[1] == 0x02.toByte()) {
            val u = entry.username?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
            val p = entry.password?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
            val msg = ByteArray(3 + u.size + p.size)
            msg[0] = 0x01; msg[1] = u.size.toByte()
            u.copyInto(msg, 2); msg[2 + u.size] = p.size.toByte(); p.copyInto(msg, 3 + u.size)
            out.write(msg); out.flush()
            val a = ByteArray(2); readFully(inp, a)
            if (a[1] != 0x00.toByte()) return false
        } else if (g[1] != 0x00.toByte()) return false

        val isIp = host.matches(Regex("[0-9a-fA-F.:]+")) && host.contains('.') || host.contains(':')
        val req: ByteArray = if (isIp && !host.contains(':')) {
            val ip = java.net.InetAddress.getByName(host).address
            val r = ByteArray(4 + 4 + 2)
            r[0] = 0x05; r[1] = 0x01; r[2] = 0x00; r[3] = 0x01
            ip.copyInto(r, 4)
            r[8] = (port shr 8).toByte(); r[9] = (port and 0xFF).toByte()
            r
        } else {
            val hb = host.toByteArray(Charsets.US_ASCII)
            val r = ByteArray(4 + 1 + hb.size + 2)
            r[0] = 0x05; r[1] = 0x01; r[2] = 0x00; r[3] = 0x03
            r[4] = hb.size.toByte(); hb.copyInto(r, 5)
            r[5 + hb.size] = (port shr 8).toByte(); r[6 + hb.size] = (port and 0xFF).toByte()
            r
        }
        out.write(req); out.flush()
        val head = ByteArray(4); readFully(inp, head)
        if (head[1] != 0x00.toByte()) return false
        when (head[3]) {
            0x01.toByte() -> readFully(inp, ByteArray(6))
            0x04.toByte() -> readFully(inp, ByteArray(18))
            0x03.toByte() -> {
                val l = inp.read(); if (l < 0) return false
                readFully(inp, ByteArray(l + 2))
            }
        }
        return true
    }

    private fun socks4(s: Socket, entry: ProxyEntry, host: String, port: Int): Boolean {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val isIpv4 = host.matches(Regex("[0-9.]+"))
        val req = mutableListOf<Byte>()
        req += 0x04.toByte(); req += 0x01.toByte()
        req += ((port shr 8) and 0xFF).toByte(); req += (port and 0xFF).toByte()
        if (isIpv4) java.net.InetAddress.getByName(host).address.forEach { req += it }
        else { req += 0.toByte(); req += 0.toByte(); req += 0.toByte(); req += 1.toByte() }
        (entry.username ?: "").forEach { req += it.code.toByte() }
        req += 0.toByte()
        if (!isIpv4) { host.forEach { req += it.code.toByte() }; req += 0.toByte() }
        out.write(ByteArray(req.size) { req[it] }); out.flush()
        val resp = ByteArray(8); readFully(inp, resp)
        return resp[1] == 0x5A.toByte()
    }

    private fun httpConnect(s: Socket, entry: ProxyEntry, host: String, port: Int): Boolean {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val auth = if (!entry.username.isNullOrEmpty()) {
            val raw = "${entry.username}:${entry.password ?: ""}"
            "Proxy-Authorization: Basic " + android.util.Base64.encodeToString(
                raw.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP
            ) + "\r\n"
        } else ""
        val req = "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n$auth" +
            "Proxy-Connection: Keep-Alive\r\n\r\n"
        out.write(req.toByteArray(Charsets.US_ASCII)); out.flush()
        val line = readLine(inp) ?: return false
        return line.contains(" 200")
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) break
        }
        // drain remaining headers
        var prevEmpty = false
        val lb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) break
            if (c == '\n'.code) {
                if (lb.isEmpty() && prevEmpty) break
                prevEmpty = lb.isEmpty()
                lb.setLength(0)
            } else if (c != '\r'.code) lb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun readFully(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw IllegalStateException("closed")
            off += n
        }
    }
}
