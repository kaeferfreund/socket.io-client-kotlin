package io.github.kaeferfreund.socketio.android

import android.app.Application
import android.content.ComponentCallbacks2
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import io.github.kaeferfreund.socketio.DisconnectReason
import io.github.kaeferfreund.socketio.SocketManager
import io.github.kaeferfreund.socketio.SocketManagerOptions
import io.github.kaeferfreund.socketio.engineio.LogLevel
import io.github.kaeferfreund.socketio.parser.SocketIOJson
import io.github.kaeferfreund.socketio.parser.SocketIOValue
import io.github.kaeferfreund.socketio.testing.FakeSocketIOServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSystemClock
import java.io.StringReader
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The Android integration under Robolectric: network callbacks, lifecycle, logging and adapters. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AndroidIntegrationTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    private val managers = ArrayList<SocketManager>()

    /** Always closes the managers, so a failed assertion cannot leave reconnect timers running on the test scheduler. */
    private fun guarded(block: suspend TestScope.() -> Unit) =
        runTest {
            try {
                block()
            } finally {
                managers.forEach(SocketManager::close)
                managers.clear()
                runCurrent()
            }
        }

    private fun TestScope.manager(
        server: FakeSocketIOServer,
        android: AndroidSocketOptions.() -> Unit = {},
        setup: SocketManager.() -> Unit = {},
    ): SocketManager =
        SocketManager(
            "http://fake.test",
            SocketManagerOptions {
                android(context) {
                    mainThreadCallbacks = false
                    android()
                }
                // After android(): the in-memory server replaces the OkHttp stack, and the
                // test scheduler replaces the elapsed-realtime clock.
                clients = server.clients
                dispatcher = StandardTestDispatcher(testScheduler)
                timeSource = testScheduler.timeSource
                reconnectionDelay = 5.seconds
                randomizationFactor = 0.0
            },
            setup,
        ).also { managers += it }

    private fun connectivity(): ConnectivityManager = context.getSystemService(ConnectivityManager::class.java)

    private fun networkCallbacks() = shadowOf(connectivity()).networkCallbacks

    @Test
    fun losingTheNetworkClosesAtOnceAndItsReturnReconnectsWithoutBackoff() =
        guarded {
            val server = FakeSocketIOServer(backgroundScope)
            val reasons = ArrayList<DisconnectReason>()
            val manager = manager(server)
            val socket = manager.socket("/") { onDisconnect { reason, _ -> reasons += reason } }
            runCurrent()
            assertTrue(socket.connected)
            val callback = networkCallbacks().single()
            val active = connectivity().activeNetwork!!
            callback.onLost(active)
            runCurrent()
            assertEquals(listOf(DisconnectReason.TRANSPORT_CLOSE), reasons)
            assertEquals(false, manager.networkStatus!!.value.available)
            // Offline: the backoff delay passes without an attempt.
            advanceTimeBy(30.seconds)
            assertFalse(socket.connected)
            assertEquals(1, server.engine.sessions.size)
            // Back online: reconnect immediately.
            callback.onAvailable(active)
            runCurrent()
            assertTrue(socket.connected)
            assertEquals(2, server.engine.sessions.size)
            manager.close()
            runCurrent()
            assertTrue(networkCallbacks().isEmpty())
        }

    @Test
    fun aNewDefaultNetworkMovesTheConnection() =
        guarded {
            val server = FakeSocketIOServer(backgroundScope)
            val manager = manager(server)
            val socket = manager.socket("/")
            runCurrent()
            val callback = networkCallbacks().single()
            callback.onAvailable(ShadowNetwork.newInstance(4711))
            runCurrent()
            // Dropped on the old network and reconnected at once on the new one.
            assertTrue(socket.connected)
            assertEquals(2, server.engine.sessions.size)
            assertFalse(server.engine.sessions.values.first().isOpen)
            manager.close()
            runCurrent()
        }

    @Test
    fun theBackgroundPolicyPausesAndResumesTheConnection() =
        guarded {
            val server = FakeSocketIOServer(backgroundScope)
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val manager =
                SocketManager(
                    "http://fake.test",
                    SocketManagerOptions {
                        clients = server.clients
                        dispatcher = StandardTestDispatcher(testScheduler)
                        timeSource = testScheduler.timeSource
                        plugins += BackgroundPolicyPlugin(BackgroundPolicy.DisconnectAfter(30.seconds)) { lifecycle }
                    },
                ).also { managers += it }
            val socket = manager.socket("/")
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(socket.connected)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29))
            runCurrent()
            assertTrue(socket.connected)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            runCurrent()
            assertFalse(socket.connected)
            assertTrue(manager.isPaused)
            // No reconnection while paused.
            advanceTimeBy(60.seconds)
            assertFalse(socket.connected)
            assertTrue(socket.active)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            runCurrent()
            assertTrue(socket.connected)
            manager.close()
            runCurrent()
        }

    @Test
    fun comingBackBeforeTheDelayKeepsTheConnection() =
        guarded {
            val server = FakeSocketIOServer(backgroundScope)
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val manager =
                SocketManager(
                    "http://fake.test",
                    SocketManagerOptions {
                        clients = server.clients
                        dispatcher = StandardTestDispatcher(testScheduler)
                        timeSource = testScheduler.timeSource
                        plugins += BackgroundPolicyPlugin(BackgroundPolicy.DisconnectAfter(30.seconds)) { lifecycle }
                    },
                ).also { managers += it }
            val socket = manager.socket("/")
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
            runCurrent()
            assertTrue(socket.connected)
            assertEquals(1, server.engine.sessions.size)
            manager.close()
            runCurrent()
        }

    @Test
    fun theLoggerIsGatedByIsLoggable() {
        ShadowLog.clear()
        val logger = AndroidLogger("SocketIOTest")
        ShadowLog.setLoggable("SocketIOTest", Log.WARN)
        assertFalse(logger.isLoggable(LogLevel.DEBUG))
        assertTrue(logger.isLoggable(LogLevel.ERROR))
        logger.log(LogLevel.ERROR, "engine", "boom")
        val entry = ShadowLog.getLogsForTag("SocketIOTest").single()
        assertEquals(Log.ERROR, entry.type)
        assertEquals("[engine] boom", entry.msg)
    }

    @Test
    fun theElapsedRealtimeClockKeepsCountingInSleep() {
        val mark = ElapsedRealtimeTimeSource.markNow()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        assertEquals(5 * 60, mark.elapsedNow().inWholeSeconds)
    }

    @Test
    fun convertsBetweenOrgJsonAndSocketIOValues() {
        val json = JSONObject("{\"a\":1,\"b\":[true,null,\"x\",2.5],\"c\":{\"d\":\"e\"}}")
        val value = json.toSocketIOValue()
        assertEquals(SocketIOValue.of(mapOf("a" to 1, "b" to listOf(true, null, "x", 2.5), "c" to mapOf("d" to "e"))), value)
        assertEquals(json.toString(), value.toJSONObject().toString())
        assertEquals(SocketIOValue.arrayOf(1, "two"), JSONArray("[1,\"two\"]").toSocketIOValue())
    }

    @Test
    fun convertsDeepPayloadsToAndFromOrgJsonWithoutRecursion() {
        val depth = 50_000
        val value = SocketIOValue.Array(listOf(SocketIOJson.parse("[".repeat(depth) + "{\"k\":1}" + "]".repeat(depth))))
        var node = value.toJson()
        var levels = 0
        while (node is JSONArray) {
            node = node.get(0)
            levels++
        }
        assertEquals(depth + 1, levels)
        assertEquals(1, (node as JSONObject).getInt("k"))
        assertEquals(value, fromJson(value.toJson()))
    }

    @Test
    fun streamsLargeAndDeepJsonWithJsonReader() {
        val depth = 10_000
        val text = "[".repeat(depth) + "\"x\"" + "]".repeat(depth)
        var value = readSocketIOValue(StringReader(text))
        repeat(depth) { value = value.array!!.single() }
        assertEquals("x", value.string)
        assertEquals(SocketIOValue.of(mapOf("n" to 12345678901L, "d" to 0.5)), readSocketIOValue(StringReader("{\"n\":12345678901,\"d\":0.5}")))
    }

    @Test
    fun savesAndRestoresTheConfiguration() {
        val config = SavedSocketConfig("https://example.com", "/io", listOf("websocket"), mapOf("v" to "3"), mapOf("X-App" to "android"), listOf("/", "/chat"))
        val restored = SavedSocketConfig.fromBundle(Bundle(config.toBundle()))!!
        assertEquals(config.uri, restored.uri)
        assertEquals(config.path, restored.path)
        assertEquals(config.transports, restored.transports)
        assertEquals(config.query, restored.query)
        assertEquals(config.extraHeaders, restored.extraHeaders)
        assertEquals(config.namespaces, restored.namespaces)
        assertNull(SavedSocketConfig.fromBundle(Bundle()))
        val options = SocketManagerOptions { restored.applyTo(this) }
        assertEquals("/io", options.engine.path)
    }

    @Test
    fun trimMemoryReleasesIdleConnections() {
        val server = mockwebserver3.MockWebServer()
        server.start()
        try {
            server.enqueue(mockwebserver3.MockResponse.Builder().body("ok").build())
            val client = okhttp3.OkHttpClient()
            client.newCall(okhttp3.Request.Builder().url(server.url("/")).build()).execute().use { it.body.string() }
            assertEquals(1, client.connectionPool.idleConnectionCount())
            val manager = SocketManager("http://fake.test", SocketManagerOptions { autoConnect = false })
            val handle = TrimMemoryPlugin(context, client).attach(manager)
            @Suppress("DEPRECATION")
            context.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            assertEquals(0, client.connectionPool.idleConnectionCount())
            handle.cancel()
            manager.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun theAndroidOptionsConfigureTheManager() {
        val options =
            SocketManagerOptions {
                android(context) {
                    tracing = true
                    trafficStatsTag = 0x5001
                    backgroundPolicy = BackgroundPolicy.DisconnectImmediately
                }
            }
        assertEquals(ElapsedRealtimeTimeSource, options.timeSource)
        assertNotNull(options.callbackDispatcher)
        assertTrue(options.logger is AndroidLogger)
        assertEquals(AndroidTracer, options.tracer)
        assertEquals(3, options.plugins.size)
        assertTrue(options.engine.clients?.http is io.github.kaeferfreund.socketio.okhttp.OkHttpEngineClients)
    }

    @Test
    fun theKeyChainKeyManagerOnlyServesItsAlias() {
        val keyManager = KeyChainKeyManager(context, "client")
        assertEquals("client", keyManager.chooseClientAlias(arrayOf("RSA"), null, null))
        assertEquals(listOf("client"), keyManager.getClientAliases("RSA", null).toList())
        assertNull(keyManager.getCertificateChain("other"))
        assertNull(keyManager.getPrivateKey("other"))
        assertNull(keyManager.getServerAliases("RSA", null))
    }

    @Test
    fun aKeyChainFailureEndsTheHandshakeWithoutACertificateInsteadOfThrowing() {
        val keyManager =
            KeyChainKeyManager(
                context,
                "client",
                readChain = { _, _ -> throw android.security.KeyChainException("key invalidated") },
                readKey = { _, _ -> throw InterruptedException() },
            )
        assertNull(keyManager.getCertificateChain("client"))
        assertNull(keyManager.getPrivateKey("client"))
        assertTrue(Thread.interrupted())
    }

    @Test
    fun theBackgroundPolicyAppliesToAManagerCreatedInTheBackground() =
        guarded {
            val server = FakeSocketIOServer(backgroundScope)
            val lifecycle = TestLifecycleOwner(Lifecycle.State.CREATED)
            val manager =
                SocketManager(
                    "http://fake.test",
                    SocketManagerOptions {
                        clients = server.clients
                        dispatcher = StandardTestDispatcher(testScheduler)
                        timeSource = testScheduler.timeSource
                        plugins += BackgroundPolicyPlugin(BackgroundPolicy.DisconnectImmediately) { lifecycle }
                    },
                ).also { managers += it }
            val socket = manager.socket("/")
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            assertTrue(manager.isPaused)
            assertFalse(socket.connected)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            runCurrent()
            assertTrue(socket.connected)
            manager.close()
            runCurrent()
        }

    @Test
    fun anInfiniteBackgroundDelayNeverPauses() =
        guarded {
            val server = FakeSocketIOServer(backgroundScope)
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val manager =
                SocketManager(
                    "http://fake.test",
                    SocketManagerOptions {
                        clients = server.clients
                        dispatcher = StandardTestDispatcher(testScheduler)
                        timeSource = testScheduler.timeSource
                        plugins += BackgroundPolicyPlugin(BackgroundPolicy.DisconnectAfter(kotlin.time.Duration.INFINITE)) { lifecycle }
                    },
                ).also { managers += it }
            val socket = manager.socket("/")
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofDays(1))
            runCurrent()
            assertFalse(manager.isPaused)
            assertTrue(socket.connected)
            manager.close()
            runCurrent()
        }

    @Test
    fun closingBeforeTheQueuedRegistrationRunsLeavesNoObserver() {
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        val manager = SocketManager("http://unused.test", SocketManagerOptions { autoConnect = false })
        try {
            var handle: io.github.kaeferfreund.socketio.engineio.Cancellable? = null
            // Attached off the main thread, the registration is posted to the main looper.
            val attach = Thread { handle = BackgroundPolicyPlugin(BackgroundPolicy.DisconnectImmediately) { lifecycle }.attach(manager) }
            attach.start()
            attach.join()
            handle!!.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, lifecycle.lifecycle.observerCount)
        } finally {
            manager.close()
        }
    }

    @Test
    fun cancellingOffTheMainThreadStopsThePolicyAtOnce() =
        guarded {
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            for (policy in listOf(BackgroundPolicy.DisconnectImmediately, BackgroundPolicy.DisconnectAfter(10.seconds))) {
                val manager = manager(FakeSocketIOServer(backgroundScope))
                val handle = BackgroundPolicyPlugin(policy) { lifecycle }.attach(manager)
                Thread { handle.cancel() }.apply { start() }.join()
                // The app goes to the background before the main thread removed the observer.
                lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
                runCurrent()
                assertFalse(manager.isPaused)
                assertEquals(0, lifecycle.lifecycle.observerCount)
                lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
        }

    @Test
    fun aPausedManagerStaysPausedWhenThePolicyIsCancelledOffTheMainThread() =
        guarded {
            val lifecycle = TestLifecycleOwner(Lifecycle.State.CREATED)
            val manager = manager(FakeSocketIOServer(backgroundScope))
            val handle = BackgroundPolicyPlugin(BackgroundPolicy.DisconnectImmediately) { lifecycle }.attach(manager)
            runCurrent()
            assertTrue(manager.isPaused)
            Thread { handle.cancel() }.apply { start() }.join()
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            runCurrent()
            assertTrue(manager.isPaused)
            shadowOf(Looper.getMainLooper()).idle()
        }

    @Test
    fun aFailedSetupLeavesNoNetworkCallback() =
        guarded {
            val error = runCatching { manager(FakeSocketIOServer(backgroundScope)) { error("setup") } }.exceptionOrNull()
            assertEquals("setup", error?.message)
            runCurrent()
            assertTrue(networkCallbacks().isEmpty())
        }

    // Android 11 throws a SecurityException from registerDefaultNetworkCallback although the permission is granted.
    @Test
    @Config(shadows = [RefusingConnectivityManager::class])
    fun theClientWorksWhenTheNetworkCannotBeWatched() =
        guarded {
            val manager = manager(FakeSocketIOServer(backgroundScope))
            val socket = manager.socket("/")
            runCurrent()
            assertTrue(socket.connected)
            assertNull(manager.networkStatus)
            assertTrue(ShadowLog.getLogs().any { "cannot watch the network" in it.msg.orEmpty() })
            manager.close()
            runCurrent()
        }

    @Implements(ConnectivityManager::class)
    class RefusingConnectivityManager : ShadowConnectivityManager() {
        @Implementation
        override fun registerDefaultNetworkCallback(
            callback: ConnectivityManager.NetworkCallback,
        ): Unit = throw SecurityException("Package android does not belong to 10123")
    }

    @Test
    @Config(shadows = [KeepingConnectivityManager::class])
    fun aNetworkCallbackThatAndroidKeepsDoesNothingAfterClose() =
        guarded {
            val manager = manager(FakeSocketIOServer(backgroundScope))
            manager.socket("/")
            runCurrent()
            val status = manager.networkStatus!!
            val before = status.value
            manager.close()
            runCurrent()
            assertTrue(manager.executor.isShutdown)
            val callback = networkCallbacks().single()
            callback.onLost(connectivity().activeNetwork!!)
            callback.onAvailable(ShadowNetwork.newInstance(4711))
            assertEquals(before, status.value)
        }

    @Implements(ConnectivityManager::class)
    class KeepingConnectivityManager : ShadowConnectivityManager() {
        @Implementation
        override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback): Unit = throw SecurityException("no")
    }

    @Test
    fun savesEntriesWithAnyNameAndKeepsTheirOrder() {
        val entries = mapOf("z" to "1", "socketio.order" to "2", "a" to "3")
        val restored = SavedSocketConfig.fromBundle(Bundle(SavedSocketConfig("https://example.com", query = entries, extraHeaders = entries).toBundle()))!!
        assertEquals(entries.toList(), restored.query.toList())
        assertEquals(entries.toList(), restored.extraHeaders.toList())
    }

    @Test
    fun readsAConfigurationSavedByAnEarlierVersion() {
        fun entries(vararg pairs: Pair<String, String>) =
            Bundle().apply {
                pairs.forEach { (key, value) -> putString(key, value) }
                putStringArrayList("socketio.order", ArrayList(pairs.map { it.first }))
            }
        val bundle = SavedSocketConfig("https://example.com").toBundle()
        for (key in listOf("socketio.query.order", "socketio.headers.order")) bundle.remove(key)
        bundle.putBundle("socketio.query", entries("z" to "1", "a" to "2"))
        bundle.putBundle("socketio.headers", entries("X-B" to "1", "X-A" to "2"))
        val restored = SavedSocketConfig.fromBundle(bundle)!!
        assertEquals(listOf("z" to "1", "a" to "2"), restored.query.toList())
        assertEquals(listOf("X-B" to "1", "X-A" to "2"), restored.extraHeaders.toList())
    }
}
