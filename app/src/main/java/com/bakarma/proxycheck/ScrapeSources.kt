package com.bakarma.proxycheck

/**
 * Built-in free proxy list sources (public GitHub repos + ProxyScrape API).
 * Lists from public sources vary in quality and die fast — always re-check.
 */
object ScrapeSources {

    data class Source(val name: String, val url: String, val type: ProxyType)

    val SOURCES = listOf(
        Source(
            "monosans — HTTP",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
            ProxyType.HTTP
        ),
        Source(
            "monosans — SOCKS5",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
            ProxyType.SOCKS5
        ),
        Source(
            "monosans — SOCKS4",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks4.txt",
            ProxyType.SOCKS4
        ),
        Source(
            "TheSpeedX — HTTP",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
            ProxyType.HTTP
        ),
        Source(
            "TheSpeedX — SOCKS5",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
            ProxyType.SOCKS5
        ),
        Source(
            "jetkai — HTTP",
            "https://raw.githubusercontent.com/jetkai/proxy-list/main/online-proxies/txt/proxies-http.txt",
            ProxyType.HTTP
        ),
        Source(
            "jetkai — SOCKS5",
            "https://raw.githubusercontent.com/jetkai/proxy-list/main/online-proxies/txt/proxies-socks5.txt",
            ProxyType.SOCKS5
        ),
        Source(
            "hookzof — SOCKS5",
            "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt",
            ProxyType.SOCKS5
        ),
        Source(
            "clarketm — campuran",
            "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt",
            ProxyType.UNKNOWN
        ),
        Source(
            "ProxyScrape — HTTP",
            "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=10000&country=all&ssl=all&anonymity=all",
            ProxyType.HTTP
        ),
        Source(
            "ProxyScrape — SOCKS5",
            "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=10000&country=all",
            ProxyType.SOCKS5
        )
    )
}
