package io.github.kaeferfreund.socketio.okhttp

import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer
import okio.ByteString
import okio.ForwardingSink
import okio.ForwardingSource
import okio.Sink
import okio.Socket
import okio.Source
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Tells when the server has read the messages of one WebSocket: it sends a ping behind them and
 * waits for the pong. OkHttp has no call for a ping of its own, but takes the socket an interceptor
 * puts into the response, so the frames of both directions pass through here. [executor] runs the
 * write of a ping, which may block.
 */
internal class PeerReads(
    private val executor: Executor,
) : Interceptor {
    private class Request(
        val messages: Long,
        val read: () -> Unit,
    )

    private class Ping(
        val id: Long,
        val read: () -> Unit,
    )

    /** Messages given to OkHttp, and those it has written. */
    private val sent = AtomicLong()
    private var written = 0L

    /** Not pinged yet; pinged and not answered, oldest first. */
    private val requests = ConcurrentLinkedQueue<Request>()
    private val pings = ConcurrentLinkedQueue<Ping>()
    private var nextId = 0L

    /** Held while a frame is written, so guards [written] and [nextId] as well. */
    private val writing = Any()

    @Volatile private var output: Output? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val socket = response.socket ?: return response
        val sink = Output(socket.sink).also { output = it }
        val source = Input(socket.source)
        return response
            .newBuilder()
            .socket(
                object : Socket by socket {
                    override val sink: Sink get() = sink
                    override val source: Source get() = source
                },
            ).build()
    }

    /** OkHttp accepted a message, for which it writes one frame. */
    fun onSent() {
        sent.incrementAndGet()
    }

    /** Calls [read] on a thread of OkHttp once the server has read every message so far; `false` if there is no way to tell. */
    fun whenRead(read: () -> Unit): Boolean {
        val output = output ?: return false
        val request = Request(sent.get(), read)
        requests += request
        return try {
            executor.execute(output::pingWhenDue)
            true
        } catch (_: RejectedExecutionException) {
            // Unless the writer was faster: then the pong is on its way.
            !requests.remove(request)
        }
    }

    private inner class Output(
        delegate: Sink,
    ) : ForwardingSink(delegate) {
        private var closing = false
        private val frames =
            FrameScanner { opcode, _ ->
                if (opcode == TEXT || opcode == BINARY) written++
                if (opcode == CLOSE) closing = true
            }

        override fun write(
            source: Buffer,
            byteCount: Long,
        ) {
            synchronized(writing) {
                frames.scan(source, 0, byteCount)
                super.write(source, byteCount)
                // OkHttp flushes after each frame, and with it the ping.
                pingAfterFrame()
            }
        }

        override fun flush() = synchronized(writing) { super.flush() }

        /** For messages that are written already: nothing else may follow that would take the ping along. */
        fun pingWhenDue() {
            try {
                synchronized(writing) { if (pingAfterFrame()) super.flush() }
            } catch (_: IOException) {
                // The connection is gone, which its reader reports.
            }
        }

        /** Writes one ping for every request whose messages are written; not inside a frame. */
        private fun pingAfterFrame(): Boolean {
            if (closing || !frames.betweenFrames) return false
            val id = nextId
            var due = false
            while (true) {
                val request = requests.peek()?.takeIf { it.messages <= written } ?: break
                // Not when whenRead() has just taken it back.
                if (requests.remove(request)) {
                    pings += Ping(id, request.read)
                    due = true
                }
            }
            if (!due) return false
            nextId++
            val frame = pingFrame(id)
            super.write(frame, frame.size)
            return true
        }
    }

    private inner class Input(
        delegate: Source,
    ) : ForwardingSource(delegate) {
        private val frames = FrameScanner { opcode, payload -> if (opcode == PONG) onPong(payload) }

        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long {
            val count = super.read(sink, byteCount)
            if (count > 0) frames.scan(sink, sink.size - count, count)
            return count
        }

        /**
         * A peer may answer only the latest of several pings, or send a pong nobody asked for.
         * The pongs of OkHttp's own pings are empty.
         */
        private fun onPong(payload: ByteString) {
            val id = payload.utf8().toLongOrNull() ?: return
            if (pings.none { it.id == id }) return
            while (true) {
                val ping = pings.peek()?.takeIf { it.id <= id } ?: return
                pings.remove(ping)
                ping.read()
            }
        }
    }

    private companion object {
        const val TEXT = 1
        const val BINARY = 2
        const val CLOSE = 8
        const val PING = 9
        const val PONG = 10

        /** A client has to mask its frames. */
        fun pingFrame(id: Long): Buffer {
            val payload = id.toString().encodeToByteArray()
            val mask = Random.nextBytes(4)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            return Buffer()
                .writeByte(0x80 or PING)
                .writeByte(0x80 or payload.size)
                .write(mask)
                .write(payload)
        }
    }
}

/** Follows the frames of one direction of a WebSocket; [onFrame] gets the opcode of each, and the payload of control frames. */
internal class FrameScanner(
    private val onFrame: (opcode: Int, payload: ByteString) -> Unit,
) {
    private val header = Buffer()
    private val control = Buffer()
    private var inPayload = false
    private var remaining = 0L
    private var opcode = 0

    val betweenFrames: Boolean get() = !inPayload && header.size == 0L

    /** Looks at [count] bytes of [bytes] starting at [offset] without consuming them. */
    fun scan(
        bytes: Buffer,
        offset: Long,
        count: Long,
    ) {
        var position = offset
        val end = offset + count
        while (position < end) {
            if (inPayload) {
                val part = minOf(remaining, end - position)
                if (opcode >= FIRST_CONTROL) bytes.copyTo(control, position, part)
                position += part
                remaining -= part
            } else {
                header.writeByte(bytes[position++].toInt())
                readHeader()
            }
            if (inPayload && remaining == 0L) {
                inPayload = false
                onFrame(opcode, control.readByteString())
            }
        }
    }

    private fun readHeader() {
        if (header.size < 2) return
        val second = header[1].toInt()
        val length = second and 0x7F
        val lengthBytes =
            when (length) {
                126 -> 2
                127 -> 8
                else -> 0
            }
        val maskBytes = if (second and 0x80 != 0) 4 else 0
        if (header.size < 2 + lengthBytes + maskBytes) return
        opcode = header.readByte().toInt() and 0x0F
        header.skip(1)
        remaining =
            when (lengthBytes) {
                2 -> header.readShort().toLong() and 0xFFFF
                8 -> header.readLong()
                else -> length.toLong()
            }
        header.clear()
        inPayload = true
    }

    private companion object {
        const val FIRST_CONTROL = 8
    }
}
