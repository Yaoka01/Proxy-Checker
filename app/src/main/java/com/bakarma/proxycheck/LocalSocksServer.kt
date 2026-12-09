package com.bakarma.proxycheck

import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local SOCKS5 server on 127.0.0.1 used by the connect feature.
 *
 * hev-socks5-tunnel forwards the phone's TUN traffic into this server
 * (loopback never loops into the VPN). This server then dials the real
 * upstream proxy with sockets protected by VpnService.protect(), and
 * translates protocols when needed:
 *   local SOCKS5  ->  upstream SOCKS5 / SOCKS4a / HTTP CONNECT
 *
 * TCP (CONNECT) only. DNS is handled by hev's mapped-DNS, which resolves
 * names through the upstream over TCP, so domain names arrive here intact.
 */
class LocalSocksServer(
    private val upstream: ProxyEntry,
    private val protectSocket: (Socket) -> Boolean,
    private val protectDatagram: (DatagramSocket) -> Boolean = { true },
    val listenPort: Int = 18080
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "local-socks").apply { isDaemon = true }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = ServerSocket(listenPort, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        pool.execute {
            while (running.get()) {
                try {
                    val client = ss.accept()
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 60_000
            val cin = client.getInputStream()
            val cout = client.getOutputStream()
            // SOCKS5 greeting (accept no-auth from the local tunnel only)
            val ver = cin.read()
            if (ver != 0x05) { client.close(); return }
            val nMethods = cin.read()
            if (nMethods < 0) { client.close(); return }
            val methods = ByteArray(nMethods); readFully(cin, methods)
            cout.write(byteArrayOf(0x05, 0x00)); cout.flush()

            val head = ByteArray(4); readFully(cin, head)
            if (head[0] != 0x05.toByte()) { client.close(); return }
            val cmd = head[1]
            if (cmd != 0x01.toByte()) { // only CONNECT
                cout.write(byteArrayOf(0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0)); cout.flush()
                client.close(); return
            }
            val (host, port) = readAddress(cin, head[3])
            val remote = dialUpstream(host, port)
            if (remote == null) {
                cout.write(byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0)); cout.flush()
                client.close(); return
            }
            cout.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0)); cout.flush()
            relay(client, remote)
        } catch (_: Exception) {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun readAddress(inp: InputStream, atyp: Byte): Pair<String, Int> {
        return when (atyp) {
            0x01.toByte() -> {
                val b = ByteArray(4); readFully(inp, b)
                val p = ByteArray(2); readFully(inp, p)
                InetAddress.getByAddress(b).hostAddress!! to
                    (((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF))
            }
            0x03.toByte() -> {
                val len = inp.read()
                if (len !in 1..255) throw IllegalArgumentException("bad domain length")
                val b = ByteArray(len); readFully(inp, b)
                val p = ByteArray(2); readFully(inp, p)
                String(b, Charsets.US_ASCII) to
                    (((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF))
            }
            0x04.toByte() -> {
                val b = ByteArray(16); readFully(inp, b)
                val p = ByteArray(2); readFully(inp, p)
                InetAddress.getByAddress(b).hostAddress!! to
                    (((p[0].toInt() and 0xFF) shl 8) or (p[1].toInt() and 0xFF))
            }
            else -> throw IllegalArgumentException("bad atyp $atyp")
        }
    }

    /** Open a protected socket to the upstream proxy and CONNECT to host:port through it. */
    private fun dialUpstream(host: String, port: Int): Socket? {
        val s = Socket()
        if (!protectSocket(s)) { s.close(); return null }
        s.connect(java.net.InetSocketAddress(upstream.host, upstream.port), 15_000)
        s.soTimeout = 60_000
        val ok = when (upstream.type) {
            ProxyType.SOCKS5 -> socks5Connect(s, host, port)
            ProxyType.SOCKS4 -> socks4Connect(s, host, port)
            ProxyType.HTTP -> httpConnect(s, host, port)
            ProxyType.UNKNOWN -> socks5Connect(s, host, port)
        }
        if (!ok) { try { s.close() } catch (_: Exception) {}; return null }
        s.soTimeout = 0
        return s
    }

    private fun socks5Connect(s: Socket, host: String, port: Int): Boolean {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val hasAuth = !upstream.username.isNullOrEmpty()
        if (hasAuth) out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
        else out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val g = ByteArray(2); readFully(inp, g)
        if (g[0] != 0x05.toByte()) return false
        if (g[1] == 0x02.toByte()) {
            val u = upstream.username?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
            val p = upstream.password?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
            val msg = ByteArray(3 + u.size + p.size)
            msg[0] = 0x01; msg[1] = u.size.toByte()
            u.copyInto(msg, 2); msg[2 + u.size] = p.size.toByte(); p.copyInto(msg, 3 + u.size)
            out.write(msg); out.flush()
            val a = ByteArray(2); readFully(inp, a)
            if (a[1] != 0x00.toByte()) return false
        } else if (g[1] != 0x00.toByte()) return false

        val isIp = host.matches(Regex("[0-9.]+"))
        val req: ByteArray = if (isIp) {
            val ip = InetAddress.getByName(host).address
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
        // skip bound address
        when (head[3]) {
            0x01.toByte() -> readFully(inp, ByteArray(6))
            0x04.toByte() -> readFully(inp, ByteArray(18))
            0x03.toByte() -> { val l = inp.read(); if (l < 0) return false; readFully(inp, ByteArray(l + 2)) }
        }
        return true
    }

    private fun socks4Connect(s: Socket, host: String, port: Int): Boolean {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val isIpv4 = host.matches(Regex("[0-9.]+"))
        val req = mutableListOf<Byte>()
        req += 0x04.toByte(); req += 0x01.toByte()
        req += ((port shr 8) and 0xFF).toByte(); req += (port and 0xFF).toByte()
        if (isIpv4) {
            InetAddress.getByName(host).address.forEach { req += it }
        } else {
            req += 0.toByte(); req += 0.toByte(); req += 0.toByte(); req += 1.toByte() // SOCKS4a
        }
        (upstream.username ?: "").forEach { req += it.code.toByte() }
        req += 0.toByte()
        if (!isIpv4) { host.forEach { req += it.code.toByte() }; req += 0.toByte() }
        val arr = ByteArray(req.size) { req[it] }
        out.write(arr); out.flush()
        val resp = ByteArray(8); readFully(inp, resp)
        return resp[1] == 0x5A.toByte()
    }

    private fun httpConnect(s: Socket, host: String, port: Int): Boolean {
        val out = s.getOutputStream(); val inp = s.getInputStream()
        val auth = if (!upstream.username.isNullOrEmpty()) {
            val raw = "${upstream.username}:${upstream.password ?: ""}"
            "Proxy-Authorization: Basic " + android.util.Base64.encodeToString(
                raw.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP
            ) + "\r\n"
        } else ""
        val req = "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n$auth" +
            "Proxy-Connection: Keep-Alive\r\n\r\n"
        out.write(req.toByteArray(Charsets.US_ASCII)); out.flush()
        // read status line + headers
        val sb = StringBuilder()
        var prev = -1; var cur: Int
        var statusOk = false
        var firstLine = true
        val lineBuf = StringBuilder()
        while (true) {
            cur = inp.read()
            if (cur < 0) return false
            if (prev == '\r'.code && cur == '\n'.code) {
                val line = lineBuf.toString(); lineBuf.setLength(0)
                if (firstLine) { statusOk = line.contains(" 200"); firstLine = false }
                else if (line.isEmpty()) break
            } else if (cur != '\r'.code) {
                if (cur != '\n'.code) lineBuf.append(cur.toChar())
            }
            prev = cur
            sb.append(cur.toChar())
            if (sb.length > 16384) return false
        }
        return statusOk
    }

    private fun relay(a: Socket, b: Socket) {
        val t1 = Thread { pump(a.getInputStream(), b.getOutputStream(), a, b) }
        val t2 = Thread { pump(b.getInputStream(), a.getOutputStream(), a, b) }
        t1.isDaemon = true; t2.isDaemon = true
        t1.start(); t2.start()
        try { t1.join() } catch (_: Exception) {}
        try { a.close() } catch (_: Exception) {}
        try { b.close() } catch (_: Exception) {}
    }

    private fun pump(inp: InputStream, out: OutputStream, a: Socket, b: Socket) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                out.write(buf, 0, n); out.flush()
            }
        } catch (_: Exception) {
        } finally {
            try { a.close() } catch (_: Exception) {}
            try { b.close() } catch (_: Exception) {}
        }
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
