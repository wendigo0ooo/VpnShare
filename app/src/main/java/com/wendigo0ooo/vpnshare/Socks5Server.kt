package com.wendigo0ooo.vpnshare

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class Socks5Server(private val port: Int) {

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    // Açık UDP ASSOCIATE oturumları; stop() hepsini kapatır.
    private val udpRelays =
        Collections.newSetFromMap(ConcurrentHashMap<Socks5UdpRelay, Boolean>())

    val boundPort: Int get() = serverSocket?.localPort ?: -1

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("0.0.0.0", port))
        serverSocket = ss
        running = true
        Thread {
            while (running) {
                try {
                    val client = ss.accept()
                    val ip = client.inetAddress?.hostAddress
                    pool.execute { handle(client, ip) }
                } catch (_: Exception) {
                    if (!running) break
                    // Beklenmeyen accept hatasında (örn. EMFILE) CPU'yu döndürmeden kısa bekle.
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "socks5-accept"
        }.start()
    }

    fun stop() {
        running = false
        Relay.closeQuietly(serverSocket)
        for (relay in udpRelays) relay.close()
        udpRelays.clear()
        pool.shutdownNow()
    }

    private fun handle(client: Socket, ip: String?) {
        if (BlockList.isBlocked(ip)) {
            Relay.closeQuietly(client)
            return
        }
        if (ip != null) {
            ClientStats.onOpen(ip)
            ConnectionRegistry.register(ip, client)
        }
        val counted = AtomicBoolean(false)
        val finish: () -> Unit = {
            if (counted.compareAndSet(false, true) && ip != null) {
                ClientStats.onClose(ip)
                ConnectionRegistry.unregister(ip, client)
            }
        }
        var relayed = false
        try {
            client.tcpNoDelay = true
            // El sıkışma/istek okuma süresini sınırla; boş bağlantılar thread tutmasın.
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            val ins = client.getInputStream()
            val outs = client.getOutputStream()

            val version = ins.read()
            if (version != 5) return
            val nMethods = ins.read()
            if (nMethods <= 0) return
            val methods = ByteArray(nMethods)
            readFully(ins, methods)

            // RFC 1928 yöntem seçimi: auth açıksa USERNAME/PASSWORD (0x02),
            // kapalıysa NO AUTH (0x00). İstenen yöntem yoksa 0xFF ile reddet.
            val wanted = if (ProxyAuth.enabled) 2 else 0
            if (methods.none { (it.toInt() and 0xFF) == wanted }) {
                outs.write(byteArrayOf(5, 0xFF.toByte()))
                outs.flush()
                return
            }
            outs.write(byteArrayOf(5, wanted.toByte()))
            outs.flush()

            if (wanted == 2 && !authenticate(ins, outs)) {
                return
            }

            val rVersion = ins.read()
            if (rVersion != 5) return
            val cmd = ins.read()
            ins.read() // reserved
            val atyp = ins.read()

            var numeric: InetAddress? = null
            val host: String
            when (atyp) {
                1 -> {
                    val b = ByteArray(4)
                    readFully(ins, b)
                    val addr = InetAddress.getByAddress(b)
                    numeric = addr
                    host = addr.hostAddress ?: ""
                }
                3 -> {
                    val len = ins.read()
                    if (len <= 0) return
                    val b = ByteArray(len)
                    readFully(ins, b)
                    host = String(b, Charsets.US_ASCII)
                }
                4 -> {
                    val b = ByteArray(16)
                    readFully(ins, b)
                    val addr = InetAddress.getByAddress(b)
                    numeric = addr
                    host = addr.hostAddress ?: ""
                }
                else -> return
            }

            val portHi = ins.read()
            val portLo = ins.read()
            val dstPort = (portHi shl 8) or portLo

            if (cmd == 3) {
                handleUdpAssociate(client, ins, outs, numeric, dstPort, ip)
                return
            }
            if (cmd != 1) {
                outs.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                outs.flush()
                return
            }
            if (host.isEmpty()) {
                outs.write(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0))
                outs.flush()
                return
            }
            if (ip != null) ClientStats.noteHost(ip, host)

            val remote = Socket()
            val target = numeric?.let { InetSocketAddress(it, dstPort) }
                ?: InetSocketAddress(host, dstPort)
            try {
                remote.connect(target, 15000)
            } catch (_: Exception) {
                Relay.closeQuietly(remote)
                outs.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                outs.flush()
                return
            }
            remote.tcpNoDelay = true

            outs.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            outs.flush()

            // Aktarım sırasında soket zaman aşımı olmamalı.
            client.soTimeout = 0
            relayed = true
            Relay.pipe(client, remote, null, ip) { finish() }
        } catch (_: Exception) {
        } finally {
            if (!relayed) {
                Relay.closeQuietly(client)
                finish()
            }
        }
    }

    /**
     * RFC 1929 kullanıcı adı/parola doğrulaması.
     * Başarılıysa true döner; değilse istemciye (1,1) yazıp false döner.
     */
    private fun authenticate(ins: InputStream, outs: OutputStream): Boolean {
        val version = ins.read()
        if (version != 1) return false
        val userLen = ins.read()
        if (userLen <= 0) return false
        val user = ByteArray(userLen)
        readFully(ins, user)
        val passLen = ins.read()
        if (passLen <= 0) return false
        val pass = ByteArray(passLen)
        readFully(ins, pass)
        val ok = ProxyAuth.check(String(user, Charsets.UTF_8), String(pass, Charsets.UTF_8))
        outs.write(byteArrayOf(1, if (ok) 0 else 1))
        outs.flush()
        return ok
    }

    /**
     * RFC 1928 UDP ASSOCIATE (cmd=3).
     * UDP soketi açılır, başarı yanıtı yazılır ve kontrol TCP bağlantısı
     * kapanana kadar oturum ayakta tutulur.
     */
    private fun handleUdpAssociate(
        client: Socket,
        ins: InputStream,
        outs: OutputStream,
        requestedAddress: InetAddress?,
        requestedPort: Int,
        ip: String?
    ) {
        val relay = Socks5UdpRelay(client, requestedAddress, requestedPort, ip)
        udpRelays.add(relay)
        var replied = false
        try {
            relay.start()
            outs.write(relay.successReply())
            outs.flush()
            replied = true
            // Kontrol bağlantısı oturum boyunca açık kalır; okuma zaman aşımı kaldırılır.
            client.soTimeout = 0

            // UDP ASSOCIATE sonrası TCP kanalı yalnız kontrol içindir.
            // EOF / kapanma gelene kadar bekle; gelen baytları yok say.
            val sink = ByteArray(512)
            while (ins.read(sink) >= 0) {
            }
        } catch (_: Exception) {
            if (!replied) {
                try {
                    outs.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
                    outs.flush()
                } catch (_: Exception) {
                }
            }
        } finally {
            udpRelays.remove(relay)
            relay.close()
        }
    }

    private fun readFully(ins: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.EOFException()
            off += n
        }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 30_000
    }
}
