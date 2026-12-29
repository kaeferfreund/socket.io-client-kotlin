package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.parser.SocketIOPacketType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** An emit or event belongs to one session, is reported truthfully, and is sent once. */
class EmitLifecycleTest {
    private class Recorder : OutgoingInterceptor {
        val calls = ArrayList<String>()

        override fun onBuffered(event: OutgoingEvent) {
            calls += "buffered ${event.name}"
        }

        override fun onSent(event: OutgoingEvent) {
            calls += "sent ${event.name}"
        }

        override fun onDropped(
            event: OutgoingEvent,
            reason: Throwable?,
        ) {
            calls += "dropped ${event.name}"
        }
    }

    private fun ClientHarness.sentEvents() = server.received.filter { it.type == SocketIOPacketType.EVENT }

    // ---- Several packets in one polling response ----------------------------------------------

    @Test
    fun anAcknowledgementAndEventBeforeACloseInTheSameResponseStillArrive() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val socket = h.manager().socket("/")
            val log = ArrayList<String>()
            socket.on("news") { log += "news in ${socket.id}" }
            socket.onDisconnect { _, _ -> log += "disconnect" }
            h.settle()
            val first = socket.id
            var reply: Result<*>? = null
            h.server.engine.stall = { it.method == "POST" }
            socket.timeout(5.seconds).emit("work") { reply = it }
            h.settle()
            h.server.engine.stall = { false }
            val session =
                h.server.engine.sessions.values
                    .last()
            session.send("""2["filler"]""")
            session.send("""2["news"]""")
            session.send("""30["ok"]""")
            session.close()
            h.settle()
            assertEquals(listOf("news in $first", "disconnect"), log)
            assertTrue(reply!!.isSuccess)
            advanceTimeBy(3000)
            h.settle()
            assertTrue(socket.connected)
            assertEquals(2, log.size)
        }

    @Test
    fun anEventBehindOneWhoseListenerReconnectsStaysOutOfTheNewSession() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val socket = h.manager().socket("/")
            val orders = ArrayList<String?>()
            socket.on("logout") { socket.disconnect().connect() }
            socket.on("order") {
                orders += socket.id
                it.ack?.send("done")
            }
            h.settle()
            val session =
                h.server.engine.sessions.values
                    .last()
            session.send("""2["filler"]""")
            session.send("""2["logout"]""")
            session.send("""27["order"]""")
            h.settle()
            assertTrue(socket.connected)
            assertEquals(emptyList<String?>(), orders)
            assertEquals(0, h.server.received.count { it.type == SocketIOPacketType.ACK })
        }

    // ---- Retries --------------------------------------------------------------------------------

    @Test
    fun anEmitAfterASleepIsSentOnceWithRetries() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val clock = TestTimeSource()
            val recorder = Recorder()
            val socket =
                h.manager { timeSource = clock }.socket(
                    "/",
                    SocketOptions {
                        retries = 1
                        outgoingInterceptor = recorder
                    },
                )
            h.settle()
            clock += 46.seconds
            var replies = 0
            socket.emit("echo", "once") { replies++ }
            h.settle()
            advanceTimeBy(3000)
            h.settle()
            assertTrue(socket.connected)
            assertEquals(1, h.sentEvents().size)
            assertEquals(1, replies)
            assertEquals(0, socket.pendingEmits.value)
            assertEquals(0, socket.pendingAcknowledgements.value)
            assertEquals(listOf("buffered echo", "sent echo"), recorder.calls)
        }

    @Test
    fun emitsFromConnectAndReplayListenersAreSentOnceWithRetries() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val attach = h.server.engine.onConnection
            h.server.engine.onConnection = { session ->
                attach(session)
                session.send("""2["replay"]""")
            }
            val socket =
                h.manager().socket("/", SocketOptions { retries = 3 }) {
                    on("replay") { emit("echo", "from replay") }
                    onConnect { emit("echo", "from connect") }
                }
            h.settle()
            assertEquals(listOf("from replay", "from connect"), h.sentEvents().map { it.data!!.array!![1].string })
            assertEquals(0, socket.pendingEmits.value)
        }

    @Test
    fun theInterceptorSeesQueuedEmitsBufferedAndDropped() =
        runClientTest {
            val h = clientHarness()
            val recorder = Recorder()
            val manager = h.manager { autoConnect = false }
            val socket =
                manager.socket(
                    "/",
                    SocketOptions {
                        retries = 3
                        outgoingInterceptor = recorder
                    },
                )
            socket.emit("a")
            socket.emit("b")
            h.settle()
            assertEquals(listOf("buffered a", "buffered b"), recorder.calls)
            socket.clearRecoveryState()
            h.settle()
            assertEquals(listOf("dropped a", "dropped b"), recorder.calls.drop(2))
        }

    // ---- Listeners that disconnect ----------------------------------------------------------------

    @Test
    fun disconnectingWhileTheBufferIsSentKeepsTheRestForTheNextConnection() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val recorder = Recorder()
            val socket = h.manager { autoConnect = false }.socket("/", SocketOptions { outgoingInterceptor = recorder })
            val log = ArrayList<String>()
            var leave = true
            socket.onConnect { log += "connect" }
            socket.onDisconnect { _, _ -> log += "disconnect" }
            socket.onAnyOutgoing { name, _ -> if (name == "b" && leave) socket.disconnect() }
            for (name in listOf("a", "b", "c")) socket.emit(name)
            val reply = backgroundScope.async { socket.emitWithAck("echo", 1) }
            h.settle()
            recorder.calls.clear()
            socket.connect()
            h.settle()
            assertEquals(listOf("sent a"), recorder.calls)
            assertEquals(3, socket.pendingEmits.value)
            assertEquals(listOf("disconnect"), log)

            leave = false
            socket.connect()
            h.settle()
            assertEquals(listOf("sent a", "sent b", "sent c", "sent echo"), recorder.calls)
            assertEquals(listOf("a", "b", "c", "echo"), h.sentEvents().map { it.data!!.array!![0].string })
            assertEquals(listOf("disconnect", "connect"), log)
            assertTrue(reply.isCompleted)
        }

    @Test
    fun clearingWhileTheBufferIsSentDropsTheRest() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val recorder = Recorder()
            val socket = h.manager { autoConnect = false }.socket("/", SocketOptions { outgoingInterceptor = recorder })
            socket.onAnyOutgoing { name, _ -> if (name == "a") socket.clearRecoveryState() }
            socket.emit("a")
            socket.emit("b")
            socket.connect()
            h.settle()
            assertEquals(listOf("dropped a", "dropped b"), recorder.calls.drop(2))
            assertEquals(0, h.sentEvents().size)
            assertTrue(socket.connected)
        }

    @Test
    fun anEmitWhoseOutgoingListenerDisconnectsIsNotReportedAsSent() =
        runClientTest {
            val h = clientHarness()
            val recorder = Recorder()
            val socket = h.manager().socket("/", SocketOptions { outgoingInterceptor = recorder })
            h.settle()
            socket.onAnyOutgoing { _, _ -> socket.disconnect() }
            var reply: Result<*>? = null
            socket.timeout(5.seconds).emit("x") { reply = it }
            h.settle()
            assertEquals(listOf("dropped x"), recorder.calls)
            assertTrue(reply!!.exceptionOrNull() is SocketDisconnectedException)
        }

    // ---- Acknowledgements ---------------------------------------------------------------------

    @Test
    fun anUnsupportedArgumentLeavesTheAcknowledgementUnanswered() =
        runClientTest {
            val h = clientHarness()
            val socket = h.manager().socket("/")
            socket.on("ask") { event ->
                assertThrows(IllegalArgumentException::class.java) { event.ack!!.send(Any()) }
                assertFalse(event.ack!!.isSent)
                event.ack!!.send("ok")
                event.ack!!.send("again")
            }
            h.settle()
            h.server.engine.sessions.values
                .last()
                .send("""29["ask"]""")
            h.settle()
            val answers = h.server.received.filter { it.type == SocketIOPacketType.ACK }
            assertEquals(listOf("ok"), answers.map { it.data!!.array!!.single().string })
        }

    @Test
    fun theSendBufferKeepsItsOrderAndSizeWhenEmitsAreWithdrawn() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList())
            val socket =
                h
                    .manager {
                        autoConnect = false
                        bufferLimits = SocketBufferLimits(maxSendBufferBytes = 60)
                    }.socket("/")
            // 10 bytes each: a five-letter word, two bytes per character.
            val cancelled = backgroundScope.async { socket.emitWithAck("two22") }
            socket.emit("one11")
            socket.timeout(1.seconds).emit("three") { }
            socket.emit("four4")
            h.settle()
            assertEquals(4, socket.pendingEmits.value)
            cancelled.cancel()
            advanceTimeBy(1500)
            h.settle()
            assertEquals(listOf("one11", "four4"), socket.sendBufferSnapshot().map { it.name })
            repeat(4) { socket.emit("fill$it") }
            h.settle()
            assertEquals(6, socket.pendingEmits.value)
            socket.emit("no go")
            h.settle()
            assertEquals(6, socket.pendingEmits.value)
            socket.connect()
            h.settle()
            assertEquals(listOf("one11", "four4", "fill0", "fill1", "fill2", "fill3"), h.sentEvents().map { it.data!!.array!![0].string })
        }

    // ---- Threads --------------------------------------------------------------------------------

    @Test
    fun callbacksKeepTheirOrderOnADispatcherWithSeveralThreads() =
        runClientTest {
            val h = clientHarness()
            assertInOrder(h, h.manager { callbackDispatcher = Dispatchers.Default }.socket("/"))
        }

    private fun assertInOrder(
        h: ClientHarness,
        socket: Socket,
    ) {
        h.settle()
        val count = 5_000
        val done = CountDownLatch(count)
        val seen = ArrayList<Long>(count)
        val running = AtomicInteger()
        val overlaps = AtomicInteger()
        socket.on("n") {
            if (running.incrementAndGet() != 1) overlaps.incrementAndGet()
            synchronized(seen) { seen += it[0]!!.long!! }
            running.decrementAndGet()
            done.countDown()
        }
        val session =
            h.server.engine.sessions.values
                .last()
        repeat(count) { session.send("""2["n",$it]""") }
        h.settle()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertEquals(0, overlaps.get())
        assertEquals(List(count) { it.toLong() }, seen)
    }

    @Test
    fun removingAllListenersOfAnEventFromTwoThreadsLeavesTheOthers() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager { autoConnect = false }
            val socket = manager.socket("/")
            repeat(50) {
                repeat(100) {
                    socket.on("del") { }
                    socket.on("keep") { }
                    manager.on<ManagerEvent.Open> { }
                    manager.on<ManagerEvent.Ping> { }
                }
                val start = CountDownLatch(1)
                val failures = AtomicInteger()
                val remove = {
                    start.await()
                    runCatching {
                        socket.off("del")
                        manager.removeAllListeners(ManagerEvent.Open::class.java)
                    }.onFailure { failures.incrementAndGet() }
                }
                val threads = List(2) { thread { remove() } }
                start.countDown()
                threads.forEach { it.join() }
                assertEquals(0, failures.get())
                assertFalse(socket.hasListeners("del"))
                assertEquals(100, socket.listeners("keep").size)
                assertEquals(100, manager.listeners(ManagerEvent.Ping::class.java).size)
                socket.removeAllListeners()
                manager.removeAllListeners()
            }
        }

    @Test
    fun manyBufferedEmitsExpireInLinearTime() =
        runClientTest {
            val h = clientHarness()
            val socket = h.manager { autoConnect = false }.socket("/")
            var failed = 0
            repeat(100_000) { socket.timeout(10.milliseconds).emit("x") { failed++ } }
            h.settle()
            assertEquals(100_000, socket.pendingEmits.value)
            // About half a minute when every one of them searches the whole buffer, a fraction of a second otherwise.
            val start = System.nanoTime()
            advanceTimeBy(20)
            h.settle()
            val millis = (System.nanoTime() - start) / 1_000_000
            assertEquals(100_000, failed)
            assertEquals(0, socket.pendingEmits.value)
            assertTrue(millis < 10_000, "took $millis ms")
        }

    @Test
    fun aQueuedEmitThatNeverReachedTheConnectionIsReportedAsDropped() =
        runClientTest {
            for (stop in listOf<(Socket) -> Unit>({ it.disconnect() }, { it.clearRecoveryState() })) {
                val h = clientHarness()
                val manager = h.manager()
                val recorder = Recorder()
                val socket =
                    manager.socket(
                        "/",
                        SocketOptions {
                            retries = 2
                            outgoingInterceptor = recorder
                        },
                    )
                h.settle()
                socket.onAnyOutgoing { _, _ -> stop(socket) }
                socket.emit("pay") { recorder.calls += if (it.isFailure) "failed" else "answered" }
                h.settle()
                manager.close()
                h.settle()
                assertEquals(listOf("dropped pay", "failed"), recorder.calls)
                assertTrue(h.sentEvents().isEmpty())
            }
        }

    /** Runs in place on its own threads, like a dispatcher around an application's thread pool. */
    private class PoolDispatcher : CoroutineDispatcher() {
        val pool: ExecutorService = Executors.newFixedThreadPool(4)
        private val onPool = ThreadLocal<Boolean>()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = onPool.get() != true

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = pool.execute {
            onPool.set(true)
            block.run()
        }
    }

    @Test
    fun callbacksKeepTheirOrderWhenTheManagerWasCreatedOnTheirDispatcher() =
        runClientTest {
            val h = clientHarness()
            val callbacks = PoolDispatcher()
            lateinit var manager: SocketManager
            val created = CountDownLatch(1)
            callbacks.dispatch(coroutineContext) {
                manager = h.manager { callbackDispatcher = callbacks }
                created.countDown()
            }
            assertTrue(created.await(10, TimeUnit.SECONDS))
            assertInOrder(h, manager.socket("/"))
            callbacks.pool.shutdown()
        }

    @Test
    fun anEventOfTheOldSessionStaysOutOfTheNewOneBesideAnotherNamespace() =
        runClientTest {
            val h = clientHarness(upgrades = emptyList()) { namespace("/other") }
            val manager = h.manager()
            val socket = manager.socket("/")
            val other = manager.socket("/other")
            val seen = ArrayList<String?>()
            socket.on("logout") { socket.disconnect().connect() }
            socket.on("order") { seen += socket.id }
            h.settle()
            val session =
                h.server.engine.sessions.values
                    .single()
            session.send("""2["logout"]""")
            session.send("""2["order"]""")
            session.send("""2["order"]""")
            h.settleRejoin()
            assertTrue(socket.connected && other.connected)
            assertEquals(emptyList<String>(), seen)
            session.send("""2["order"]""")
            h.settle()
            assertEquals(listOf(socket.id), seen)
        }

    @Test
    fun aCollectorThatDisconnectsDuringAnEmitTakesEffectAfterIt() =
        runClientTest {
            for (retry in listOf(0, 1)) {
                val h = clientHarness { namespace("/other") }
                val manager = h.manager()
                val socket = manager.socket("/", SocketOptions { retries = retry })
                manager.socket("/other")
                h.settle()
                backgroundScope.launch(Dispatchers.Unconfined) {
                    socket.pendingAcknowledgements.first { it > 0 }
                    socket.disconnect()
                }
                val failures = ArrayList<Throwable?>()
                socket.timeout(5.seconds).emit("work") { failures += it.exceptionOrNull() }
                h.settle()
                assertFalse(socket.connected)
                assertEquals(1, h.sentEvents().size)
                socket.connect()
                h.settleRejoin()
                // With retries, the interrupted try is repeated once.
                assertEquals(1 + retry, h.sentEvents().size)
                manager.close()
                h.settle()
                assertTrue(failures.single() is SocketDisconnectedException)
            }
        }

    // ---- clearRecoveryState() and emits of another thread -----------------------------------

    @Test
    fun anEmitMadeBeforeTheRecoveryStateWasClearedStaysOutOfTheNextSession() =
        runClientTest {
            for (retry in listOf(0, 2)) {
                val h = clientHarness { namespace("/a") }
                val manager = h.manager()
                manager.socket("/")
                val socket = manager.socket("/a", SocketOptions { retries = retry })
                h.settle()
                val failures = ArrayList<Throwable?>()
                val received = ArrayList<String>()
                h.server.namespace("/a").onConnection { client ->
                    for (name in listOf("old", "new")) client.on(name) { _, ack -> received += name.also { ack?.invoke(emptyList()) } }
                }
                h.onExecutor(manager) {
                    thread { socket.timeout(5.seconds).emit("old") { failures += it.exceptionOrNull() } }.join()
                    socket.disconnect()
                    socket.clearRecoveryState()
                    socket.connect()
                    thread { socket.timeout(5.seconds).emit("new") { failures += it.exceptionOrNull() } }.join()
                }
                advanceTimeBy(1.seconds)
                h.settle()
                assertTrue(socket.connected)
                assertEquals(listOf("new"), received, "with $retry retries")
                assertEquals(2, failures.size)
                assertTrue(failures[0] is SocketDisconnectedException)
                assertEquals(null, failures[1])
            }
        }

    @Test
    fun anEmitThatGoesOutAtOnceIsNotAffectedByClearingTheRecoveryState() =
        runClientTest {
            val h = clientHarness()
            val manager = h.manager()
            val socket = manager.socket("/")
            h.settle()
            var answered = 0
            h.onExecutor(manager) {
                thread { socket.emit("echo", "x") { if (it.isSuccess) answered++ } }.join()
                socket.clearRecoveryState()
            }
            // Made before the call, on the same thread.
            socket.emit("echo", "y") { if (it.isSuccess) answered++ }
            socket.clearRecoveryState()
            h.settle()
            assertEquals(2, answered)
        }
}
