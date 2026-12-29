package io.github.kaeferfreund.socketio

import io.github.kaeferfreund.socketio.engineio.Cancellable
import io.github.kaeferfreund.socketio.engineio.CloseDetails
import io.github.kaeferfreund.socketio.engineio.EngineEvent
import io.github.kaeferfreund.socketio.engineio.EngineIOException
import io.github.kaeferfreund.socketio.engineio.EngineSocket
import io.github.kaeferfreund.socketio.engineio.EngineState
import io.github.kaeferfreund.socketio.engineio.EventEmitter
import io.github.kaeferfreund.socketio.engineio.InternalSocketIOApi
import io.github.kaeferfreund.socketio.engineio.LogLevel
import io.github.kaeferfreund.socketio.engineio.ProtocolExecutor
import io.github.kaeferfreund.socketio.engineio.on
import io.github.kaeferfreund.socketio.engineio.once
import io.github.kaeferfreund.socketio.engineio.parser.EngineIOData
import io.github.kaeferfreund.socketio.engineio.parser.EngineIOPacketOptions
import io.github.kaeferfreund.socketio.parser.SocketIODecoder
import io.github.kaeferfreund.socketio.parser.SocketIOEncoder
import io.github.kaeferfreund.socketio.parser.SocketIOPacket
import io.github.kaeferfreund.socketio.parser.SocketIOPacketType
import io.github.kaeferfreund.socketio.parser.SocketIOParseException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

/**
 * One connection to a Socket.IO server, shared by any number of namespace
 * [Socket]s: a port of `Manager` in `socket.io-client`.
 *
 * ```kotlin
 * val manager = SocketManager("https://example.com", SocketManagerOptions { reconnectionDelayMax = 10.seconds })
 * val socket = manager.socket("/chat")
 * ```
 *
 * Every method may be called from any thread. The protocol itself runs on a
 * private serial [ProtocolExecutor]; listener callbacks run there too unless
 * a [SocketManagerOptions.callbackDispatcher] is configured.
 *
 * With `autoConnect` (the default) the connection opens right away, as
 * `new Manager(uri)` does in JavaScript. JavaScript can attach listeners
 * before anything happens because it is single-threaded; here, attach them
 * in [setup], which runs before the connection opens:
 *
 * ```kotlin
 * val manager = SocketManager(url) {
 *     on<ManagerEvent.ReconnectAttempt> { println("attempt ${it.attempt}") }
 * }
 * ```
 */
