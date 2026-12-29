package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.engineio.Cancellable
import io.github.kaeferfreund.socketio.parser.SocketIOPacketType
import io.github.kaeferfreund.socketio.testing.FakeSocketIOServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Calls into the client while it is in the middle of something: from a flow collector that runs in
 * place (`Dispatchers.Unconfined`), from a listener of another namespace, or before the server
 * answered the last request.
 */
class ReentrantCallTest {
    private fun ClientHarness.connects(namespace: String) =
        server.received.count { it.type == SocketIOPacketType.CONNECT && it.nsp == namespace }

    private fun TestScope.later(
        h: ClientHarness,
        seconds: Int = 60,
    ) {
        advanceTimeBy(seconds.seconds)
        h.settle()
    }

    /** Runs [action] inside the call that makes [flow] match, once. */
    private fun <T> TestScope.inPlace(
        flow: StateFlow<T>,
        matches: (T) -> Boolean,
        action: () -> Unit,
    ) = backgroundScope.launch(Dispatchers.Unconfined) {
        flow.first(matches)
        action()
    }

    // ---- Collectors that run in place ---------------------------------------------------------

    @Test
    fun aCollectorCanDisconnectANamespaceThatIsConnecting() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            val socket = manager.socket("/a")
            h.settle()
            socket.disconnect()
            h.settle()
            inPlace(socket.state, { it is ConnectionState.Connecting }) { socket.disconnect() }
            socket.connect()
            h.settle()
            assertFalse(socket.active)
            assertTrue(socket.state.value is ConnectionState.Disconnected)
            assertTrue(
                h.server
                    .namespace("/a")
                    .clients
                    .isEmpty(),
            )
            socket.connect()
            h.settleRejoin()
            assertTrue(socket.connected)
        }

    @Test
    fun aCollectorCanEndAnAttemptThatIsStarting() =
        runClientTest {
            val endings =
                mapOf<String, (SocketManager, Socket) -> Unit>(
                    "disconnect" to { _, socket -> socket.disconnect() },
                    "pause" to { manager, _ -> manager.pause() },
                    "close" to { manager, _ -> manager.close() },
                )
            for ((name, end) in endings) {
                val h = clientHarness()
                h.server.engine.allowRequest = { 503 }
                val manager = h.manager { reconnection = false }
                val socket = manager.socket("/")
                h.settle()
                h.server.engine.allowRequest = { null }
                inPlace(socket.state, { it is ConnectionState.Connecting }) { end(manager, socket) }
                val outcomes = ArrayList<Throwable?>()
                manager.open { outcomes += it }
                h.settle()
                later(h)
                assertEquals(SocketManager.ManagerState.CLOSED, manager.readyState, name)
                assertTrue(socket.state.value is ConnectionState.Disconnected, name)
                assertTrue(outcomes.single() != null, name)
                assertEquals(0, h.connects("/"), name)
            }
        }

    @Test
    fun aCollectorCanConnectWhenTheTransportOpens() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { autoConnect = false }
            val socket = manager.socket("/")
            inPlace(manager.transportName, { it != null }) { socket.connect() }
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
            assertEquals(1, h.connects("/"))
        }

    @Test
    fun cancellingFromACollectorWithdrawsTheAcknowledgement() =
        runClientTest {
            val h = clientHarness()
            val socket = h.manager().socket("/")
            h.settle()
            val calling = backgroundScope.async(start = CoroutineStart.LAZY) { socket.emitWithAck("never answered") }
            inPlace(socket.pendingAcknowledgements, { it > 0 }) { calling.cancel() }
            calling.start()
            h.settle()
            assertTrue(calling.isCancelled)
            assertEquals(0, socket.pendingAcknowledgements.value)
        }

    @Test
    fun aRetriedEmitThatWasAnsweredSucceedsAlsoWhenACollectorClosesTheManager() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val socket = manager.socket("/", SocketOptions { retries = 1 })
            h.settle()
            val results = ArrayList<String>()
            socket.emit("echo", 7) { result -> results += result.toString() }
            backgroundScope.launch(Dispatchers.Unconfined) {
                socket.pendingAcknowledgements.first { it > 0 }
                socket.pendingAcknowledgements.first { it == 0 }
                manager.close()
            }
            h.settle()
            assertTrue(manager.executor.isShutdown)
            assertEquals(1, results.size)
            assertTrue(results.single().startsWith("Success"), results.single())
        }

    @Test
    fun theInterceptorHearsOfABufferedEmitBeforeItIsDropped() =
        runClientTest {
            for (retry in listOf(0, 1)) {
                val h = clientHarness()
                val manager = h.manager { autoConnect = false }
                val calls = ArrayList<String>()
                val interceptor =
                    object : OutgoingInterceptor {
                        override fun onBuffered(event: OutgoingEvent) {
                            calls += "buffered"
                        }

                        override fun onDropped(
                            event: OutgoingEvent,
                            reason: Throwable?,
                        ) {
                            calls += "dropped"
                        }
                    }
                val socket =
                    manager.socket(
                        "/",
                        SocketOptions {
                            retries = retry
                            outgoingInterceptor = interceptor
                        },
                    )
                inPlace(socket.pendingEmits, { it > 0 }) { manager.close() }
                socket.emit("work")
                h.settle()
                assertEquals(listOf("buffered", "dropped"), calls)
            }
        }

    @Test
    fun aCollectorCanRetryARefusedConnect() =
        runClientTest {
            val h = clientHarness()
            var refuse = true
            h.server.namespace("/").use { if (refuse) FakeSocketIOServer.Refusal("no") else null }
            val manager = h.manager { autoConnect = false }
            val socket = manager.socket("/")
            socket.connect()
            inPlace(socket.state, { it is ConnectionState.Connecting }) {
                inPlace(socket.state, { it is ConnectionState.Disconnected }) {
                    refuse = false
                    h.server.engine.stall = { true }
                    socket.connect()
                }
            }
            h.settle()
            assertEquals(SocketManager.ManagerState.OPENING, manager.readyState)
            assertEquals(ConnectionState.Connecting, socket.state.value)
        }

    // ---- A CONNECT that is given up before its answer -----------------------------------------

    @Test
    fun theNextUserNeverGetsTheSessionOfTheLastOne() =
        runClientTest {
            val h = clientHarness { namespace("/a").onConnection { it.emit("welcome", it.handshake.auth?.get("user")) } }
            val manager = h.manager()
            manager.socket("/")
            h.settle()
            var user = "A"
            val welcomed = ArrayList<String?>()
            val socket =
                manager.socket("/a", SocketOptions { authProvider = AuthProvider { mapOf("user" to user) } }) {
                    on("welcome") { welcomed += it.args.single().string }
                }
            // Runs when the server got the CONNECT of A, before it answers.
            h.server.namespace("/a").use {
                if (user == "A") {
                    user = "B"
                    socket.disconnect()
                    socket.clearRecoveryState()
                    socket.connect()
                }
                null
            }
            h.settleRejoin()
            assertTrue(socket.connected)
            val client =
                h.server
                    .namespace("/a")
                    .clients
                    .single()
            assertEquals("B", client.handshake.auth?.get("user")?.string)
            assertEquals(client.id, socket.id)
            assertEquals(listOf<String?>("B"), welcomed)
        }

    @Test
    fun aSessionNobodyWaitsForIsEndedOnTheServer() =
        runClientTest {
            for (failing in listOf(false, true)) {
                val h = clientHarness { namespace("/a") }
                val manager = h.manager()
                manager.socket("/")
                h.settle()
                var first = true
                lateinit var giveUp: () -> Unit
                h.server.namespace("/a").use {
                    if (first) giveUp()
                    first = false
                    null
                }
                if (failing) {
                    // The setup fails after its CONNECT is out: seen from the executor, both happen in turn.
                    var created: Socket? = null
                    giveUp = { created!!.discard() }
                    created = manager.socket("/a")
                } else {
                    val socket = manager.socket("/a")
                    giveUp = { socket.disconnect() }
                }
                h.settle()
                assertEquals(1, h.connects("/a"))
                assertTrue(
                    h.server
                        .namespace("/a")
                        .clients
                        .isEmpty(),
                )
            }
        }

    @Test
    fun aRefusalOfAGivenUpConnectDoesNotCountForTheNextOne() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            h.settle()
            val socket = manager.socket("/a")
            val errors = ArrayList<Throwable>()
            socket.onConnectError { errors += it }
            var first = true
            h.server.namespace("/a").use {
                if (!first) return@use null
                first = false
                socket.disconnect()
                socket.connect()
                FakeSocketIOServer.Refusal("expired")
            }
            h.settle()
            assertTrue(socket.connected)
            assertTrue(errors.isEmpty())
        }

    @Test
    fun theDisconnectOfTheLastSessionDoesNotStopTheNextOne() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            val socket = manager.socket("/a")
            socket.on("logout") { socket.disconnect().connect() }
            h.settle()
            h.server
                .namespace("/a")
                .clients
                .single()
                .run {
                    emit("logout")
                    disconnect()
                }
            h.settleRejoin()
            assertTrue(socket.connected)
            assertEquals(
                socket.id,
                h.server
                    .namespace("/a")
                    .clients
                    .single()
                    .id,
            )
        }

    // ---- Listeners of another namespace ---------------------------------------------------------

    @Test
    fun aListenerCanDisconnectANamespaceThatIsAboutToConnect() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager { autoConnect = false }
            val main = manager.socket("/", SocketOptions { auth = "not an object" })
            val socket = manager.socket("/a")
            main.onConnectError { if (h.connects("/a") == 0) socket.disconnect() }
            main.connect()
            socket.connect()
            h.settle()
            assertEquals(0, h.connects("/a"))
            assertFalse(socket.active)
            main.disconnect()
            socket.connect()
            h.settle()
            assertTrue(socket.connected)
        }

    @Test
    fun everyNamespaceIsConnectingWhenAListenerOpensTheNextConnection() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            val main = manager.socket("/")
            val other = manager.socket("/a")
            h.settle()
            main.onDisconnect { _, _ ->
                h.server.engine.stall = { true }
                manager.open()
            }
            manager.onNetworkLost()
            h.settle()
            assertEquals(ConnectionState.Connecting, main.state.value)
            assertEquals(ConnectionState.Connecting, other.state.value)
        }

    // ---- The state follows real attempts only -------------------------------------------------

    @Test
    fun aNamespaceIsNotConnectingWhileTheManagerWaits() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            h.settle()
            h.server.engine.allowRequest = { 503 }
            manager.onNetworkLost()
            h.settle()
            assertTrue(manager.reconnecting)
            val waiting = manager.socket("/a")
            h.settle()
            assertTrue(waiting.active)
            assertTrue(waiting.state.value is ConnectionState.Disconnected)
            manager.pause()
            waiting.disconnect().connect()
            h.settle()
            assertTrue(waiting.state.value is ConnectionState.Disconnected)
            h.server.engine.allowRequest = { null }
            manager.resume()
            h.settle()
            assertTrue(waiting.connected)
        }

    // ---- Auth providers -------------------------------------------------------------------------

    @Test
    fun connectDoesNotStartARunningAuthProviderAgain() =
        runClientTest {
            val h = clientHarness { namespace("/a") }
            val manager = h.manager()
            manager.socket("/")
            h.settle()
            var calls = 0
            val provider =
                AuthProvider {
                    calls++
                    delay(1.seconds)
                    null
                }
            val socket = manager.socket("/a", SocketOptions { authProvider = provider })
            h.settle()
            socket.connect()
            later(h, 2)
            assertTrue(socket.connected)
            assertEquals(1, calls)
        }

    @Test
    fun aProviderThatCancelsItselfHasFailed() =
        runClientTest {
            val h = clientHarness()
            val provider =
                AuthProvider {
                    currentCoroutineContext().cancel()
                    awaitCancellation()
                }
            val errors = ArrayList<Throwable>()
            val socket = h.manager().socket("/", SocketOptions { authProvider = provider }) { onConnectError { errors += it } }
            h.settle()
            assertTrue(errors.single() is AuthProviderException)
            assertTrue(socket.state.value is ConnectionState.Disconnected)
        }

    /** Runs in place what one of its own tasks launches, like `Dispatchers.Main.immediate`. */
    private class InPlaceMain(
        private val queue: CoroutineDispatcher,
    ) : MainCoroutineDispatcher() {
        private var running = false

        override val immediate get() = this

        override fun isDispatchNeeded(context: CoroutineContext) = !running

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = queue.dispatch(context) {
            running = true
            try {
                block.run()
            } finally {
                running = false
            }
        }
    }

    @Test
    fun aProviderThatFailsAtOnceOnADispatcherThatRunsInPlaceIsAskedAgain() =
        runClientTest {
            val h = clientHarness { namespace("/admin") }
            var calls = 0
            val provider = AuthProvider { if (++calls == 1) error("no token yet") else mapOf("token" to "t") }
            val manager = h.manager { dispatcher = InPlaceMain(StandardTestDispatcher(testScheduler)) }
            // Keeps the connection open.
            manager.socket("/")
            h.settle()
            val socket = manager.socket("/admin", SocketOptions { authProvider = provider })
            h.settle()
            assertEquals(1, calls)
            assertFalse(socket.connected)
            socket.connect()
            h.settle()
            assertEquals(2, calls)
            assertTrue(socket.connected)
        }

    // ---- Callback order -------------------------------------------------------------------------

    /** Runs a callback in place when it is delivered on its own thread, like `Dispatchers.Main.immediate`. */
    private class ImmediateDispatcher : CoroutineDispatcher() {
        val tasks = LinkedBlockingQueue<Runnable>()
        val worker =
            thread(isDaemon = true) {
                while (true) tasks.take().run()
            }

        override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== worker

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.put(block)
        }
    }

    @Test
    fun aCallbackInPlaceDoesNotOvertakeAWaitingOne() =
        runClientTest {
            val h = clientHarness()
            val callbacks = ImmediateDispatcher()
            val manager = h.manager { callbackDispatcher = callbacks }
            h.settle()
            val order = LinkedBlockingQueue<String>()
            callbacks.tasks.put {
                // The first callback waits behind this task, the second one is delivered on this thread.
                thread { manager.deliver { order.put("first") } }.join()
                manager.deliver { order.put("second") }
            }
            assertEquals("first", order.poll(10, TimeUnit.SECONDS))
            assertEquals("second", order.poll(10, TimeUnit.SECONDS))
        }

    // ---- Failed setups that others depend on ----------------------------------------------------

    @Test
    fun aSocketAnotherThreadAlreadyHasSurvivesAFailedSetup() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val inSetup = CountDownLatch(1)
            val taken = CountDownLatch(1)
            var failure: Throwable? = null
            val creating =
                thread {
                    failure =
                        runCatching {
                            manager.socket("/") {
                                inSetup.countDown()
                                taken.await(10, TimeUnit.SECONDS)
                                error("setup")
                            }
                        }.exceptionOrNull()
                }
            assertTrue(inSetup.await(10, TimeUnit.SECONDS))
            val socket = manager.socket("/")
            taken.countDown()
            creating.join()
            h.settle()
            assertTrue(failure is IllegalStateException)
            assertTrue(socket.connected)
            assertSame(socket, manager.sockets["/"])
        }

    @Test
    fun ioClosesASharedConnectionWhenEverySetupFails() =
        runClientTest {
            val h = clientHarness()
            val managers = ArrayList<SocketManager>()
            val options =
                SocketManagerOptions {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    timeSource = testScheduler.timeSource
                    clients = h.server.clients
                    plugins +=
                        SocketManagerPlugin {
                            managers += it
                            Cancellable.NONE
                        }
                }
            var inner: Throwable? = null
            assertThrows(IllegalStateException::class.java) {
                SocketIO.io("http://shared-setup.test/a", options) {
                    inner = runCatching { SocketIO.io("http://shared-setup.test/b", options) { error("inner") } }.exceptionOrNull()
                    assertFalse(managers.single().isClosed)
                    error("outer")
                }
            }
            h.settle()
            assertEquals("inner", inner?.message)
            assertTrue(managers.single().isClosed)
            // The next call gets a new connection, which works.
            val socket = SocketIO.io("http://shared-setup.test/", options)
            h.settle()
            assertTrue(socket.connected)
            assertNull(managers.first().transportName.value)
            managers.last().close()
            h.settle()
        }

    // ---- connect() from a disconnect listener -----------------------------------------------

    @Test
    fun aDisconnectListenerCanConnectAgainWhileTheManagerDisconnects() =
        runClientTest {
            for (others in listOf(emptyList(), listOf("/"), listOf("/b"), listOf("/", "/b"))) {
                val h = clientHarness { listOf("/a", "/b").forEach { namespace(it) } }
                val manager = h.manager()
                val before = if ("/" in others) listOf(manager.socket("/")) else emptyList()
                val socket = manager.socket("/a")
                val all = before + if ("/b" in others) listOf(manager.socket("/b")) else emptyList()
                h.settle()
                assertTrue(socket.connected && all.all { it.connected })
                var again = true
                socket.onDisconnect { _, _ -> if (again) socket.connect().also { again = false } }
                manager.disconnect()
                advanceTimeBy(1.seconds)
                h.settle()
                assertTrue(socket.connected, "with $others")
                assertTrue(all.none { it.active })
                assertEquals(2, h.server.engine.sessions.size)
                manager.disconnect()
                advanceTimeBy(10.seconds)
                h.settle()
                assertFalse(socket.active || socket.connected)
                assertEquals(0, h.server.engine.sessions.values.count { it.isOpen })
            }
        }
}
