package com.bakarma.proxycheck

import java.io.BufferedReader
import java.io.InputStreamReader
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Second check layer for LIVE proxies: can this proxy actually reach the
 * big sites over HTTPS? Each site is fetched through the proxy tunnel with
 * TLS (SNI set), and any valid HTTP response counts as reachable
 * (even 403/404 — the point is the site is not blocked for this proxy).
 */
object SiteChecker {

    data class Site(val name: String, val host: String, val path: String)

    val SITES = listOf(
        Site("Google", "www.google.com", "/generate_204"),
        Site("YouTube", "www.youtube.com", "/generate_204"),
        Site("GitHub", "github.com", "/"),
        Site("Muse", "muse.ai", "/"),
        Site("Meta", "www.meta.ai", "/")
    )

    fun checkAll(entry: ProxyEntry, timeoutMs: Int = 8_000): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>()
        for (site in SITES) out[site.name] = checkOne(entry, site, timeoutMs)
        return out
    }

    fun checkOne(entry: ProxyEntry, site: Site, timeoutMs: Int = 8_000): Boolean {
        return try {
            ProxyTunnel.openTunnel(entry, site.host, 443, timeoutMs).use { raw ->
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val tls = factory.createSocket(raw, site.host, 443, true) as SSLSocket
                tls.soTimeout = timeoutMs
                val params = tls.sslParameters
                params.serverNames = listOf(SNIHostName(site.host))
                tls.sslParameters = params
                tls.startHandshake()
                val req = "HEAD ${site.path} HTTP/1.1\r\nHost: ${site.host}\r\n" +
                    "User-Agent: Mozilla/5.0 (Android) ProxyChecker\r\nConnection: close\r\n\r\n"
                tls.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
                val first = BufferedReader(InputStreamReader(tls.getInputStream(), Charsets.US_ASCII)).readLine()
                first != null && first.startsWith("HTTP/")
            }
        } catch (_: Exception) {
            false
        }
    }
}
