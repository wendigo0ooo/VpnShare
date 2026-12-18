package com.wendigo0ooo.vpnshare

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class HttpProxyServer(private val port: Int) {

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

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
            name = "http-accept"
        }.start()
    }

    fun stop() {
        running = false
        Relay.closeQuietly(serverSocket)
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
            // İstek başlıklarının okunması için süre sınırı; aktarımda kaldırılır.
            client.soTimeout = HEADER_TIMEOUT_MS
            val ins = BufferedInputStream(client.getInputStream())
            val outs = client.getOutputStream()

            val requestLine = readLine(ins) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeError(outs, 400, "Bad Request")
                return
            }
            val method = parts[0]
            val target = parts[1]

            val headers = ArrayList<Pair<String, String>>()
            while (headers.size < MAX_HEADERS) {
                val line = readLine(ins) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers.add(line.substring(0, idx).trim() to line.substring(idx + 1).trim())
                }
            }

            if (method.equals("CONNECT", ignoreCase = true)) {
                val (host, dstPort) = splitHostPort(target, 443)
                if (ip != null) ClientStats.noteHost(ip, host)
                val remote = Socket()
                try {
                    remote.connect(InetSocketAddress(host, dstPort), 15000)
                } catch (_: Exception) {
                    Relay.closeQuietly(remote)
                    writeError(outs, 502, "Bad Gateway")
                    return
                }
                remote.tcpNoDelay = true
                outs.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                outs.flush()
                client.soTimeout = 0
                relayed = true
                Relay.pipe(client, remote, ins, ip) { finish() }
                return
            }

            val uri = try {
                URI(target)
            } catch (_: Exception) {
                writeError(outs, 400, "Bad Request")
                return
            }
            val hostHeader = headers.firstOrNull { it.first.equals("Host", ignoreCase = true) }?.second
            val headerParts = hostHeader?.let { splitHostPort(it, 80) }
            val headerHost = headerParts?.first?.trim()
            val host = uri.host?.takeIf { it.isNotEmpty() } ?: headerHost
            if (host.isNullOrEmpty()) {
                writeError(outs, 400, "Bad Request")
                return
            }
            if (ip != null) {
                ClientStats.noteHost(ip, host)
                headers.firstOrNull { it.first.equals("User-Agent", ignoreCase = true) }
                    ?.let { ClientStats.noteUserAgent(ip, it.second) }
            }
            // Absolute URI'de port oradadır; origin-form istekte Host başlığındaki port kullanılır.
            val dstPort = when {
                uri.port != -1 -> uri.port
                uri.host.isNullOrEmpty() && headerParts != null -> headerParts.second
                else -> 80
            }
            val path = (if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath) +
                (uri.rawQuery?.let { "?$it" } ?: "")

            val remote = Socket()
            try {
                remote.connect(InetSocketAddress(host, dstPort), 15000)
            } catch (_: Exception) {
                Relay.closeQuietly(remote)
                writeError(outs, 502, "Bad Gateway")
                return
            }
            remote.tcpNoDelay = true

            val sb = StringBuilder()
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            for ((k, v) in headers) {
                val lk = k.lowercase()
                if (lk == "proxy-connection" || lk == "connection" || lk == "proxy-authorization") continue
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            sb.append("Connection: close\r\n\r\n")

            val rout = remote.getOutputStream()
            rout.write(sb.toString().toByteArray())
            rout.flush()

            client.soTimeout = 0
            relayed = true
            Relay.pipe(client, remote, ins, ip) { finish() }
        } catch (_: Exception) {
        } finally {
            if (!relayed) {
                Relay.closeQuietly(client)
                finish()
            }
        }
    }

    private fun splitHostPort(value: String, defaultPort: Int): Pair<String, Int> {
        val idx = value.lastIndexOf(':')
        if (idx < 0) return value.trim() to defaultPort
        val host = value.substring(0, idx).trim().trimStart('[').trimEnd(']')
        val port = value.substring(idx + 1).toIntOrNull() ?: defaultPort
        return host to port
    }

    private fun readLine(ins: InputStream): String? {
        val sb = StringBuilder()
        var readAny = false
        while (true) {
            val c = ins.read()
            if (c == -1) return if (readAny) sb.toString() else null
            readAny = true
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > MAX_LINE_LENGTH) throw java.io.IOException("line too long")
        }
        return sb.toString()
    }

    companion object {
        private const val HEADER_TIMEOUT_MS = 30_000
        private const val MAX_LINE_LENGTH = 8 * 1024
        private const val MAX_HEADERS = 128
    }

    private fun writeError(outs: OutputStream, code: Int, message: String) {
        try {
            val body = "$code $message"
            outs.write(
                ("HTTP/1.1 $code $message\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${body.length}\r\n" +
                    "Connection: close\r\n\r\n" +
                    body).toByteArray()
            )
            outs.flush()
        } catch (_: Exception) {
        }
    }
}
