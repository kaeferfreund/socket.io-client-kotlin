package io.github.kaeferfreund.socketio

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

    @Test
    fun onAWebSocketTheNextConnectWaitsForThePause() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager { transports = listOf("websocket") }
            val main = manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            val first = socket.id
            socket.disconnect().connect()
            h.settle()
            assertEquals(listOf(SocketIOPacketType.CONNECT, SocketIOPacketType.DISCONNECT), h.packetsForA())
            assertEquals(ConnectionState.Connecting, socket.state.value)
            advance(h, 49.milliseconds)
            assertFalse(socket.connected)
            advance(h, 1.milliseconds)
            assertTrue(socket.connected && main.connected)
            assertTrue(first != socket.id)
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
            socket.disconnect().connect()
            h.settle()
            assertEquals(listOf(SocketIOPacketType.CONNECT, SocketIOPacketType.DISCONNECT), h.packetsForA())
            h.settleRejoin()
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
                server.ignoring = false
                advance(h, expected / 5 - 1.milliseconds)
                assertFalse(socket.connected)
                advance(h, 1.milliseconds)
                assertTrue(socket.connected && main.connected)
                assertEquals(1, h.server.engine.sessions.size)
            }
        }

    @Test
    fun aSecondSessionFromAnOverdueAnswerEndsWithACleanConnection() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val server = Ignoring(h)
            val manager = h.manager { timeout = 5.seconds }
            manager.socket("/")
            h.settle()
            val socket = manager.socket("/a")
            h.settle()
            socket.disconnect().connect()
            server.ignoring = false
            advance(h, 5.seconds)
            val uncertain = socket.id
            h.session().send("""0/a,{"sid":"late"}""")
            h.settle()
            assertFalse(socket.connected)
            advance(h, 10.seconds)
            assertTrue(socket.connected)
            assertTrue(socket.id != uncertain && socket.id != "late")
            assertEquals(2, h.server.engine.sessions.size)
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
            h.settleRejoin()
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
        }
}
