package com.wendigo0ooo.vpnshare

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object Relay {

    /**
     * İki soket arasında çift yönlü aktarım.
     *
     * Half-close (yarım kapanma) düzgün ele alınır: bir yön EOF olduğunda
     * karşı tarafın yalnız çıkışı kapatılır, diğer yön okumaya devam eder.
     * Her iki yön de bitince (veya bir yönde hata olunca) iki soket birden
     * kapatılır ve [onDone] bir kez çağrılır.
     */
    fun pipe(
        client: Socket,
        remote: Socket,
        clientIn: InputStream? = null,
        clientIp: String? = null,
        onDone: (() -> Unit)? = null
    ) {
        val cin = clientIn ?: client.getInputStream()
        val cout = client.getOutputStream()
        val rin = remote.getInputStream()
        val rout = remote.getOutputStream()

        val completed = AtomicInteger(0)
        val cleaned = AtomicBoolean(false)
        val cleanup: () -> Unit = {
            if (cleaned.compareAndSet(false, true)) {
                closeQuietly(client)
                closeQuietly(remote)
                onDone?.invoke()
            }
        }
        val directionDone: () -> Unit = {
            if (completed.incrementAndGet() == 2) cleanup()
        }

        // client -> remote (upload)
        Thread({
            val ok = copyStream(cin, rout) { if (clientIp != null) ClientStats.addUp(clientIp, it) }
            if (ok) {
                shutdownOutput(remote)
                directionDone()
            } else {
                cleanup()
            }
        }, "relay-up").apply { isDaemon = true }.start()

        // remote -> client (download)
        Thread({
            val ok = copyStream(rin, cout) { if (clientIp != null) ClientStats.addDown(clientIp, it) }
            if (ok) {
                shutdownOutput(client)
                directionDone()
            } else {
                cleanup()
            }
        }, "relay-down").apply { isDaemon = true }.start()
    }

    /** Normal EOF'da true, istisnada false döner. */
    private fun copyStream(from: InputStream, to: OutputStream, onBytes: (Long) -> Unit): Boolean {
        return try {
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                to.write(buf, 0, n)
                to.flush()
                onBytes(n.toLong())
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun shutdownOutput(socket: Socket) {
        try {
            if (!socket.isOutputShutdown) socket.shutdownOutput()
        } catch (_: Exception) {
        }
    }

    fun closeQuietly(c: Closeable?) {
        try {
            c?.close()
        } catch (_: Exception) {
        }
    }
}
