package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.engineio.EngineClients
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketClient
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketConnection
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketListener
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketRequest
import io.github.kaeferfreund.socketio.engineio.parser.EngineIOData
import io.github.kaeferfreund.socketio.parser.SocketIOPacketType
import io.github.kaeferfreund.socketio.testing.FakeEngineServer
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Leaving a namespace and joining it again while another one keeps the connection open. The server
 * closes the whole connection for a CONNECT it reads before it has ended the last session.
 */
class RejoinTest {
    private fun TestScope.advance(
        h: ClientHarness,
        time: Duration,
    ) {
        advanceTimeBy(time)
        h.settle()
    }

    /** What the server got for "/a", in order. */
    private fun ClientHarness.packetsForA() = server.received.filter { it.nsp == "/a" }.map { it.type }

    private fun ClientHarness.session(): FakeEngineServer.Session =
        server.engine.sessions.values
            .last()

    /** Lets the server ignore each CONNECT for "/a" while [ignoring] holds; [ignored] counts them. */
    private class Ignoring(
        h: ClientHarness,
    ) {
        var ignoring = true
        var ignored = 0

        init {
            val attach = h.server.engine.onConnection
            h.server.engine.onConnection = { session ->
                attach(session)
                val handle = session.onMessage
                session.onMessage = { data -> if (ignoring && (data as? EngineIOData.Text)?.value == "0/a,") ignored++ else handle(data) }
            }
        }
    }

    // ---- The pause after a DISCONNECT -------------------------------------------------------

    /** The WebSockets of [h], but without [EngineWebSocketConnection.whenRead] unless [asks] answers. */
    private class WebSockets(
        private val h: ClientHarness,
        private val asks: ((() -> Unit) -> Boolean)?,
    ) : EngineWebSocketClient {
        val sent = ArrayList<String>()

        override fun connect(
            request: EngineWebSocketRequest,
            listener: EngineWebSocketListener,
        ): EngineWebSocketConnection {
            val connection =
                h.server.clients.webSocket!!
                    .connect(request, listener)
            return object : EngineWebSocketConnection by connection {
                override fun send(
                    text: String,
                    compress: Boolean,
                ): Boolean = connection.send(text, compress).also { sent += text }

                override fun whenRead(read: () -> Unit): Boolean = asks?.invoke(read) ?: false
            }
        }
    }

