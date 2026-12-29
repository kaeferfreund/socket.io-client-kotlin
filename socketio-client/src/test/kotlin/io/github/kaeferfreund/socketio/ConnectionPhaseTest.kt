package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.engineio.Cancellable
import io.github.kaeferfreund.socketio.engineio.EngineClients
import io.github.kaeferfreund.socketio.engineio.EngineSocket
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketClient
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketConnection
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketListener
import io.github.kaeferfreund.socketio.engineio.EngineWebSocketRequest
import io.github.kaeferfreund.socketio.parser.SocketIOPacketType
import io.github.kaeferfreund.socketio.testing.FakeSocketIOServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Losses, closes and explicit calls in every phase of a connection: opening, waiting to reconnect, closing. */
class ConnectionPhaseTest {
    private fun ClientHarness.killConnection() {
        server.engine.sessions.values
            .last()
            .kill()
        settle()
    }

    private fun TestScope.advance(
        h: ClientHarness,
        seconds: Int,
    ) {
        advanceTimeBy(seconds.seconds)
        h.settle()
    }

    // ---- Opening ----------------------------------------------------------------------------

    @Test
    fun aNetworkChangeWhileOpeningReconnectsAtOnce() =
        runClientTest {
            val h = clientHarness()
            h.server.engine.stall = { true }
            val manager = h.manager { timeout = null }
            val errors = ArrayList<Throwable>()
            val socket = manager.socket("/") { onConnectError { errors += it } }
            h.settle()
            h.server.engine.stall = { false }
            // What the Android network monitor does when the default network changes.
            manager.onNetworkLost()
            manager.reconnectNow()
            h.settle()
            assertTrue(socket.connected)
            assertEquals("the connection closed before it opened: network connection lost", errors.single().message)
        }

    /** WebSocket connections that the server closes where the handshake is due, while [refusing]. */
    private class ClosingWebSockets(
        private val server: FakeSocketIOServer,
    ) : EngineWebSocketClient {
        var refusing = true

        override fun connect(
            request: EngineWebSocketRequest,
            listener: EngineWebSocketListener,
        ): EngineWebSocketConnection {
            val closing =
                object : EngineWebSocketListener by listener {
                    override fun onMessage(text: String) = if (refusing) listener.onClosed(1000, "") else listener.onMessage(text)
                }
            return server.clients.webSocket!!.connect(request, closing)
        }
    }

    @Test
    fun aServerThatClosesInsteadOfAHandshakeIsAFailedAttempt() =
        runClientTest {
            val h = clientHarness()
            val webSockets = ClosingWebSockets(h.server)
            val errors = ArrayList<Throwable>()
            val manager =
                h.manager {
                    transports = listOf("websocket")
                    timeout = null
                    clients = EngineClients(null, webSockets)
                }
            val socket = manager.socket("/") { onConnectError { errors += it } }
            h.settle()
            assertFalse(socket.connected)
            assertEquals(1, errors.size)
            webSockets.refusing = false
            advance(h, 3)
            assertTrue(socket.connected)
        }

    @Test
    fun aWebSocketClosedBeforeTheHandshakeFallsBackToPolling() =
        runClientTest {
            val h = clientHarness()
            EngineSocket.priorWebsocketSuccess.set(true)
            val manager =
                h.manager {
                    tryAllTransports = true
                    rememberUpgrade = true
                    upgrade = false
                    clients = EngineClients(h.server.clients.http, ClosingWebSockets(h.server))
                }
            val socket = manager.socket("/")
            h.settle()
            EngineSocket.priorWebsocketSuccess.set(false)
            assertTrue(socket.connected)
            assertEquals("polling", manager.transportName.value)
        }

    @Test
    fun openReportsTheOutcomeOnceInEveryPhase() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { autoConnect = false }
            val outcomes = ArrayList<Pair<String, Throwable?>>()
            manager.open { outcomes += "first" to it }
            manager.open { outcomes += "while opening" to it }
            h.settle()
            manager.open { outcomes += "already open" to it }
            h.settle()
            assertEquals(listOf("first", "while opening", "already open"), outcomes.map { it.first })
            assertTrue(outcomes.all { it.second == null })

