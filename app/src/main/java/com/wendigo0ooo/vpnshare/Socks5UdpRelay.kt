package com.wendigo0ooo.vpnshare

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RFC 1928 UDP ASSOCIATE oturumu.
 *
 * Tek bir [DatagramSocket] hem istemciden gelen zarf(lı) paketleri hedefe,
 * hem de hedeflerden gelen yanıtları zarf(lı) olarak istemciye taşır.
 * Kontrol TCP bağlantısı kapanınca (EOF veya [close]) oturum biter.
 * 60 sn boyunca iki yönde hiç trafik olmazsa oturum yine kapanır.
 */
class Socks5UdpRelay(
    private val control: Socket,
    requestedAddress: InetAddress?,
    requestedPort: Int,
    private val statsIp: String?
) {

    companion object {
        private const val IDLE_TIMEOUT_MS = 60_000L
        private const val RECEIVE_TIMEOUT_MS = 1_000
        private const val MAX_PACKET = 65_535
        private const val DNS_CACHE_TTL_MS = 60_000L
        private const val MAX_DNS_CACHE = 1024
    }

    // ATYP 3 (domain) hedefleri için kısa süreli çözümleme önbelleği:
    // her UDP paketinde bloklayıcı DNS sorgusu yapılmasını önler.
    private val hostCache = ConcurrentHashMap<String, Pair<InetAddress, Long>>()

    private val closed = AtomicBoolean(false)

    @Volatile
    private var socket: DatagramSocket? = null

    // IPv6 hedefler için ikinci soket. IPv4 wildcard soketi IPv6'ya
    // gönderemez; IPv6 varsa tembel açılır, yoksa sessizce devre dışı kalır.
    @Volatile
    private var v6socket: DatagramSocket? = null

    @Volatile
    private var running = false

    @Volatile
    private var lastActivity = System.currentTimeMillis()

    @Volatile
    private var clientEndpoint: InetSocketAddress? = null

    private var worker: Thread? = null
    private var v6worker: Thread? = null

    var boundPort: Int = -1
        private set

    private var boundAddress: InetAddress? = null

    // İstemcinin istekte bildirdiği UDP endpoint'i. 0.0.0.0 / :: ve port 0
    // "bilinmiyor" demektir; ilk datagramdan öğrenilir.
    private val declaredIp: InetAddress? =
        requestedAddress?.takeIf { !it.isAnyLocalAddress }
    private val declaredPort: Int = if (requestedPort in 1..65535) requestedPort else 0
    private val tcpClientIp: InetAddress? = control.inetAddress

    /**
     * UDP soketini 0.0.0.0 (wildcard) üzerinde başlatır; portu OS seçer.
     * Başarı yanıtındaki BND.PORT bu soketin portudur.
     */
    fun start() {
        val ds = DatagramSocket(null as java.net.SocketAddress?)
        ds.reuseAddress = true
        ds.bind(InetSocketAddress(0))
        ds.soTimeout = RECEIVE_TIMEOUT_MS
        socket = ds
        boundAddress = ds.localAddress
        boundPort = ds.localPort

        if (declaredIp != null && declaredPort != 0) {
            clientEndpoint = InetSocketAddress(declaredIp, declaredPort)
        }

        running = true
        val t = Thread { loop(ds) }
        t.isDaemon = true
        t.name = "socks5-udp-relay"
        worker = t
        t.start()

        // IPv6 hedefler (ATYP 4) için ikinci soket; ortam desteklemiyorsa atla.
        try {
            val v6 = DatagramSocket(null as java.net.SocketAddress?)
            v6.reuseAddress = true
            v6.bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            v6.soTimeout = RECEIVE_TIMEOUT_MS
            v6socket = v6
            val t6 = Thread { loop6(v6) }
            t6.isDaemon = true
            t6.name = "socks5-udp-relay6"
            v6worker = t6
            t6.start()
        } catch (_: Exception) {
            v6socket = null
        }
    }

    /** İstemciye yazılacak RFC 1928 başarı yanıtı: 5,0,0,ATYP,BND.ADDR,BND.PORT. */
    fun successReply(): ByteArray {
        // BND.ADDR olarak istemcinin TCP ile bağlandığı yerel arayüz adresi
        // kullanılır; 0.0.0.0 göndermekten kaçınılır.
        val addr = control.localAddress?.takeIf { !it.isAnyLocalAddress }
            ?: boundAddress?.takeIf { !it.isAnyLocalAddress }
            ?: InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val raw = addr.address
        val out = ByteArray(4 + raw.size + 2)
        out[0] = 5
        out[1] = 0
        out[2] = 0
        out[3] = if (addr is Inet4Address) 1 else 4
        System.arraycopy(raw, 0, out, 4, raw.size)
        out[4 + raw.size] = ((boundPort shr 8) and 0xFF).toByte()
        out[5 + raw.size] = (boundPort and 0xFF).toByte()
        return out
    }

    /** UDP soketini ve kontrol TCP bağlantısını kapatır. Idempotent'tir. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        try {
            v6socket?.close()
        } catch (_: Exception) {
        }
        try {
            control.close()
        } catch (_: Exception) {
        }
        worker?.interrupt()
        v6worker?.interrupt()
    }

    // ---------------------------------------------------------------- relay

    private fun loop(ds: DatagramSocket) {
        val buf = ByteArray(MAX_PACKET)
        try {
            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(packet)
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActivity > IDLE_TIMEOUT_MS) break
                    continue
                }

                lastActivity = System.currentTimeMillis()
                val source = packet.socketAddress as? InetSocketAddress ?: continue
                val endpoint = clientEndpoint
                when {
                    endpoint == null -> {
                        // İlk datagram istemciden gelir; endpoint'i buradan öğren.
                        if (!acceptAsClient(source)) continue
                        clientEndpoint = source
                        handleClientPacket(ds, packet)
                    }
                    source == endpoint -> handleClientPacket(ds, packet)
                    else -> handleRemotePacket(ds, packet, endpoint)
                }
            }
        } catch (_: Exception) {
            // Soket kapandı veya beklenmeyen hata: oturumu kapat.
        } finally {
            close()
        }
    }

    /**
     * IPv6 hedeflerden gelen yanıtlar. İstemci her zaman IPv4 relay
     * soketini kullandığı için yanıt oradan (v4) istemciye yollanır.
     */
    private fun loop6(ds: DatagramSocket) {
        val buf = ByteArray(MAX_PACKET)
        try {
            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(packet)
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - lastActivity > IDLE_TIMEOUT_MS) break
                    continue
                }
                lastActivity = System.currentTimeMillis()
                val source = packet.socketAddress as? InetSocketAddress ?: continue
                val endpoint = clientEndpoint ?: continue
                if (source == endpoint) continue
                val out = socket ?: continue
                handleRemotePacket(out, packet, endpoint)
            }
        } catch (_: Exception) {
        } finally {
            close()
        }
    }

    /** İlk datagramın bildirilen/bağlantı IP'siyle eşleştiğini doğrular. */
    private fun acceptAsClient(source: InetSocketAddress): Boolean {
        val expected = declaredIp ?: tcpClientIp
        if (expected != null && !expected.isAnyLocalAddress && source.address != expected) {
            return false
        }
        if (declaredPort != 0 && source.port != declaredPort) return false
        return true
    }

    /** İstemciden gelen RFC 1928 zarfını çözer ve DATA'yı hedefe yollar. */
    private fun handleClientPacket(ds: DatagramSocket, packet: DatagramPacket) {
        val parsed = parseRequest(packet.data, packet.length) ?: return
        val target = parsed.first
        val payloadOffset = parsed.second
        val payloadLen = packet.length - payloadOffset
        if (payloadLen <= 0) return
        val sendSocket = if (target.address is Inet6Address) v6socket else ds
        if (sendSocket == null) return
        try {
            sendSocket.send(DatagramPacket(packet.data, payloadOffset, payloadLen, target))
            ClientStats.addUp(statsIp, payloadLen.toLong())
            lastActivity = System.currentTimeMillis()
        } catch (_: Exception) {
            // Hedefe ulaşılamadı; paket düşürülür, oturum devam eder.
        }
    }

    /** Hedeften gelen yanıtı ATYP 1 veya 4 zarfına sarıp istemciye yollar. */
    private fun handleRemotePacket(
        sendSocket: DatagramSocket,
        packet: DatagramPacket,
        endpoint: InetSocketAddress
    ) {
        val source = packet.socketAddress as? InetSocketAddress ?: return
        val header = buildHeader(source)
        val out = ByteArray(header.size + packet.length)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(packet.data, packet.offset, out, header.size, packet.length)
        try {
            sendSocket.send(DatagramPacket(out, out.size, endpoint))
            ClientStats.addDown(statsIp, packet.length.toLong())
            lastActivity = System.currentTimeMillis()
        } catch (_: Exception) {
        }
    }

    /**
     * [buf] içindeki istemci zarfını ayrıştırır.
     * Dönen ikili: (hedef adres, DATA'nın başladığı ofset). Geçersizse null.
     * FRAG != 0 olan parçalanmış paketler (RFC 1928) desteklenmez ve düşürülür.
     */
    private fun parseRequest(buf: ByteArray, length: Int): Pair<InetSocketAddress, Int>? {
        if (length < 4) return null
        if ((buf[2].toInt() and 0xFF) != 0) return null // FRAG

        var offset = 4
        val address: InetAddress = when (buf[3].toInt() and 0xFF) {
            1 -> {
                if (length < offset + 4 + 2) return null
                val raw = buf.copyOfRange(offset, offset + 4)
                offset += 4
                InetAddress.getByAddress(raw)
            }
            3 -> {
                if (length < offset + 1) return null
                val nameLen = buf[offset].toInt() and 0xFF
                offset += 1
                if (nameLen == 0 || length < offset + nameLen + 2) return null
                val host = String(buf, offset, nameLen, Charsets.US_ASCII)
                offset += nameLen
                resolveHost(host) ?: return null
            }
            4 -> {
                if (length < offset + 16 + 2) return null
                val raw = buf.copyOfRange(offset, offset + 16)
                offset += 16
                InetAddress.getByAddress(raw)
            }
            else -> return null
        }

        if (length < offset + 2) return null
        val port = ((buf[offset].toInt() and 0xFF) shl 8) or
            (buf[offset + 1].toInt() and 0xFF)
        offset += 2
        if (port == 0) return null
        return InetSocketAddress(address, port) to offset
    }

    private fun resolveHost(host: String): InetAddress? {
        val now = System.currentTimeMillis()
        hostCache[host]?.let { (addr, ts) ->
            if (now - ts < DNS_CACHE_TTL_MS) return addr
        }
        val addr = try {
            InetAddress.getByName(host)
        } catch (_: Exception) {
            return null
        }
        if (hostCache.size >= MAX_DNS_CACHE) hostCache.clear()
        hostCache[host] = addr to now
        return addr
    }

    private fun buildHeader(from: InetSocketAddress): ByteArray {
        val raw = from.address.address
        val atyp = if (from.address is Inet4Address) 1 else 4
        val out = ByteArray(4 + raw.size + 2)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = atyp.toByte()
        System.arraycopy(raw, 0, out, 4, raw.size)
        out[4 + raw.size] = ((from.port shr 8) and 0xFF).toByte()
        out[5 + raw.size] = (from.port and 0xFF).toByte()
        return out
    }
}