public class SocketManager(
    /** The server URL; only scheme, host, port and query are used, the path comes from [SocketManagerOptions.Builder.path]. */
    public val uri: String,
    public val options: SocketManagerOptions = SocketManagerOptions.DEFAULT,
    setup: (SocketManager.() -> Unit)? = null,
) : AutoCloseable {
    /** The serial executor owning all protocol state of this manager and its sockets. */
    @InternalSocketIOApi
    public val executor: ProtocolExecutor = ProtocolExecutor(options.dispatcher, options.timeSource)

    // ---- Protocol state: only touched on the executor. ------------------------------------------

    internal var engine: EngineSocket? = null
        private set

    /** Engines this manager closed that are still sending their last packets. */
    private val closingEngines = LinkedHashSet<EngineSocket>()
    internal var readyState: ManagerState = ManagerState.CLOSED
        private set
    internal var reconnecting: Boolean = false
        private set
    private var skipReconnect = false
    private val subs = ArrayList<Cancellable>()
    private val backoff =
        Backoff(options.reconnectionDelay, options.reconnectionDelayMax, options.randomizationFactor, options.random)
    private val encoder = SocketIOEncoder()
    private val decoder = SocketIODecoder(options.parserOptions)
    private var reconstructionTimer: Cancellable? = null
    private var networkAvailable = true
    private var reconnectTimer: Cancellable? = null
    private var reconnectWaitingForNetwork = false

    /** Internal fan-out to sockets, synchronous on the executor. */
    internal val internalEvents = EventEmitter<ManagerEvent>()

    private val nsps = ConcurrentHashMap<String, Socket>()

    // ---- Runtime-configurable options (JavaScript setters). -------------------------------------

    @Volatile private var reconnectionEnabled = options.reconnection

    @Volatile private var reconnectionAttemptsLimit = options.reconnectionAttempts

    @Volatile private var connectTimeout: Duration? = options.timeout

    // ---- Published views. -----------------------------------------------------------------------

    private val eventFlow = eventFlow<ManagerEvent>(options)

    /** Every manager event, for coroutine consumers. Hot: only events after collection starts are seen. */
    public val events: SharedFlow<ManagerEvent> = eventFlow.asSharedFlow()

    private val transportFlow = MutableStateFlow<String?>(null)

    /** Name of the active transport (`"polling"`, `"websocket"`) or `null` while not connected. */
    public val transportName: StateFlow<String?> = transportFlow.asStateFlow()

    private val eventListeners = CallbackListeners<ManagerEvent>()

    /**
     * Where callbacks run when a [SocketManagerOptions.callbackDispatcher] is set. It is
     * not a child of the executor's scope, so callbacks queued while [close] runs still
     * arrive after the executor stopped.
     */
    private val callbackScope: CoroutineScope? = options.callbackDispatcher?.let { CoroutineScope(SupervisorJob() + serial(it)) }

    /**
     * [dispatcher] running one callback at a time, in order, also when it has several threads.
     * One that runs callbacks in place (`Unconfined`, the main thread itself) already does.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun serial(dispatcher: CoroutineDispatcher): CoroutineDispatcher =
        object : CoroutineDispatcher() {
            // Not every dispatcher that runs in place supports it.
            private val limited by lazy { dispatcher.limitedParallelism(1) }

            /** Callbacks dispatched and not finished; one that could run in place must not overtake them. */
            private val waiting = AtomicInteger()

            // Asked for every callback: the answer depends on the calling thread.
            override fun isDispatchNeeded(context: CoroutineContext): Boolean = waiting.get() > 0 || dispatcher.isDispatchNeeded(context)

            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                waiting.incrementAndGet()
                limited.dispatch(context) {
                    try {
                        block.run()
                    } finally {
                        waiting.decrementAndGet()
                    }
                }
            }
        }

    @Volatile private var closed = false

    /**
     * Set when the work of [close] starts. The executor keeps running until the last packets are
     * sent; anything that would connect or emit meanwhile is refused. Executor only.
     */
    internal var terminated = false
        private set

    // Namespaces of the current connection. Executor only.

    /** Had a session. */
    private val pastSessions = HashSet<String>()

    /** Gave up an unanswered CONNECT, with the timer that ends the wait for its answer. */
    private val givenUpConnects = HashMap<String, Cancellable>()

    /** That time was up, so the answer may still arrive beside the one to a later CONNECT. */
    private val overdueConnects = HashSet<String>()

    /** Sent a DISCONNECT the server may not have read yet, with the timer that ends the wait for that. */
    private val leaving = HashMap<String, Cancellable>()

    /** Callbacks of [open] waiting for the attempt in progress. */
    private val openCallbacks = ArrayList<(Throwable?) -> Unit>()

    /** Whether [close] was called. */
    internal val isClosed: Boolean get() = closed

    // Declared before the plugins attach and [setup] runs: property initializers run in
    // declaration order, so anything declared below `init` would still be unset there.
    @Volatile private var backoffMin: Duration = options.reconnectionDelay

    @Volatile private var backoffMax: Duration = options.reconnectionDelayMax

    @Volatile private var backoffJitter: Double = options.randomizationFactor

    @Volatile private var pausedView = false

    private var paused: Boolean = false
        set(value) {
            field = value
            pausedView = value
        }

    private val pluginHandles = ArrayList<Cancellable>()

    init {
        try {
            for (plugin in options.plugins) pluginHandles += plugin.attach(this)
            setup?.invoke(this)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            // The caller never gets this manager: nothing it registered may stay behind.
            close()
            throw e
        }
        if (options.autoConnect) open()
    }

    /** Whether automatic reconnection is enabled (`reconnection()`). */
    public var reconnection: Boolean
        get() = reconnectionEnabled
        set(value) {
            reconnectionEnabled = value
            executor.execute {
                if (value) {
                    // JavaScript keeps skipping until the next open(), also for the connection in use.
                    if (readyState != ManagerState.CLOSED) skipReconnect = false
                } else {
                    skipReconnect = true
                    if (readyState == ManagerState.CLOSED) endReconnectCycle()
                }
            }
        }

    /** Maximum reconnection attempts (`reconnectionAttempts()`). */
    public var reconnectionAttempts: Int
        get() = reconnectionAttemptsLimit
        set(value) {
            require(value >= 0) { "reconnectionAttempts must not be negative" }
            reconnectionAttemptsLimit = value
        }

    /** Initial reconnection delay (`reconnectionDelay()`). */
    public var reconnectionDelay: Duration
        get() = backoffMin
        set(value) {
            backoffMin = value
            executor.execute { backoff.min = value }
        }

    /** Maximum reconnection delay (`reconnectionDelayMax()`). */
    public var reconnectionDelayMax: Duration
        get() = backoffMax
        set(value) {
            backoffMax = value
            executor.execute { backoff.max = value }
        }

    /** Jitter factor (`randomizationFactor()`). */
    public var randomizationFactor: Double
        get() = backoffJitter
        set(value) {
            require(value in 0.0..1.0) { "randomizationFactor must be between 0 and 1" }
            backoffJitter = value
            executor.execute { backoff.jitter = value }
        }

    /** Connection timeout (`timeout()`); `null` disables it. */
    public var timeout: Duration?
        get() = connectTimeout
        set(value) {
            connectTimeout = value
        }

    /**
     * Calls [listener] for manager events of type [T] (use [ManagerEvent] for
     * all of them); see [SocketManagerOptions.Builder.callbackDispatcher] for
     * the thread.
     */
    public inline fun <reified T : ManagerEvent> on(noinline listener: (T) -> Unit): Subscription = on(T::class.java, listener)

    /** Calls [listener] for events of [type] only. */
    public fun <T : ManagerEvent> on(
        type: Class<T>,
        listener: (T) -> Unit,
    ): Subscription = eventListeners.add(type, false, listener)

    /** Like [on], but removed after the first event (`manager.once()`). */
    public inline fun <reified T : ManagerEvent> once(noinline listener: (T) -> Unit): Subscription = once(T::class.java, listener)

    /** Calls [listener] for the next event of [type] only. */
    public fun <T : ManagerEvent> once(
        type: Class<T>,
        listener: (T) -> Unit,
    ): Subscription = eventListeners.add(type, true, listener)

    /** The listeners registered for exactly [type], in order (`manager.listeners()`). */
    public fun <T : ManagerEvent> listeners(type: Class<T>): List<(T) -> Unit> = eventListeners.listeners(type)

    /** Whether a listener is registered for exactly [type] (`manager.hasListeners()`). */
    public fun hasListeners(type: Class<out ManagerEvent>): Boolean = eventListeners.listeners(type).isNotEmpty()

    /** Removes the listeners of [type], or every listener when `null` (`manager.removeAllListeners()`). */
    public fun removeAllListeners(type: Class<out ManagerEvent>? = null) {
        eventListeners.removeAll(type)
    }

    /**
     * The socket for namespace [nsp], created on first use (`manager.socket()`).
     * An existing inactive socket is reconnected when `autoConnect` is on.
     *
     * [setup] runs once, when the socket is created and before it connects,
     * so listeners it adds see every event. For an existing socket, [options]
     * and [setup] are ignored (as JavaScript ignores the options of a cached
     * socket) — add listeners to the returned socket directly.
     */
    public fun socket(
        nsp: String = "/",
        options: SocketOptions = SocketOptions.DEFAULT,
        setup: (Socket.() -> Unit)? = null,
    ): Socket = socket(nsp, options, setup, reuse = true)!!

    /**
     * [socket], or `null` without side effects when [nsp] already has a socket and
     * [reuse] is `false`: creating the socket claims the namespace atomically.
     */
    internal fun socket(
        nsp: String,
        options: SocketOptions,
        setup: (Socket.() -> Unit)?,
        reuse: Boolean,
    ): Socket? {
        var created = false
        val socket =
            nsps.compute(nsp) { _, existing ->
                if (existing != null && reuse) existing.shared = true
                created = existing == null
                existing ?: Socket(this, nsp, options)
            }!!
        if (!created && !reuse) return null
        if (created) {
            try {
                setup?.invoke(socket)
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                // The caller never gets this socket: a later call creates a new one. Unless another
                // caller already has it, for whom it must keep working.
                val kept = nsps.computeIfPresent(nsp) { _, current -> current.takeIf { it !== socket || it.shared } }
                if (kept === socket) {
                    socket.setupDone = true
                    if (this.options.autoConnect) socket.connect()
                } else {
                    socket.discard()
                }
                throw e
            }
            socket.setupDone = true
            if (this.options.autoConnect) socket.connect()
        } else if (this.options.autoConnect) {
            // Not while another thread is still in setup: it connects the socket afterwards.
            executor.execute { if (socket.setupDone && !socket.isActive) socket.connectOnExecutor() }
        }
        return socket
    }

    /** The sockets created so far, by namespace. */
    public val sockets: Map<String, Socket> get() = HashMap(nsps)

    /**
     * Opens the connection if it is not open or opening (`manager.open()`). While the manager
     * waits for its next reconnection attempt, this connects now and starts the backoff over.
     */
    public fun open(): SocketManager {
        executor.execute { openByCaller(null) }
        return this
    }

    /** Alias of [open] (`manager.connect()`). */
    public fun connect(): SocketManager = open()

    /**
     * Opens the connection and reports the outcome once: `null` on success,
     * the error otherwise, also when the connection is closed before it opened.
     * Already open reports success at once; while opening, the outcome of the
     * attempt in progress is reported (JavaScript never calls back in either
     * case). No automatic reconnection follows a failure of an attempt started
     * here; a connection that opened reconnects as usual when it is lost. Both as with `manager.open(callback)` in JavaScript.
     */
    public fun open(callback: (Throwable?) -> Unit): SocketManager {
        executor.execute(
            { openByCaller { error -> deliver { callback(error) } } },
            onRejected = { deliver { callback(IllegalStateException("the manager is closed")) } },
        )
        return this
    }

    /**
     * Closes the connection and every socket, and stops reconnecting. The
     * manager can be opened again.
     */
    public fun disconnect() {
        executor.execute {
            val current = engine
            for (socket in nsps.values) socket.disconnectOnExecutor()
            // A disconnect listener may have called connect(). JavaScript closes that connection
            // too, and nothing opens another one for the socket that waits for it.
            if (engine === current || readyState == ManagerState.CLOSED) closeOnExecutor()
            if (readyState == ManagerState.CLOSED && nsps.values.any { it.isActive }) openOnExecutor(null)
        }
    }

    /**
     * Closes the connection but keeps every active socket subscribed, so
     * [resume] reconnects them — with connection state recovery when the
     * server supports it. Sockets see a `"forced close"` disconnect. Used by
     * the Android background policy; no automatic reconnection happens while
     * paused.
     */
    public fun pause() {
        executor.execute {
            paused = true
            if (readyState != ManagerState.CLOSED || reconnecting) closeOnExecutor()
        }
    }

    /** Reopens the connection after [pause]; active sockets reconnect. */
    public fun resume() {
        executor.execute {
            if (!paused) return@execute
            paused = false
            if (nsps.values.any { it.isActive }) openOnExecutor(null)
        }
    }

    /** Whether [pause] is in effect. Protocol state, published for diagnostics. */
    public val isPaused: Boolean get() = pausedView

    /**
     * Disconnects and releases the executor; the manager cannot be used afterwards.
     *
     * Unlike [disconnect], this is final: acknowledgements that can no longer
     * arrive fail with [SocketDisconnectedException] (plain callbacks without a
     * timeout are not called, as on any disconnection) and buffered emits are
     * dropped. The executor stops once the connection has sent its last packets,
     * after 10 seconds at the latest. Later calls that would need it fail instead
     * of waiting.
     */
    override fun close() {
        closed = true
        SocketIO.forget(this)
        // One that throws must not keep the others, or the connection, alive.
        for (handle in pluginHandles) guarded(handle::cancel)
        executor.execute {
            terminated = true
            for (socket in nsps.values) socket.disconnectOnExecutor()
            closeOnExecutor()
            for (socket in nsps.values) socket.failPendingOnClose()
            shutdownWhenEngineClosed()
        }
    }

    /**
     * Stops the executor once every engine this manager closed has flushed its last
     * packets (the DISCONNECTs), at most after [CLOSE_GRACE]. An engine still closing
     * then is closed at once, so none of its requests outlives the executor.
     */
    private fun shutdownWhenEngineClosed() {
        val closing = closingEngines.toList()
        var done = false
        val finish = {
            if (!done) {
                done = true
                executor.post { executor.shutdown() }
            }
        }
        if (closing.isEmpty()) {
            finish()
            return
        }
        var remaining = closing.size
        for (engine in closing) engine.events.once<EngineEvent.Close, EngineEvent> { if (--remaining == 0) finish() }
        executor.schedule(CLOSE_GRACE) {
            closingEngines.toList().forEach(EngineSocket::forceClose)
            finish()
        }
    }

    /**
     * Gives a closed [engine] that is still sending its buffered packets at most
     * [CLOSE_GRACE] to finish. JavaScript waits for it without a limit, so a server
     * that never completes the pending write (with a heartbeat too long to end it)
     * kept a replaced engine and its requests running.
     */
    private fun retire(engine: EngineSocket) {
        if (engine.readyState != EngineState.CLOSING || !closingEngines.add(engine)) return
        val timer = executor.schedule(CLOSE_GRACE) { engine.forceClose() }
        engine.events.once<EngineEvent.Close, EngineEvent> {
            timer.cancel()
            closingEngines -= engine
        }
    }

    /**
     * Informs the manager about network availability, for example from
     * Android's `ConnectivityManager`. While unavailable, a due reconnection
     * attempt waits instead of failing; when the network returns, a pending
     * attempt starts immediately instead of finishing its backoff delay.
     */
    public fun setNetworkAvailable(available: Boolean) {
        executor.execute {
            val wasAvailable = networkAvailable
            networkAvailable = available
            if (available && !wasAvailable) reconnectNowOnExecutor()
        }
    }

    /** Starts a pending reconnection attempt now instead of waiting for the backoff delay. */
    public fun reconnectNow() {
        executor.execute { reconnectNowOnExecutor() }
    }

    /** Closes the engine with `"transport close"`, as JavaScript does on the browser `offline` event. */
    public fun onNetworkLost() {
        executor.execute { engine?.onNetworkLost() }
    }

    // ---- Protocol (executor only) ----------------------------------------------------------------

    /** `open()` called by the application; [callback] gets the outcome exactly once. */
    private fun openByCaller(callback: ((Throwable?) -> Unit)?) {
        if (callback != null) {
            when {
                terminated -> return callback(IllegalStateException("the manager is closed"))
                readyState == ManagerState.OPEN -> return callback(null)
                readyState == ManagerState.CLOSED && paused -> return callback(IllegalStateException("the manager is paused"))
                else -> openCallbacks += callback
            }
        }
        if (readyState != ManagerState.CLOSED || paused) return
        // JavaScript connects as well but stays in the interrupted cycle, without a timer: neither
        // a failure of this attempt nor a later loss of the connection is ever followed by another one.
        endReconnectCycle()
        openOnExecutor(if (callback == null) null else { _ -> })
    }

    /** Gives up the reconnection attempt that is waiting for its delay or for the network. */
    private fun endReconnectCycle() {
        if (!reconnecting) return
        reconnecting = false
        reconnectWaitingForNetwork = false
        reconnectTimer?.let {
            it.cancel()
            subs.remove(it)
        }
        reconnectTimer = null
        backoff.reset()
    }

    private fun takeOpenCallbacks(): List<(Throwable?) -> Unit> {
        if (openCallbacks.isEmpty()) return emptyList()
        return ArrayList(openCallbacks).also { openCallbacks.clear() }
    }

    internal fun openOnExecutor(fn: ((Throwable?) -> Unit)?) {
        if (terminated || readyState == ManagerState.OPENING || readyState == ManagerState.OPEN) return
        if (paused) {
            fn?.invoke(IllegalStateException("the manager is paused"))
            return
        }
        // The previous engine was closed when its connection ended; if it is still closing, it
        // is bounded before the reference to it is replaced.
        engine?.let(::retire)
        val socket =
            try {
                EngineSocket(uri, options.engine, executor)
            } catch (e: IllegalArgumentException) {
                // A URL no connection can be made for: every attempt would fail like this one.
                val callbacks = takeOpenCallbacks()
                emit(ManagerEvent.Error(e))
                fn?.invoke(e)
                callbacks.forEach { it(e) }
                return
            }
        engine = socket
        readyState = ManagerState.OPENING
        skipReconnect = false
        for (nsp in nsps.values) nsp.publishAttempt(running = true)
        val traceCookie = socket.hashCode()
        options.tracer?.beginAsyncSection(TRACE_CONNECT, traceCookie)
        var traceOpen = true
        val endTrace = {
            if (traceOpen) {
                traceOpen = false
                options.tracer?.endAsyncSection(TRACE_CONNECT, traceCookie)
            }
        }

        // Whatever ends the attempt goes through cleanup().
        subs.add(Cancellable(endTrace))

        val openSub =
            socket.events.on<EngineEvent.Open, EngineEvent> {
                val callbacks = takeOpenCallbacks()
                onopen()
                // A listener of "open" may have closed the connection again.
                val error = if (engine === socket && readyState == ManagerState.OPEN) null else closedWhileOpening(null)
                if (error == null || (reconnecting && readyState == ManagerState.CLOSED)) fn?.invoke(error)
                callbacks.forEach { it(null) }
            }
        lateinit var onError: (Throwable) -> Unit
        onError = { err ->
            val callbacks = takeOpenCallbacks()
            cleanup()
            readyState = ManagerState.CLOSED
            emit(ManagerEvent.Error(err))
            if (fn != null) fn(err) else maybeReconnectOnOpen()
            callbacks.forEach { it(err) }
        }
        val errorSub = socket.events.on<EngineEvent.Error, EngineEvent> { onError(it.error) }
        // The engine can also end without an error before it opens: the network was lost, or the
        // server closed at once. JavaScript misses that and waits for the timeout, if there is one.
        val closeSub = socket.events.on<EngineEvent.Close, EngineEvent> { onError(closedWhileOpening(it)) }
        connectTimeout?.let { timeout ->
            val timer =
                executor.schedule(timeout) {
                    openSub.cancel()
                    onError(EngineIOException("timeout"))
                    socket.close()
                    retire(socket)
                }
            subs.add(timer)
        }
        subs.add(openSub)
        subs.add(errorSub)
        subs.add(closeSub)
        socket.open()
    }

    private fun closedWhileOpening(event: EngineEvent.Close?): EngineIOException {
        val details = event?.let { (it.description as? CloseDetails)?.description ?: it.reason }
        return EngineIOException("the connection closed before it opened" + if (details != null) ": $details" else "")
    }

    private fun maybeReconnectOnOpen() {
        if (!reconnecting && reconnectionEnabled && backoff.attempts == 0) reconnect()
    }

    private fun onopen() {
        cleanup()
        readyState = ManagerState.OPEN
        val socket = engine!!
        var tracingUpgrade = false
        val endUpgradeTrace = {
            if (tracingUpgrade) {
                tracingUpgrade = false
                options.tracer?.endAsyncSection(TRACE_UPGRADE, socket.hashCode())
            }
        }
        // Subscribed before "open" is emitted (JavaScript subscribes after), so an open
        // listener that closes the connection synchronously is still noticed.
        subs +=
            listOf(
                socket.events.on<EngineEvent.Ping, EngineEvent> { emit(ManagerEvent.Ping) },
                socket.events.on<EngineEvent.Message, EngineEvent> { ondata(it.data) },
                socket.events.on<EngineEvent.Error, EngineEvent> { emit(ManagerEvent.Error(it.error)) },
                socket.events.on<EngineEvent.Close, EngineEvent> {
                    onclose(DisconnectReason.fromWireValue(it.reason) ?: DisconnectReason.TRANSPORT_CLOSE, it.description)
                },
                socket.events.on<EngineEvent.Upgrade, EngineEvent> {
                    executor.publish(transportFlow, it.transport.name)
                    endUpgradeTrace()
                },
                socket.events.on<EngineEvent.Upgrading, EngineEvent> {
                    tracingUpgrade = true
                    options.tracer?.beginAsyncSection(TRACE_UPGRADE, socket.hashCode())
                },
                socket.events.on<EngineEvent.UpgradeError, EngineEvent> { endUpgradeTrace() },
                // The connection may end while the upgrade is still running.
                Cancellable(endUpgradeTrace),
            )
        executor.publish(transportFlow, socket.transport?.name)
        emit(ManagerEvent.Open)
    }

    private fun ondata(data: EngineIOData) {
        try {
            val packet = decoder.add(data)
            if (packet != null) {
                reconstructionTimer?.cancel()
                reconstructionTimer = null
                ondecoded(packet)
            } else if (decoder.isReconstructing && reconstructionTimer == null) {
                val limit = options.bufferLimits.binaryReconstructionTimeout
                if (limit.isFinite()) {
                    reconstructionTimer =
                        executor.schedule(limit) {
                            reconstructionTimer = null
                            onclose(
                                DisconnectReason.PARSE_ERROR,
                                SocketBufferLimitException(SocketBufferLimitException.Buffer.BINARY_RECONSTRUCTION, 0, 0, false),
                            )
                        }
                }
            }
        } catch (e: SocketIOParseException) {
            onclose(DisconnectReason.PARSE_ERROR, e)
        }
    }

    private fun ondecoded(packet: SocketIOPacket) {
        // nextTick, as in JavaScript: the packet is handled right after the current transport
        // callback, before a close event that was already queued behind it.
        executor.nextTick {
            when {
                packet.nsp in givenUpConnects -> onGivenUpSession(packet)
                packet.type == SocketIOPacketType.CONNECT && isOverdueAnswer(packet.nsp) -> onOverdueSession(packet)
                else -> emit(ManagerEvent.Packet(packet))
            }
        }
    }

    /**
     * [nsp] no longer waits for the answer to the CONNECT it sent. JavaScript takes that answer for
     * the next CONNECT: after `disconnect()`, a new `auth` and `connect()`, the socket would use the
     * session of the old credentials.
     *
     * A server that never answers must not block the namespace for good, so the next CONNECT waits
     * no longer than the connection timeout, counted from [sentAt].
     */
    internal fun giveUpConnect(
        nsp: String,
        sentAt: TimeMark,
    ) {
        if (readyState != ManagerState.OPEN) return
        givenUpConnects[nsp] =
            executor.schedule((answerLimit - sentAt.elapsedNow()).coerceAtLeast(Duration.ZERO)) {
                givenUpConnects -= nsp
                overdueConnects += nsp
                nsps[nsp]?.onopen()
            }
    }

    /** How long the next CONNECT of a namespace waits for what the server owes to the last one. */
    private val answerLimit: Duration get() = connectTimeout?.takeIf(Duration::isFinite) ?: DEFAULT_ANSWER_LIMIT

    /** Whether a CONNECT for [nsp] can be sent now: a given up one is answered and the last session ended first. */
    internal fun acceptsConnect(nsp: String): Boolean = readyState == ManagerState.OPEN && nsp !in givenUpConnects && nsp !in leaving

    /**
     * Ends the session of [nsp] and keeps its next CONNECT back until the server has read that.
     *
     * The server handles a DISCONNECT one tick after it read it. A CONNECT it reads together with
     * it still finds the old session, for which the server closes the whole connection, with every
     * other namespace on it. JavaScript sends both at once.
     */
    internal fun leave(nsp: String) {
        val engine = engine
        packet(SocketIOPacket(SocketIOPacketType.DISCONNECT, nsp), compress = true)
        // Sending may have closed the connection.
        if (engine == null || readyState != ManagerState.OPEN || this.engine !== engine) return
        val rejoin: () -> Unit = {
            leaving -= nsp
            nsps[nsp]?.onopen()
        }
        val timer = executor.schedule(answerLimit, rejoin)
        leaving[nsp] = timer
        engine.whenRead { read ->
            if (leaving[nsp] !== timer) return@whenRead
            timer.cancel()
            if (read) rejoin() else leaving[nsp] = executor.schedule(REJOIN_PAUSE, rejoin)
        }
    }

    internal fun rememberSession(nsp: String) {
        pastSessions += nsp
    }

    /** Whether [nsp] already had a session on this connection, whose last events may still arrive. */
    internal fun hadSession(nsp: String): Boolean = nsp in pastSessions

    /** Ends the session of a CONNECT that was given up before its answer, then lets the next one start. */
    private fun onGivenUpSession(packet: SocketIOPacket) {
        emitToApplication(ManagerEvent.Packet(packet))
        val accepted = packet.type == SocketIOPacketType.CONNECT
        if (!accepted && packet.type != SocketIOPacketType.CONNECT_ERROR) return
        // A listener called above may have closed the connection.
        val deadline = givenUpConnects.remove(packet.nsp) ?: return
        deadline.cancel()
        rememberSession(packet.nsp)
        if (accepted) leave(packet.nsp) else nsps[packet.nsp]?.onopen()
    }

    /** Whether a CONNECT for [nsp] is the late answer to one that was replaced after its time was up. */
    private fun isOverdueAnswer(nsp: String): Boolean = nsp in overdueConnects && nsps[nsp]?.awaitsAnswer != true

    /**
     * Both the overdue CONNECT and the one after it were accepted, so the server has a session too
     * many. Nothing tells which of them the socket uses; only a new connection sorts that out.
     */
    private fun onOverdueSession(packet: SocketIOPacket) {
        emitToApplication(ManagerEvent.Packet(packet))
        // A listener called above may have closed the connection.
        if (!overdueConnects.remove(packet.nsp)) return
        rememberSession(packet.nsp)
        if (nsps[packet.nsp]?.isActive == true) {
            engineErrorClose(EngineIOException("the server answered a CONNECT for ${packet.nsp} after its time was up"))
        } else {
            leave(packet.nsp)
        }
    }

    /** The current reconnection attempt number, `0` outside reconnection. */
    internal fun currentAttempt(): Int = backoff.attempts

    /** Closes the connection because of a local failure, as the engine's `_onError` does. */
    internal fun engineErrorClose(error: Throwable) {
        emit(ManagerEvent.Error(error))
        onclose(DisconnectReason.TRANSPORT_ERROR, error)
    }

    /** Called by a socket that became inactive; closes the connection when no socket is active any more. */
    internal fun destroy() {
        for (socket in nsps.values) {
            if (socket.isActive) return
        }
        closeOnExecutor()
    }

    internal fun packet(
        packet: SocketIOPacket,
        compress: Boolean,
    ) {
        val engine = engine ?: return
        val packetOptions = if (compress) EngineIOPacketOptions.DEFAULT else EngineIOPacketOptions(compress = false)
        for (frame in encoder.encode(packet)) engine.send(frame, packetOptions)
    }

    private fun cleanup() {
        subs.forEach(Cancellable::cancel)
        subs.clear()
        reconstructionTimer?.cancel()
        reconstructionTimer = null
        decoder.destroy()
        pastSessions.clear()
        givenUpConnects.values.forEach(Cancellable::cancel)
        givenUpConnects.clear()
        overdueConnects.clear()
        leaving.values.forEach(Cancellable::cancel)
        leaving.clear()
    }

    /** `_close()`: stop reconnecting and close with `"forced close"`. */
    internal fun closeOnExecutor() {
        skipReconnect = true
        reconnecting = false
        reconnectWaitingForNetwork = false
        onclose(DisconnectReason.FORCED_CLOSE, null)
    }

    private fun onclose(
        reason: DisconnectReason,
        description: Any?,
    ) {
        val wasClosed = readyState == ManagerState.CLOSED
        val callbacks = takeOpenCallbacks()
        cleanup()
        engine?.let {
            it.close()
            retire(it)
        }
        backoff.reset()
        readyState = ManagerState.CLOSED
        executor.publish(transportFlow, null)
        // JavaScript emits "close" again when an already closed manager is closed
        // (for example `disconnect()` while waiting to reconnect); one close per
        // connection is emitted here.
        if (!wasClosed) emit(ManagerEvent.Close(reason, DisconnectDetails.from(description)))
        if (callbacks.isNotEmpty()) {
            val error = closedWhileOpening(null)
            callbacks.forEach { it(error) }
        }
        if (reconnectionEnabled && !skipReconnect) reconnect()
    }

    private fun reconnect() {
        // A listener told about the failure may have opened the connection again already; a second
        // attempt beside it would end like in openByCaller.
        if (reconnecting || readyState != ManagerState.CLOSED) return
        if (skipReconnect) {
            // Turned off during this attempt: a later open() starts with the first delay again.
            backoff.reset()
            return
        }
        if (backoff.attempts >= reconnectionAttemptsLimit) {
            backoff.reset()
            emit(ManagerEvent.ReconnectFailed)
            reconnecting = false
        } else {
            val delay = backoff.duration()
            reconnecting = true
            val timer = executor.schedule(delay) { attemptReconnect() }
            reconnectTimer = timer
            subs.add(timer)
        }
    }

    private fun attemptReconnect() {
        reconnectTimer = null
        if (skipReconnect) return
        if (!networkAvailable) {
            // Keep the attempt pending until the network returns, without using up an attempt.
            reconnectWaitingForNetwork = true
            return
        }
        reconnectWaitingForNetwork = false
        emit(ManagerEvent.ReconnectAttempt(backoff.attempts))
        // A listener may have stopped the attempt that was just announced.
        if (skipReconnect) return
        openOnExecutor { err ->
            if (err != null) {
                reconnecting = false
                reconnect()
                emit(ManagerEvent.ReconnectError(err))
            } else {
                onreconnect()
            }
        }
    }

    private fun reconnectNowOnExecutor() {
        if (!reconnecting || skipReconnect) return
        val timer = reconnectTimer
        if (timer != null) {
            timer.cancel()
            subs.remove(timer)
            attemptReconnect()
        } else if (reconnectWaitingForNetwork) {
            attemptReconnect()
        }
    }

    private fun onreconnect() {
        val attempt = backoff.attempts
        reconnecting = false
        backoff.reset()
        emit(ManagerEvent.Reconnect(attempt))
    }

    /** Emits to sockets synchronously, then to the public listeners and flow. */
    internal fun emit(event: ManagerEvent) {
        internalEvents.emit(event)
        emitToApplication(event)
    }

    /**
     * Emits to the public listeners and flow only. For errors that are not about
     * the connection (a rejected emit), which sockets must not report as `connect_error`.
     */
    internal fun emitToApplication(event: ManagerEvent) {
        if (event is ManagerEvent.Error) options.logger.let { if (it.isLoggable(LogLevel.DEBUG)) it.log(LogLevel.DEBUG, "manager", "error", event.error) }
        eventFlow.tryEmit(event)
        eventListeners.dispatch(event, this)
    }

    /** Runs a user callback on the configured callback dispatcher, isolating its exceptions. */
    internal fun deliver(block: () -> Unit) {
        val scope = callbackScope
        if (scope == null) {
            guarded(block)
        } else {
            scope.launch { guarded(block) }
        }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (
            // Errors too (TODO(), a failed assertion): application code must never break the protocol.
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            reportListenerError(rethrowUnrecoverable(e))
        }
    }

    internal fun reportListenerError(error: Throwable) {
        val handler = options.listenerErrorHandler
        if (handler != null) {
            try {
                handler(error)
                return
            } catch (
                // A throwing handler must not escape into protocol code either: log both.
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                error.addSuppressed(rethrowUnrecoverable(e))
            }
        }
        options.logger.log(LogLevel.ERROR, "listener", "a listener threw", error)
        if (!options.logger.isLoggable(LogLevel.ERROR)) {
            System.err.println("socket.io listener threw: $error")
            error.printStackTrace()
        }
    }

    /** Out of memory and similar: nothing to isolate, the JVM is in trouble. A stack overflow is recoverable. */
    private fun rethrowUnrecoverable(e: Throwable): Throwable {
        if (e is VirtualMachineError && e !is StackOverflowError) throw e
        return e
    }

    internal enum class ManagerState { OPENING, OPEN, CLOSED }

    internal companion object {
        const val TRACE_CONNECT = "socket.io connect"
        const val TRACE_UPGRADE = "socket.io upgrade"

        /** How long [close] waits for the connection to send its last packets. */
        val CLOSE_GRACE: Duration = 10.seconds

        /** How long a namespace waits after its DISCONNECT when the WebSocket client cannot tell that the server read it. */
        val REJOIN_PAUSE: Duration = 50.milliseconds

        /** How long the server has for an answer when there is no connection timeout. */
        val DEFAULT_ANSWER_LIMIT: Duration = 20.seconds
    }
}

