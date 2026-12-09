package com.bakarma.proxycheck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import hev.htproxy.TProxyService
import java.io.File

/**
 * Connect feature: routes the whole phone through one chosen proxy.
 *
 *   apps -> TUN (VpnService) -> hev-socks5-tunnel -> LocalSocksServer (127.0.0.1)
 *        -> upstream proxy (protected sockets, so no routing loop)
 *
 * hev config uses mapped-DNS: DNS queries are answered by hev and resolved
 * through the upstream proxy over TCP, so names do not leak to the local ISP.
 */
class ProxyVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.bakarma.proxycheck.START"
        const val ACTION_STOP = "com.bakarma.proxycheck.STOP"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_TYPE = "type"
        const val EXTRA_USER = "user"
        const val EXTRA_PASS = "pass"

        @Volatile var connectedLabel: String? = null
            private set
    }

    private var tun: ParcelFileDescriptor? = null
    private var localServer: LocalSocksServer? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val entry = ProxyEntry(
                    host = intent.getStringExtra(EXTRA_HOST) ?: return START_NOT_STICKY,
                    port = intent.getIntExtra(EXTRA_PORT, 0),
                    type = ProxyType.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: "SOCKS5"),
                    username = intent.getStringExtra(EXTRA_USER),
                    password = intent.getStringExtra(EXTRA_PASS)
                )
                try {
                    startTunnel(entry)
                } catch (e: Exception) {
                    stopTunnel()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(entry: ProxyEntry) {
        stopTunnel()

        val server = LocalSocksServer(
            upstream = entry,
            protectSocket = { s -> protect(s) },
            protectDatagram = { d -> protect(d) }
        )
        server.start()
        localServer = server

        val config = buildString {
            appendLine("tunnel:")
            appendLine("  name: tun0")
            appendLine("  mtu: 8500")
            appendLine("  ipv4: 198.18.0.1")
            appendLine("  ipv6: 'fc00::1'")
            appendLine()
            appendLine("socks5:")
            appendLine("  address: 127.0.0.1")
            appendLine("  port: ${server.listenPort}")
            appendLine("  udp: 'udp'")
            appendLine()
            appendLine("mapdns:")
            appendLine("  address: 198.18.0.2")
            appendLine("  port: 53")
            appendLine("  network: 100.64.0.0")
            appendLine("  netmask: 255.192.0.0")
            appendLine("  cache-size: 10000")
            appendLine()
            appendLine("misc:")
            appendLine("  log-level: warn")
        }
        val configFile = File(filesDir, "hev-config.yml")
        configFile.writeText(config)

        val pfd = Builder()
            .setSession("ProxyChecker")
            .setMtu(8500)
            .addAddress("198.18.0.1", 32)
            .addAddress("fc00::1", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("198.18.0.2")
            .establish() ?: run {
            stopTunnel(); stopSelf(); return
        }
        tun = pfd
        // Establish the VPN interface first so Android 14 recognizes this as an active VPN app
        // before we request the systemExempted foreground-service type.
        startForeground(1, buildNotification("Connecting to ${entry.host}:${entry.port}"))
        val started = try { TProxyService.TProxyStartService(configFile.absolutePath, pfd.fd) } catch (e: Exception) { false }
        if (!started) {
            stopTunnel()
            stopSelf()
            return
        }
        connectedLabel = "${entry.host}:${entry.port}"
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(1, buildNotification("Connected: ${entry.host}:${entry.port}"))
    }

    private fun stopTunnel() {
        connectedLabel = null
        try { if (TProxyService.TProxyIsRunning()) TProxyService.TProxyStopService() } catch (_: Exception) {}
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        localServer?.stop()
        localServer = null
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "proxy_vpn"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(channelId, "Proxy VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, ProxyVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, channelId)
            .setContentTitle("Proxy Checker")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    override fun onRevoke() {
        stopTunnel()
        stopSelf()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }
}
