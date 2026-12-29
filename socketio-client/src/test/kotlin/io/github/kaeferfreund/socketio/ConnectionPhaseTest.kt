package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.engineio.Cancellable
import io.github.kaeferfreund.socketio.engineio.EngineSocket
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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

    @Test
    fun aServerThatClosesInsteadOfAHandshakeIsAFailedAttempt() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { transports = listOf("websocket") }
            val attach = h.server.engine.onConnection
            h.server.engine.onConnection = { it.close() }
            val socket = manager.socket("/")
            h.settle()
            assertFalse(socket.connected)
            h.server.engine.onConnection = attach
            advance(h, 3)
            assertTrue(socket.connected)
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

    @Test
    fun aRefusalOfASecondConnectKeepsTheConnectedNamespace() =
        runClientTest {
            val h = clientHarness()
            var connects = 0
            h.server.engine.onConnection = { session ->
                session.onMessage = { session.send(if (++connects == 1) """0{"sid":"first"}""" else """4{"message":"one is enough"}""") }
            }
            val manager = h.manager { autoConnect = false }
            val socket = manager.socket("/")
            manager.open()
            h.settle()
            h.onExecutor(manager) {
                socket.connect()
                socket.disconnect()
            }
            connects = 0
            manager.open()
            h.settle()
            val errors = ArrayList<Throwable>()
            socket.onConnectError { errors += it }
            h.onExecutor(manager) {
                socket.connect()
                socket.connect()
            }
            assertEquals(2, connects)
            assertTrue(socket.connected)
            assertTrue(socket.active)
            assertEquals(emptyList<Throwable>(), errors)
            // Still a working socket: it can leave and come back.
            socket.disconnect()
            h.settle()
            assertFalse(socket.connected)
            connects = 0
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
        }

    // ---- Waiting to reconnect ---------------------------------------------------------------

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
}