/** The shared flows behind `events`: unbounded by default, or bounded with the oldest events dropped. */
internal fun <T> eventFlow(options: SocketManagerOptions): MutableSharedFlow<T> =
    if (options.eventFlowCapacity == Int.MAX_VALUE) {
        MutableSharedFlow(extraBufferCapacity = Int.MAX_VALUE)
    } else {
        MutableSharedFlow(extraBufferCapacity = options.eventFlowCapacity, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    }

/** A registration that can be cancelled; cancelling twice is harmless. */
public fun interface Subscription : Cancellable

/** Thread-safe listener lists delivering through the manager's callback dispatcher. */
internal class CallbackListeners<E : Any> {
    private class Entry<E>(
        val type: Class<out E>,
        val once: Boolean,
        val listener: (E) -> Unit,
    )

    private val entries = java.util.concurrent.CopyOnWriteArrayList<Entry<E>>()

    fun <T : E> add(
        type: Class<T>,
        once: Boolean,
        listener: (T) -> Unit,
    ): Subscription {
        @Suppress("UNCHECKED_CAST")
        val entry = Entry<E>(type, once, listener as (E) -> Unit)
        entries.add(entry)
        return Subscription { entries.remove(entry) }
    }

    fun dispatch(
        event: E,
        manager: SocketManager,
    ) {
        for (entry in entries) {
            if (!entry.type.isInstance(event)) continue
            if (entry.once && !entries.remove(entry)) continue
            manager.deliver { entry.listener(event) }
        }
    }

    fun clear() = entries.clear()

    @Suppress("UNCHECKED_CAST")
    fun <T : E> listeners(type: Class<T>): List<(T) -> Unit> = entries.filter { it.type == type }.map { it.listener as (T) -> Unit }

    fun removeAll(type: Class<out E>?) {
        if (type == null) entries.clear() else entries.removeIf { it.type == type }
    }
}
