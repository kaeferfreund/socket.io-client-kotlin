package io.github.kaeferfreund.socketio.okhttp

import io.github.kaeferfreund.socketio.engineio.EngineWebSocketConnection
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketListener
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketRequest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PeerReadsTest {
    private val server = MockWebServer()

    @BeforeEach
    fun start() = server.start()

    @AfterEach
    fun stop() = server.close()

    private class Peer {
        val received = AtomicInteger()
        val echoes = LinkedBlockingQueue<String>()
        val failures = LinkedBlockingQueue<Throwable>()
        lateinit var connection: EngineWebSocketConnection
    }

    /** Connects to a server that takes [readMillis] for each message and echoes the short ones. */
    private fun connect(
        threshold: Int? = null,
        readMillis: Long = 0,
    ): Peer {
        val peer = Peer()

        fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) {
            Thread.sleep(readMillis)
            peer.received.incrementAndGet()
            if (text.length < 10) webSocket.send(text)
        }
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) = onMessage(webSocket, text)

                        override fun onMessage(
                            webSocket: WebSocket,
                            bytes: ByteString,
                        ) = onMessage(webSocket, "x".repeat(10))
                    },
                ).build(),
        )
        val opened = CompletableFuture<Unit>()
        peer.connection =
            OkHttpEngineClients().connect(
                EngineWebSocketRequest(server.url("/").toString().replace("http", "ws"), emptyList(), emptyList(), threshold),
                object : EngineWebSocketListener {
                    override fun onOpen(responseHeaders: List<Pair<String, String>>) {
                        opened.complete(Unit)
                    }

                    override fun onMessage(text: String) = peer.echoes.put(text)

                    override fun onMessage(bytes: ByteArray) = Unit

                    override fun onClosed(
                        code: Int,
                        reason: String,
                    ) = Unit

                    override fun onFailure(
                        error: Throwable,
                        httpStatus: Int?,
                    ) {
                        peer.failures.put(error)
                        opened.completeExceptionally(error)
                    }
                },
            )
        opened.get(10, TimeUnit.SECONDS)
        return peer
    }

    /** How many messages the server had read when it told so. */
    private fun Peer.receivedWhenRead(): CompletableFuture<Int> =
        CompletableFuture<Int>().also { future -> assertTrue(connection.whenRead { future.complete(received.get()) }) }

    private fun <T> CompletableFuture<T>.value(): T = get(10, TimeUnit.SECONDS)

    @Test
    fun tellsWhenEveryMessageSoFarWasRead() {
        // Every length encoding of a frame, text and binary, plain and compressed.
        for (threshold in listOf(null, 0)) {
            val peer = connect(threshold = threshold, readMillis = 20)
            val sizes = listOf(0, 1, 125, 126, 65_535, 65_536, 300_000)
            for (size in sizes) {
                assertTrue(peer.connection.send("y".repeat(size), true))
                assertTrue(peer.connection.send(ByteArray(size), true))
            }
            assertEquals(2 * sizes.size, peer.receivedWhenRead().value())
            // Nothing is on its way now, so nothing else takes the ping along.
            assertEquals(2 * sizes.size, peer.receivedWhenRead().value())
            peer.connection.cancel()
        }
    }

    @Test
    fun messagesOfBothSidesStayIntactAround() {
        val peer = connect()
        val count = 2_000
        val reads =
            (1..count).map { index ->
                assertTrue(peer.connection.send("$index", true))
                index to peer.receivedWhenRead()
            }
        for ((index, read) in reads) assertTrue(read.value() >= index)
        assertEquals((1..count).map { "$it" }, List(count) { peer.echoes.poll(10, TimeUnit.SECONDS) })
        assertTrue(peer.failures.isEmpty())
        peer.connection.cancel()
    }

    @Test
    fun aConnectionThatEndedNeverTells() {
        val peer = connect()
        peer.connection.cancel()
        assertNotNull(peer.failures.poll(10, TimeUnit.SECONDS))
        val read = CompletableFuture<Unit>()
        peer.connection.whenRead { read.complete(Unit) }
        Thread.sleep(200)
        assertFalse(read.isDone)
        assertTrue(peer.failures.isEmpty())
    }

    @Test
    fun framesAreFoundInPiecesOfAnySize() {
        val bytes =
            Buffer()
                // Text "Hi", a masked ping "7", an empty pong, 126 bytes of binary, a continuation in 8-byte length.
                .write("81024869".decodeHex())
                .write("8981010203".decodeHex())
                .write("0436".decodeHex())
                .write("8a00".decodeHex())
                .write("827e007e".decodeHex())
                .write(ByteArray(126) { 0x89.toByte() })
                .write("807f0000000000000003616263".decodeHex())
                .readByteString()
        for (piece in 1..bytes.size) {
            val found = ArrayList<Pair<Int, Int>>()
            val scanner = FrameScanner { opcode, payload -> found += opcode to payload.size }
            // Behind other bytes, as in a buffer that OkHttp has not emptied.
            val buffer = Buffer().writeUtf8("rest")
            for (start in 0 until bytes.size step piece) {
                val part = bytes.substring(start, minOf(start + piece, bytes.size))
                buffer.write(part)
                scanner.scan(buffer, buffer.size - part.size, part.size.toLong())
            }
            assertEquals(listOf(1 to 0, 9 to 1, 10 to 0, 2 to 0, 0 to 0), found)
            assertTrue(scanner.betweenFrames)
        }
    }
}
