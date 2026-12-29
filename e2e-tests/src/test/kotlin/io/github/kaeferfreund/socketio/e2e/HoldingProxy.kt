package io.github.kaeferfreund.socketio.e2e

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A TCP proxy to [upstreamPort] that holds what the client sends for [holdMillis] and passes it on
 * in one piece. Networks do the same: the system keeps a small packet back until earlier ones are
 * confirmed, and a lost packet delays the ones behind it.
 */
internal class HoldingProxy(
    private val upstreamPort: Int,
    private val holdMillis: Long = 150,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val url: String = "http://127.0.0.1:${server.localPort}"

    init {
        run { while (true) accept(server.accept()) }
    }

    private fun accept(client: Socket) {
        val upstream = Socket(InetAddress.getLoopbackAddress(), upstreamPort)
        sockets += listOf(client, upstream)
        val held = LinkedBlockingQueue<ByteArray>()
        pump(client, upstream) { held += it }
        run {
            while (true) {
                val first = held.poll(1, TimeUnit.MINUTES) ?: return@run
                Thread.sleep(holdMillis)
                val pieces = arrayListOf(first).also(held::drainTo)
                upstream.getOutputStream().write(pieces.reduce(ByteArray::plus))
            }
        }
        val output = client.getOutputStream()
        pump(upstream, client) { output.write(it) }
    }

    /** Passes on what [from] receives; its end closes the [other] side too. */
    private fun pump(
        from: Socket,
        other: Socket,
        to: (ByteArray) -> Unit,
    ) = run {
        val buffer = ByteArray(65_536)
        while (true) {
            val count = from.getInputStream().read(buffer)
            if (count < 0) return@run other.close()
            to(buffer.copyOf(count))
        }
    }

    private fun run(block: () -> Unit) {
        thread(isDaemon = true) {
            try {
                block()
            } catch (_: IOException) {
                // One side is gone.
            }
        }
    }

    override fun close() {
        server.close()
        sockets.forEach(Socket::close)
    }
}
