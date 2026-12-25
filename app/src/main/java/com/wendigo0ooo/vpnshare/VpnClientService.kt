package com.wendigo0ooo.vpnshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import hev.htproxy.TProxyService
import java.io.File

/**
 * İstemci tarafı: cihaz trafiğini VpnService TUN üzerinden alıp
 * hev-socks5-tunnel ile telefondaki VpnShare SOCKS5 sunucusuna tüneller.
 *
 * Aynı APK hem "Paylaş" (ShareService) hem "Bağlan" (bu servis) rolünde çalışır.
 */
class VpnClientService : VpnService() {

    private var tunFd: ParcelFileDescriptor? = null
    private var tproxyStarted = false
    private var connectedHost: String? = null
    private var connectedPort: Int = DEFAULT_PORT

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                if (host.isEmpty() || port !in 1..65535 || host.any { it.isWhitespace() }) {
                    error = "Sunucu adresi veya port geçersiz"
                    stopSelf()
                    return START_NOT_STICKY
                }
                // Önceki oturum kalıntısı varsa kapat (idempotent).
                stopTunnel()
                error = null
                connecting = true
                startForegroundCompat()
                if (!startTunnel(host, port)) {
                    stopTunnel()
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }

            ACTION_DISCONNECT -> {
                error = null
                stopTunnel()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // Sistem, intent olmadan yeniden başlattı: hangi sunucuya bağlanılacağı
        // bilinmiyor. Foreground yükümlülüğünü doğurmadan güvenle kapan.
        stopTunnel()
        stopForegroundCompat()
        stopSelf()
        return START_NOT_STICKY
    }

    private fun startTunnel(host: String, port: Int): Boolean {
        try {
            val builder = Builder()
                .setSession("VpnShare")
                .addAddress(TUN_IPV4, 32)
                // IPv6 TUN'a alınmıyor: paylaşım ağında IPv6 çıkışı yok ve
                // SOCKS5 sunucusu IPv6 hedeflere ulaşamıyor; IPv6 rotası
                // eklenince IPv6 tercih eden uygulamaların bağlantıları
                // askıda kalıyordu (3.0.1 regresyonu). IPv4-only, 3.0 davranışı.
                .addRoute("0.0.0.0", 0)
                .addDnsServer(TUN_DNS)
                .setMtu(MTU)
                // Kendi trafiğimiz tünele girerse döngü oluşur.
                .addDisallowedApplication(packageName)

            val pfd = builder.establish()
            if (pfd == null) {
                fail("VPN tüneli kurulamadı (izin verilmedi veya başka bir VPN etkin).")
                return false
            }
            tunFd = pfd

            val cfg = writeConfig(host, port)

            if (!TProxyService.TProxyStartService(cfg.absolutePath, pfd.fd)) {
                fail("SOCKS5 tüneli başlatılamadı. Telefondaki paylaşımı ve IP/portu kontrol et.")
                return false
            }

            tproxyStarted = true
            connectedHost = host
            connectedPort = port
            isRunning = true
            connecting = false
            updateNotification()
            return true
        } catch (t: Throwable) {
            fail("Bağlantı hatası: ${t.message ?: t.javaClass.simpleName}")
            return false
        }
    }

    private fun writeConfig(host: String, port: Int): File {
        val file = File(filesDir, CONFIG_NAME)
        val sb = StringBuilder()
        sb.append("tunnel:\n")
        sb.append("  mtu: ").append(MTU).append('\n')
        sb.append("  ipv4: ").append(TUN_IPV4).append('\n')
        sb.append("socks5:\n")
        sb.append("  address: ").append(host).append('\n')
        sb.append("  port: ").append(port).append('\n')
        sb.append("  udp: udp\n")
        sb.append("misc:\n")
        sb.append("  tcp-read-write-timeout: 300000\n")
        sb.append("  udp-read-write-timeout: 60000\n")
        sb.append("  log-level: warn\n")
        file.writeText(sb.toString())
        return file
    }

    private fun fail(message: String) {
        error = message
        connecting = false
        isRunning = false
    }

    private fun stopTunnel() {
        if (tproxyStarted) {
            try {
                TProxyService.TProxyStopService()
            } catch (_: Throwable) {
            }
            tproxyStarted = false
        }
        try {
            tunFd?.close()
        } catch (_: Throwable) {
        }
        tunFd = null
        isRunning = false
        connecting = false
    }

    override fun onRevoke() {
        stopTunnel()
        stopForegroundCompat()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification() {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_notif_channel),
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VpnClientService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE
        )

        val text = when {
            error != null -> error
            isRunning -> {
                val h = connectedHost ?: ""
                "SOCKS5 $h:$connectedPort üzerinden bağlı"
            }
            connecting -> getString(R.string.connecting)
            else -> getString(R.string.vpn_disconnected)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.vpn_notif_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.disconnect), stopIntent)
            .build()
    }

    companion object {
        const val ACTION_CONNECT = "com.wendigo0ooo.vpnshare.action.VPN_CONNECT"
        const val ACTION_DISCONNECT = "com.wendigo0ooo.vpnshare.action.VPN_DISCONNECT"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val DEFAULT_PORT = 1080

        private const val CHANNEL_ID = "vpnshare-client"
        private const val NOTIF_ID = 2
        private const val CONFIG_NAME = "hev-socks5-tunnel.yaml"
        private const val TUN_IPV4 = "10.0.0.2"
        // Gerçek bir çözümleyici olmalı: TUN içi 10.0.0.1'e yazılan DNS,
        // tun2socks tarafından SOCKS5 UDP ile hedefe (10.0.0.1) gönderilir
        // ve orada karşılığı yoktur. 1.1.1.1 tünelden geçerek çalışır.
        private const val TUN_DNS = "1.1.1.1"
        private const val MTU = 1500

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var connecting = false
            private set

        @Volatile
        var error: String? = null
            private set
    }
}
