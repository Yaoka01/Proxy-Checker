package com.bakarma.proxycheck

import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Download speed test through one proxy: pulls a fixed-size payload from
 * Cloudflare's speed endpoint over an HTTPS tunnel and returns Mbps.
 */
object SpeedTester {

    private const val HOST = "speed.cloudflare.com"
    private const val BYTES = 2_000_000 // 2 MB

    /** @return Mbps, or -1 on failure. */
    fun testDownload(entry: ProxyEntry, timeoutMs: Int = 20_000): Double {
        return try {
            ProxyTunnel.openTunnel(entry, HOST, 443, timeoutMs).use { raw ->
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val tls = factory.createSocket(raw, HOST, 443, true) as SSLSocket
                tls.soTimeout = timeoutMs
                val params = tls.sslParameters
                params.serverNames = listOf(SNIHostName(HOST))
                tls.sslParameters = params
                tls.startHandshake()
                val req = "GET /__down?bytes=$BYTES HTTP/1.1\r\nHost: $HOST\r\n" +
                    "User-Agent: ProxyChecker\r\nConnection: close\r\n\r\n"
                tls.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
                val inp = tls.getInputStream()
                // skip headers
                var headerDone = false
                var state = 0
                while (!headerDone) {
                    val c = inp.read()
                    if (c < 0) return -1.0
                    state = when {
                        state == 0 && c == '\r'.code -> 1
                        state == 1 && c == '\n'.code -> 2
                        state == 2 && c == '\r'.code -> 3
                        state == 3 && c == '\n'.code -> { headerDone = true; 4 }
                        else -> 0
                    }
                }
                val buf = ByteArray(64 * 1024)
                var total = 0L
                val start = System.nanoTime()
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    total += n
                    if (total >= BYTES) break
                }
                val seconds = (System.nanoTime() - start) / 1e9
                if (total < 100_000 || seconds <= 0) -1.0
                else total * 8.0 / seconds / 1_000_000.0
            }
        } catch (_: Exception) {
            -1.0
        }
    }
}