            manager.disconnect()
            h.settle()
            h.server.engine.stall = { true }
            manager.open { outcomes += "disconnected" to it }
            manager.disconnect()
            manager.open { outcomes += "paused" to it }
            manager.pause()
            manager.open { outcomes += "while paused" to it }
            manager.resume()
            manager.open { outcomes += "closed" to it }
            manager.close()
            manager.open { outcomes += "after close" to it }
            h.settle()
            advance(h, 60)
            assertEquals(listOf("disconnected", "paused", "while paused", "closed", "after close"), outcomes.drop(3).map { it.first })
            assertTrue(outcomes.drop(3).all { it.second != null })
        }

    @Test
    fun openReportsAUrlNoConnectionCanBeMadeFor() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager(uri = "https://fake.test/?x=" + "b".repeat(8_000)) { autoConnect = false }
            val outcomes = ArrayList<Throwable?>()
            manager.open { outcomes += it }
            h.settle()
            assertTrue(outcomes.single() is IllegalArgumentException, outcomes.toString())
        }

    @Test
    fun anExplicitRetryIsConnectingAgain() =
        runClientTest {
            val h = clientHarness()
            h.server.engine.allowRequest = { 503 }
            val manager = h.manager { reconnection = false }
            val socket = manager.socket("/")
            h.settle()
            assertTrue(socket.state.value is ConnectionState.Disconnected)
            h.server.engine.stall = { true }
            manager.open()
            h.settle()
            assertTrue(socket.state.value is ConnectionState.Connecting)
        }

    // Such a collector runs inside the change it observes.
    @Test
    fun aCollectorThatClosesTheConnectionInPlaceIsNoticed() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val manager = h.manager { autoConnect = false }
            val socket = manager.socket("/")
            val log = ArrayList<String>()
            socket.onConnect { log += "connect" }
            socket.onDisconnect { _, _ -> log += "disconnect" }
            backgroundScope.launch(Dispatchers.Unconfined) {
                manager.transportName.first { it != null }
                manager.onNetworkLost()
            }
            socket.connect()
            h.settle()
            assertFalse(socket.connected)
            advance(h, 5)
            assertTrue(socket.connected)
            socket.disconnect()
            h.settle()
            log.clear()
            backgroundScope.launch(Dispatchers.Unconfined) {
                socket.state.first { it is ConnectionState.Connected }
                socket.disconnect()
            }
            socket.connect()
            h.settle()
            assertFalse(socket.connected)
            assertEquals(listOf("connect", "disconnect"), log)
        }

    @Test
    fun theStateIsDisconnectedBetweenAndAfterFailedAttempts() =
        runClientTest {
            val h = clientHarness()
            h.server.engine.allowRequest = { 503 }
            val manager =
                h.manager {
                    reconnectionAttempts = 1
                    reconnectionDelay = 1.seconds
                    randomizationFactor = 0.0
                }
            val socket = manager.socket("/")
            assertEquals("Disconnected(null)", socket.state.value.toString())
            h.settle()
            assertEquals("Disconnected(null)", socket.state.value.toString())
            assertTrue(socket.active)
            h.server.engine.stall = { true }
            advance(h, 1)
            assertEquals("Connecting", socket.state.value.toString())
            advance(h, 60)
            assertEquals("Disconnected(null)", socket.state.value.toString())
        }

    @Test
    fun aFailedAuthProviderLeavesTheStateDisconnected() =
        runClientTest {
            val h = clientHarness()
            val socket = h.manager().socket("/", SocketOptions { authProvider = AuthProvider { error("no token") } })
            h.settle()
            assertEquals("Disconnected(null)", socket.state.value.toString())
        }

    @Test
    fun theAuthProviderIsCancelledWhenItsConnectionEnds() =
        runClientTest {
            val h = clientHarness()
            var stopped = false
            val provider =
                AuthProvider {
                    try {
                        awaitCancellation()
                    } finally {
                        stopped = true
                    }
                }
            h.manager { reconnection = false }.socket("/", SocketOptions { authProvider = provider })
            h.settle()
            h.killConnection()
            assertTrue(stopped)
        }

    // A server closes the connection for a second CONNECT, or creates a second session.
    @Test
    fun severalConnectCallsSendOneConnect() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            h.settle()
            // The second thread asks while the socket is still being set up.
            val socket = manager.socket("/") { thread { manager.socket("/") }.join() }
            h.onExecutor(manager) {
                socket.connect()
                socket.connect()
            }
            h.settle()
            assertEquals(1, h.server.received.count { it.type == SocketIOPacketType.CONNECT })
            assertTrue(socket.connected)
            // It can leave and come back.
            socket.disconnect().connect()
            h.settle()
            assertTrue(socket.connected)
            assertEquals(2, h.server.received.count { it.type == SocketIOPacketType.CONNECT })
        }

    @Test
    fun openingByHandWhileWaitingKeepsAutomaticReconnection() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val socket = manager.socket("/")
            h.settle()
            h.killConnection()
            manager.open()
            h.settle()
            assertTrue(socket.connected)
            assertFalse(manager.reconnecting)

            h.killConnection()
            assertFalse(socket.connected)
            advance(h, 5)
            assertTrue(socket.connected)
        }

    @Test
    fun aFailedOpenByHandWhileWaitingIsRetried() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val socket = manager.socket("/")
            h.settle()
            h.killConnection()
            h.server.engine.allowRequest = { 503 }
            manager.open()
            h.settle()
            h.server.engine.allowRequest = { null }
            advance(h, 5)
            assertTrue(socket.connected)
        }

    @Test
    fun openingFromAListenerOfTheFailureStartsOneAttemptOnly() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val socket = manager.socket("/")
            socket.onDisconnect { _, _ -> manager.open() }
            h.settle()
            repeat(3) {
                h.killConnection()
                assertTrue(socket.connected)
                assertFalse(manager.reconnecting)
            }
            assertEquals(4, h.server.engine.sessions.size)
        }

    @Test
    fun turningReconnectionOffAndOnWhileWaitingLeavesAUsableManager() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val socket = manager.socket("/")
            h.settle()
            h.killConnection()
            manager.reconnection = false
            advance(h, 10)
            assertFalse(socket.connected)
            assertFalse(manager.reconnecting)
            manager.reconnection = true
            socket.connect()
            h.settle()
            assertTrue(socket.connected)

            manager.reconnection = false
            manager.reconnection = true
            h.killConnection()
            advance(h, 5)
            assertTrue(socket.connected)
        }

    @Test
    fun aConnectionLostInTheOpenListenerOfAReconnectIsRetried() =
        runClientTest {
            val h = clientHarness()
            var opens = 0
            val manager =
                h.manager(setup = {
                    on<ManagerEvent.Open> { if (++opens == 2) onNetworkLost() }
                })
            val socket = manager.socket("/")
            h.settle()
            h.killConnection()
            advance(h, 10)
            assertEquals(3, opens)
            assertTrue(socket.connected)
        }

    // ---- After close() ----------------------------------------------------------------------

    @Test
    fun nothingWaitsOrConnectsAfterClose() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val dropped = ArrayList<String>()
            val interceptor =
                object : OutgoingInterceptor {
                    override fun onDropped(
                        event: OutgoingEvent,
                        reason: Throwable?,
                    ) {
                        dropped += event.name
                    }
                }
            val manager = h.manager()
            val plain = manager.socket("/", SocketOptions { outgoingInterceptor = interceptor })
            val timed = manager.socket("/timed", SocketOptions { ackTimeout = 1.seconds })
            val retried = manager.socket("/retried", SocketOptions { retries = 1 })
            h.settle()
            // The last POST never ends, so the executor stays alive for the whole grace period.
            h.server.engine.stall = { it.method == "POST" }
            manager.close()
            h.settle()
            assertFalse(manager.executor.isShutdown)

            suspend fun check(phase: String) {
                val results = ArrayList<Result<*>>()
                val suspended = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { runCatching { plain.emitWithAck("later") } }
                timed.emit("later") { results += it }
                retried.emit("later") { results += it }
                plain.timeout(1.seconds).emit("later") { results += it }
                plain.connect()
                manager.open()
                manager.resume()
                manager.socket("/new").connect()
                h.settle()
                assertTrue(suspended.isCompleted, phase)
                results += suspended.await()
                assertEquals(4, results.size, phase)
                assertTrue(results.all { it.exceptionOrNull() is SocketDisconnectedException }, phase)
                assertEquals(1, h.server.engine.sessions.size, phase)
            }
            check("while closing")
            advance(h, 11)
            assertTrue(manager.executor.isShutdown)
            check("after closing")
            assertEquals(List(4) { "later" }, dropped)
        }

    // ---- Construction -----------------------------------------------------------------------

    @Test
    fun aFailingSetupReleasesPluginsAndNamespaces() =
        runClientTest {
            val h = clientHarness()
            var cancelled = 0
            val plugin = SocketManagerPlugin { Cancellable { cancelled++ } }
            val failure =
                assertThrows(IllegalStateException::class.java) {
                    h.manager(setup = { error("setup failed") }) { plugins += plugin }
                }
            assertEquals("setup failed", failure.message)
            assertEquals(1, cancelled)
            assertThrows(IllegalStateException::class.java) {
                h.manager {
                    plugins += plugin
                    plugins += SocketManagerPlugin { error("plugin failed") }
                }
            }
            assertEquals(2, cancelled)

            val manager = h.manager()
            assertThrows(IllegalStateException::class.java) { manager.socket("/") { error("setup failed") } }
            assertNull(manager.sockets["/"])
            val socket = manager.socket("/")
            h.settle()
            assertTrue(socket.connected)
        }

    @Test
    fun aSocketConnectsOnlyAfterItsSetupAlsoWhenAnotherThreadAsksForIt() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val inSetup = CountDownLatch(1)
            val release = CountDownLatch(1)
            var connects = 0
            val creator =
                thread {
                    manager.socket("/") {
                        inSetup.countDown()
                        release.await()
                        onConnect { connects++ }
                    }
                }
            inSetup.await()
            val other = manager.socket("/")
            h.settle()
            advance(h, 5)
            assertFalse(other.connected)
            release.countDown()
            creator.join()
            h.settle()
            assertTrue(other.connected)
            assertEquals(1, connects)
        }

    @Test
    fun aRememberedUpgradeThatFailsFallsBackToPolling() =
        runClientTest {
            val h = clientHarness()
            h.server.engine.allowRequest = { if (it.method == "UPGRADE") 400 else null }
            EngineSocket.priorWebsocketSuccess.set(true)
            try {
                val manager =
                    h.manager {
                        rememberUpgrade = true
                        tryAllTransports = true
                        upgrade = false
                    }
                val socket = manager.socket("/")
                h.settle()
                assertTrue(socket.connected)
                assertEquals(listOf("UPGRADE", "GET"), h.server.engine.requests.map { it.method }.take(2))
            } finally {
                EngineSocket.priorWebsocketSuccess.set(false)
            }
        }

    @Test
    fun everyTraceSectionThatBeginsAlsoEnds() =
        runClientTest {
            val h = clientHarness()
            val open = HashMap<Pair<String, Int>, Int>()
            val recorder =
                object : SocketTracer {
                    override fun beginAsyncSection(
                        name: String,
                        cookie: Int,
                    ) {
                        open.merge(name to cookie, 1, Int::plus)
                    }

                    override fun endAsyncSection(
                        name: String,
                        cookie: Int,
                    ) {
                        open.merge(name to cookie, -1, Int::plus)
                    }
                }
            h.server.engine.releasePollOnProbe = false
            val manager = h.manager { tracer = recorder }
            val socket = manager.socket("/")
            h.settle()
            socket.emit("ignored") { }
            val cancelled = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { socket.emitWithAck("cancelled") }
            h.settle()
            cancelled.cancel()
            h.settle()
            // The upgrade still waits for the poll here.
            h.killConnection()
            h.server.engine.stall = { true }
            advance(h, 5)
            manager.disconnect()
            h.settle()
            assertTrue(open.keys.any { it.first == SocketManager.TRACE_UPGRADE })
            assertTrue(open.keys.any { it.first == SocketManager.TRACE_CONNECT })
            assertTrue(open.keys.count { it.first.startsWith("socket.io ack") } == 2)
            assertEquals(emptyMap<Pair<String, Int>, Int>(), open.filterValues { it != 0 })
            advance(h, 1.minutes.inWholeSeconds.toInt())
        }

    @Test
    fun aFailedSocketSetupLeavesNothingBehind() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { autoConnect = false }
            val seen = ArrayList<String>()
            val failures = ArrayList<Throwable?>()
            lateinit var orphan: Socket
            lateinit var waiting: Deferred<Result<*>>
            assertThrows(IllegalStateException::class.java) {
                manager.socket("/") {
                    orphan = this
                    on("news") { seen += "orphan" }
                    timeout(90.seconds).emit("a") { failures += it.exceptionOrNull() }
                    waiting = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { runCatching { orphan.emitWithAck("b") } }
                    connect()
                    error("setup")
                }
            }
            h.settle()
            assertTrue(failures.single() is SocketDisconnectedException)
            assertTrue(waiting.isCompleted)
            assertEquals(0, orphan.pendingEmits.value + orphan.pendingAcknowledgements.value)
            // Neither can it be brought back, nor does it hear what the socket created next receives.
            orphan.connect()
            val socket = manager.socket("/") { on("news") { seen += "socket" } }
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
            assertFalse(orphan.connected)
            h.server
                .namespace("/")
                .clients
                .single()
                .emit("news")
            h.settle()
            assertEquals(listOf("socket"), seen)
        }

    @Test
    fun ioClosesTheConnectionItCreatedWhenTheSetupFails() =
        runClientTest {
            val h = clientHarness()
            for (forceNew in listOf(true, false)) {
                val managers = ArrayList<SocketManager>()
                val options =
                    SocketManagerOptions {
                        this.forceNew = forceNew
                        dispatcher = StandardTestDispatcher(testScheduler)
                        timeSource = testScheduler.timeSource
                        clients = h.server.clients
                        plugins +=
                            SocketManagerPlugin {
                                managers += it
                                Cancellable { error("a plugin that fails to stop") }
                            }
                    }
                assertThrows(IllegalStateException::class.java) { SocketIO.io("http://setup.test", options) { error("setup") } }
                h.settle()
                assertTrue(managers.single().executor.isShutdown, "forceNew=$forceNew")
            }
        }

    @Test
    fun reconnectionTurnedOffDuringAnAttemptCanBeTurnedOnLater() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { randomizationFactor = 0.0 }
            val socket = manager.socket("/")
            h.settle()
            h.server.engine.allowRequest = { 503 }
            // The first attempt is stopped by its own listener, the second one while it is opening.
            var stopAt: Class<out ManagerEvent> = ManagerEvent.ReconnectAttempt::class.java
            manager.on<ManagerEvent> { if (it.javaClass == stopAt) manager.reconnection = false }
            h.killConnection()
            advanceTimeBy(60.seconds)
            h.settle()
            assertTrue(socket.state.value is ConnectionState.Disconnected, socket.state.value.toString())
            stopAt = ManagerEvent.Error::class.java
            manager.reconnection = true
            manager.open()
            h.settle()
            advanceTimeBy(60.seconds)
            h.settle()
            assertFalse(manager.reconnecting)
            // Turned off while the third automatic attempt is opening: the backoff starts over later.
            manager.reconnection = true
            stopAt = ManagerEvent.Ping::class.java
            manager.open()
            h.settle()
            val delays = ArrayList<Int>()
            val counting = manager.on<ManagerEvent.ReconnectAttempt> { delays += it.attempt }
            manager.on<ManagerEvent.ReconnectAttempt> { if (it.attempt == 3) manager.executor.post { manager.reconnection = false } }
            h.server.engine.stall = { delays.size == 3 }
            advanceTimeBy(10.seconds)
            h.settle()
            assertEquals(listOf(1, 2, 3), delays)
            advanceTimeBy(60.seconds)
            h.settle()
            assertFalse(manager.reconnecting)
            assertEquals(0, manager.currentAttempt())
            counting.cancel()
            h.server.engine.stall = { false }
            manager.reconnection = true
            manager.open()
            h.settle()
            assertTrue(manager.reconnecting)
            h.server.engine.allowRequest = { null }
            advanceTimeBy(60.seconds)
            h.settle()
            assertTrue(socket.connected)
        }

    @Test
    fun aFailedAttemptAfterARefusalDoesNotBringBackAnOlderReason() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { reconnection = false }
            val socket = manager.socket("/")
            h.settle()
            h.killConnection()
            assertTrue((socket.state.value as ConnectionState.Disconnected).reason != null)
            h.server.namespace("/").use { FakeSocketIOServer.Refusal("no") }
            socket.connect()
            h.settle()
            assertEquals("Disconnected(null)", socket.state.value.toString())
            h.server.engine.allowRequest = { 503 }
            socket.connect()
            h.settle()
            assertEquals("Disconnected(null)", socket.state.value.toString())
        }
}
