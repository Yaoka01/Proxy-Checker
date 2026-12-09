package com.bakarma.proxycheck

enum class ProxyType { HTTP, SOCKS4, SOCKS5, UNKNOWN }
enum class CheckStatus { UNCHECKED, CHECKING, LIVE, DEAD }

data class ProxyEntry(
    val host: String,
    val port: Int,
    var type: ProxyType = ProxyType.UNKNOWN,
    val username: String? = null,
    val password: String? = null,
    var status: CheckStatus = CheckStatus.UNCHECKED,
    var latencyMs: Long = -1,
    var exitIp: String? = null,
    var country: String? = null,
    var countryCode: String? = null,
    var city: String? = null,
    var isp: String? = null,
    var asn: String? = null,
    var error: String? = null,
    /** Site reachability through this proxy, site name -> reachable. Null = not tested yet. */
    var siteAccess: MutableMap<String, Boolean>? = null,
    /** Last download speed test result in Mbps. -1 = not tested. */
    var downloadMbps: Double = -1.0
) {
    /** Speed category label based on latency. */
    fun speedCategory(): String = when {
        status != CheckStatus.LIVE -> "—"
        latencyMs in 0..300 -> "Cepat"
        latencyMs in 301..800 -> "Sedang"
        else -> "Lambat"
    }
    /** Canonical single-line form, safe to export. */
    fun toLine(): String {
        val scheme = when (type) {
            ProxyType.HTTP -> "http"
            ProxyType.SOCKS4 -> "socks4"
            ProxyType.SOCKS5 -> "socks5"
            ProxyType.UNKNOWN -> null
        }
        val auth = if (!username.isNullOrEmpty()) {
            if (!password.isNullOrEmpty()) "$username:$password@" else "$username@"
        } else ""
        val base = "$auth$host:$port"
        return if (scheme != null) "$scheme://$base" else base
    }

    fun flagEmoji(): String {
        val cc = countryCode?.uppercase() ?: return "🌐"
        if (cc.length != 2) return "🌐"
        val sb = StringBuilder()
        for (c in cc) sb.appendCodePoint(0x1F1E6 + (c - 'A'))
        return sb.toString()
    }

    companion object {
        /**
         * Parse many list formats, one proxy per line:
         *   1.2.3.4:8080
         *   http://1.2.3.4:8080        socks5://user:pass@1.2.3.4:1080
         *   user:pass@1.2.3.4:1080     1.2.3.4:1080:user:pass
         * Lines that cannot be parsed are skipped. Duplicates with the same endpoint, protocol, and credentials are dropped.
         */
        fun parseList(text: String, defaultType: ProxyType = ProxyType.UNKNOWN): List<ProxyEntry> {
            val out = LinkedHashMap<String, ProxyEntry>()
            for (raw in text.lineSequence()) {
                val entry = parseLine(raw.trim(), defaultType) ?: continue
                // Credentials and protocol are part of identity: two accounts on one
                // endpoint are distinct proxy entries and must not overwrite each other.
                val key = listOf(entry.host.lowercase(), entry.port, entry.type,
                    entry.username.orEmpty(), entry.password.orEmpty()).joinToString("|")
                out.putIfAbsent(key, entry)
            }
            return out.values.toList()
        }

        fun parseLine(rawLine: String, defaultType: ProxyType = ProxyType.UNKNOWN): ProxyEntry? {
            var line = rawLine.trim().trim(',', ';', '"', '\'')
            if (line.isEmpty() || line.startsWith("#")) return null
            line = line.split(Regex("\\s+#"), limit = 2).first().trim()
            line = line.substringBefore(',').trim()

            var type = defaultType
            val schemeSep = line.indexOf("://")
            if (schemeSep > 0) {
                type = when (line.substring(0, schemeSep).lowercase()) {
                    "http", "https" -> ProxyType.HTTP
                    "socks4", "socks4a" -> ProxyType.SOCKS4
                    "socks5", "socks5h" -> ProxyType.SOCKS5
                    else -> return null
                }
                line = line.substring(schemeSep + 3)
            }

            var user: String? = null
            var pass: String? = null
            val at = line.lastIndexOf('@')
            if (at > 0) {
                val credentials = line.substring(0, at).split(':', limit = 2)
                user = credentials.getOrNull(0)?.takeIf { it.isNotEmpty() }
                pass = credentials.getOrNull(1)
                line = line.substring(at + 1)
            }

            val host: String
            val portText: String
            if (line.startsWith("[")) {
                val close = line.indexOf(']')
                if (close <= 1 || close + 1 >= line.length || line[close + 1] != ':') return null
                host = line.substring(1, close)
                val tail = line.substring(close + 2).split(':')
                portText = tail[0]
                if (user == null && tail.size >= 3) {
                    user = tail[1].ifEmpty { null }; pass = tail.getOrNull(2)
                }
            } else {
                val parts = line.split(':')
                if (parts.size < 2) return null
                // IPv6 must be bracketed to disambiguate its port.
                if (parts.size > 4) return null
                host = parts[0].trim()
                portText = parts[1].trim()
                if (user == null && parts.size >= 4) {
                    user = parts[2].ifEmpty { null }; pass = parts[3]
                }
            }
            val port = portText.toIntOrNull() ?: return null
            if (host.isBlank() || port !in 1..65535) return null
            return ProxyEntry(host, port, type, user, pass)
        }

    }
}
