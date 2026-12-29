package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.testing.FakeSocketIOServer
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A manager wired to an in-memory Socket.IO server, entirely on the test scheduler's virtual time. */
internal class ClientHarness(
    val test: TestScope,
    val server: FakeSocketIOServer,
) {
    val managers = ArrayList<SocketManager>()

    fun manager(
        setup: (SocketManager.() -> Unit)? = null,
        uri: String = "http://fake.test",
        block: SocketManagerOptions.Builder.() -> Unit = {},
    ): SocketManager {
        val options =
            SocketManagerOptions {
                dispatcher = StandardTestDispatcher(test.testScheduler)
                timeSource = test.testScheduler.timeSource
                clients = server.clients
                random = Random(42)
                block()
            }
        return SocketManager(uri, options, setup).also { managers.add(it) }
    }

    /** Runs everything due at the current virtual time. */
    fun settle() = test.runCurrent()

    /** Like [settle], and past the pause between leaving a namespace and joining it again. */
    fun settleRejoin() {
        test.advanceTimeBy(SocketManager.REJOIN_PAUSE)
        settle()
    }

    /** Runs [block] on the manager's protocol executor, like code inside a JavaScript callback. */
    fun onExecutor(
        manager: SocketManager,
        block: () -> Unit,
    ) {
        manager.executor.execute(block)
        settle()
    }

    fun close() {
        managers.forEach { it.close() }
        settle()
    }
}

/**
 * Runs [block] with a harness whose managers are always closed afterwards, so
 * a failing assertion cannot leave reconnection timers running on the test
 * scheduler (which would make `runTest` spin instead of reporting the failure).
 */
internal fun runClientTest(block: suspend TestScope.() -> Unit) =
    kotlinx.coroutines.test.runTest {
        try {
            block()
        } finally {
            openHarnesses.get().forEach { it.close() }
            openHarnesses.get().clear()
        }
    }

private val openHarnesses = ThreadLocal.withInitial { ArrayList<ClientHarness>() }

internal fun TestScope.clientHarness(
    pingInterval: Duration = 25.seconds,
    pingTimeout: Duration = 20.seconds,
    recovery: Boolean = false,
    heartbeat: Boolean = true,
    upgrades: List<String> = listOf("websocket"),
    configure: FakeSocketIOServer.() -> Unit = {},
): ClientHarness {
    val server =
        FakeSocketIOServer(backgroundScope, pingInterval, pingTimeout, heartbeat = heartbeat, recovery = recovery, upgrades = upgrades)
    server.namespace("/").onConnection { client ->
        client.on("echo") { args, ack -> ack?.invoke(args) }
        client.on("hi") { _, _ -> client.emit("hi") }
    }
    server.configure()
    return ClientHarness(this, server).also { openHarnesses.get().add(it) }
}