    @Test
    fun onAWebSocketTheNextConnectWaitsUntilTheServerHasReadTheDisconnect() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val reads = ArrayList<() -> Unit>()
            val manager =
                h.manager {
                    transports = listOf("websocket")
                    timeout = 5.seconds
                    clients = EngineClients(null, WebSockets(h, reads::add))
                }
            val main = manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            val first = socket.id
            socket.disconnect().connect()
            advance(h, 4.seconds)
            assertEquals(listOf(SocketIOPacketType.CONNECT, SocketIOPacketType.DISCONNECT), h.packetsForA())
            assertEquals(ConnectionState.Connecting, socket.state.value)
            reads.single()()
            h.settle()
            assertTrue(socket.connected && main.connected)
            assertTrue(first != socket.id)
            // A server that does not tell holds the namespace back for the timeout only.
            socket.disconnect().connect()
            advance(h, 5.seconds - 1.milliseconds)
            assertFalse(socket.connected)
            advance(h, 1.milliseconds)
            assertTrue(socket.connected)
            // Too late: this answer is not about the next DISCONNECT.
            socket.disconnect().connect()
            h.settle()
            reads[1]()
            h.settle()
            assertFalse(socket.connected)
            reads[2]()
            h.settle()
            assertTrue(socket.connected)
        }

    @Test
    fun laterPacketsOfOthersDoNotProlongTheWait() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val lastSent = ArrayList<String>()
            lateinit var webSockets: WebSockets
            webSockets = WebSockets(h) { lastSent.add(webSockets.sent.last()) }
            val manager =
                h.manager {
                    transports = listOf("websocket")
                    clients = EngineClients(null, webSockets)
                }
            val main = manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            h.onExecutor(manager) {
                socket.disconnect()
                main.emit("later")
            }
            assertEquals(listOf("41/a,"), lastSent)
            assertEquals("""42["later"]""", webSockets.sent.last())
        }

    @Test
    fun aWebSocketClientThatCannotTellGetsAPause() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager =
                h.manager {
                    transports = listOf("websocket")
                    clients = EngineClients(null, WebSockets(h, null))
                }
            manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            socket.disconnect().connect()
            advance(h, 49.milliseconds)
            assertFalse(socket.connected)
            advance(h, 1.milliseconds)
            assertTrue(socket.connected)
        }

    @Test
    fun withPollingTheNextConnectFollowsTheAnswerToTheDisconnect() =
        runClientTest {
            for (latency in listOf(Duration.ZERO, 300.milliseconds)) {
                val h = clientHarness { namespace("/a") }
                val manager = h.manager { transports = listOf("polling") }
                val main = manager.socket("/")
                val socket = manager.socket("/a")
                h.settle()
                h.server.engine.latency = latency
                val before = h.server.engine.requests.size
                // Keeps the first request busy, so the DISCONNECT has to wait for the next one.
                main.emit("hi")
                socket.disconnect().connect()
                // Three requests and the answer to the last, with no pause between them.
                advance(h, latency * 10)
                assertTrue(socket.connected && main.connected)
                val bodies =
                    h.server.engine.requests
                        .drop(before)
                        .mapNotNull { it.body }
                assertEquals(listOf(false, true, false), bodies.map { "41/a," in it })
                assertEquals(listOf(false, false, true), bodies.map { "40/a," in it })
            }
        }

    @Test
    fun aNamespaceLeftAgainDuringThePauseSendsNothing() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            socket
                .disconnect()
                .connect()
                .disconnect()
            advance(h, 1.seconds)
            assertEquals(listOf(SocketIOPacketType.CONNECT, SocketIOPacketType.DISCONNECT), h.packetsForA())
            // The pause is over: nothing holds this one back.
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
        }

    @Test
    fun aNewConnectionDoesNotWaitForThePause() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            socket.disconnect().connect()
            h.session().kill()
            h.settle()
            manager.reconnectNow()
            h.settle()
            assertTrue(socket.connected)
        }

    @Test
    fun theSessionOfAGivenUpConnectEndsBeforeTheNextOneStarts() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            h.settle()
            val socket = manager.socket("/a")
            h.server.engine.latency = 100.milliseconds
            socket.disconnect().connect()
            // The answer arrives after 200 ms, the DISCONNECT after 300 ms.
            advance(h, 399.milliseconds)
            assertEquals(listOf(SocketIOPacketType.CONNECT, SocketIOPacketType.DISCONNECT), h.packetsForA())
            advance(h, 1.seconds)
            assertTrue(socket.connected)
            assertEquals(3, h.packetsForA().size)
        }

    // ---- A CONNECT the server never answers -------------------------------------------------

    @Test
    fun aConnectThatIsNeverAnsweredBlocksTheNamespaceOnlyForTheTimeout() =
        runClientTest {
            for ((limit, expected) in listOf(5.seconds to 5.seconds, null to 20.seconds, Duration.INFINITE to 20.seconds)) {
                val h = clientHarness { namespace("/a") }
                val server = Ignoring(h)
                val manager = h.manager { timeout = limit }
                val main = manager.socket("/")
                h.settle()
                val socket = manager.socket("/a")
                h.settle()
                assertEquals(1, server.ignored)
                // Trying again must not start the wait over.
                repeat(4) {
                    advance(h, expected / 5)
                    socket.disconnect().connect()
                }
                advance(h, expected / 5 - 1.milliseconds)
                assertEquals(1, server.ignored)
                advance(h, 1.milliseconds)
                assertEquals(2, server.ignored)
                // The others keep their connection while the server answers neither.
                assertTrue(main.connected)
                assertEquals(1, h.server.engine.sessions.size)
                server.ignoring = false
                socket.disconnect().connect()
                advance(h, expected + 5.seconds)
                assertTrue(socket.connected && main.connected)
            }
        }

    @Test
    fun aLateAnswerIsNotTakenForTheNextConnect() =
        runClientTest {
            // The answer to the CONNECT of A arrives before or after the one of B; it may be a refusal.
            for (late in listOf("""0/a,{"sid":"late"}""", """4/a,{"message":"expired"}""")) {
                for (first in listOf(true, false)) {
                    val h = clientHarness { namespace("/a") }
                    val server = Ignoring(h)
                    val manager = h.manager { timeout = 5.seconds }
                    manager.socket("/")
                    h.settle()
                    val socket = manager.socket("/a")
                    val ids = ArrayList<String?>()
                    val refusals = ArrayList<Throwable>()
                    socket.onConnect { ids += socket.id }
                    socket.onConnectError { if (it is SocketConnectException) refusals += it }
                    h.settle()
                    socket.disconnect().connect()
                    server.ignoring = !first
                    advance(h, 5.seconds)
                    if (!first) h.session().send(late)
                    h.settle()
                    server.ignoring = false
                    assertFalse(socket.connected)
                    advance(h, 10.seconds)
                    assertTrue(socket.connected)
                    assertEquals(listOf(socket.id), ids)
                    assertTrue(refusals.isEmpty() && "late" !in ids)
                    assertEquals(2, h.server.engine.sessions.size)
                }
            }
        }

    @Test
    fun anOverdueSessionNobodyWantsIsEnded() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val server = Ignoring(h)
            val manager = h.manager { timeout = 5.seconds }
            val main = manager.socket("/")
            h.settle()
            val socket = manager.socket("/a")
            h.settle()
            socket.disconnect()
            advance(h, 6.seconds)
            h.session().send("""0/a,{"sid":"late"}""")
            h.settle()
            assertEquals(listOf(SocketIOPacketType.DISCONNECT), h.packetsForA())
            assertTrue(main.connected)
            server.ignoring = false
            h.settle()
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
        }
}
