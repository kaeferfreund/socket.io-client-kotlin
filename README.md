<a id="socketio-client-for-kotlin-and-android"></a>
<h1 align="center">Socket.IO Client for Kotlin &amp; Android</h1>

<p align="center">
  <img src="Documentation/Assets/signal-beetle.svg" width="180" alt="Stylized beetle sending signals">
</p>

<p align="center">
  <strong>Real-time events for Android and the JVM, with coroutines.</strong><br>
  Built on OkHttp. Handles reconnects, network changes and Doze for you.
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.kaeferfreund.socketio/socketio-android"><img src="https://img.shields.io/maven-central/v/io.github.kaeferfreund.socketio/socketio-android?label=Maven%20Central&amp;color=2EA44F" alt="Latest version on Maven Central"></a>
  <a href="https://github.com/kaeferfreund/socket.io-client-kotlin/actions/workflows/ci.yml?query=branch%3Amain"><img src="https://github.com/kaeferfreund/socket.io-client-kotlin/actions/workflows/ci.yml/badge.svg?branch=main" alt="CI on main"></a>
  <a href="#requirements"><img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&amp;logoColor=white" alt="Android 8.0 or newer"></a>
  <a href="#requirements"><img src="https://img.shields.io/badge/JVM-17%2B-E76F00?logo=openjdk&amp;logoColor=white" alt="JVM 17 or newer"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-0969DA" alt="MIT License"></a>
</p>

<p align="center">
  <a href="#quick-start"><strong>Quick start</strong></a> ·
  <a href="#guides">Guides</a> ·
  <a href="Documentation/Guides/Migration.md">Migration from Java</a> ·
  <a href="CHANGELOG.md">Changelog</a> ·
  <a href="https://github.com/kaeferfreund/socket.io-client-swift">Swift &amp; iOS version</a>
</p>

---

Send and receive events, wait for acknowledgements with `suspend` functions and
observe the connection as a `Flow`. The client behaves like the official
JavaScript client and is tested against it.

You need a **Socket.IO 4 server**; this is not a general-purpose WebSocket library.
It is an independent community project, not an official Socket.IO release.

## Installation

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("io.github.kaeferfreund.socketio:socketio-android:18.0.0")
}
```

The library is on Maven Central. For a JVM application without Android, use
`socketio-okhttp` instead.

<details>
<summary><strong>All modules</strong></summary>

| Module | Use it for |
| --- | --- |
| `socketio-android` | Android apps: everything needed, including network, lifecycle, TLS/KeyChain and logging integration |
| `socketio-okhttp` | JVM applications: the OkHttp transports and `TlsPolicy` |
| `socketio-client` | The protocol core without any HTTP stack (bring your own transport) |
| `socketio-serialization` | Optional: `@Serializable` classes in and out of events |
| `socketio-testing` | Tests: an in-memory Socket.IO server and a Node fixture launcher |

</details>

## Quick start

Create one manager, register your listeners and close it when you are done. It
connects on its own, and listeners are called on the main thread.

<!-- quick-start:begin -->
```kotlin
import android.content.Context
import io.github.kaeferfreund.socketio.Socket
import io.github.kaeferfreund.socketio.SocketManager
import io.github.kaeferfreund.socketio.SocketManagerOptions
import io.github.kaeferfreund.socketio.android.android
import kotlin.time.Duration.Companion.seconds

class RealtimeClient(context: Context, url: String) {
    private val manager = SocketManager(url, SocketManagerOptions { android(context) })

    private val socket: Socket =
        manager.socket("/") {
            onConnect { println("Connected as $id") }
            onDisconnect { reason, _ -> println("Disconnected: ${reason.wireValue}") }
            onConnectError { error -> println("Connection failed: ${error.message}") }
            on("message") { event -> println("Received: ${event.args}") }
        }

    fun send(message: String) {
        socket.emit("message", message)
    }

    /** Suspends until the server acknowledges, or throws after five seconds. */
    suspend fun ask(question: String): String? = socket.timeout(5.seconds).emitWithAck("question", question).firstOrNull()?.string

    fun close() = manager.close()
}
```
<!-- quick-start:end -->

Next: [Getting started](Documentation/Guides/GettingStarted.md) walks through the
same steps in detail, also for a plain JVM program.

## Why this library?

- **Made for mobile networks.** Reconnects as soon as a network returns, notices
  connections that died during Doze and can pause in the background.
- **Made for Kotlin.** `suspend` acknowledgements, `Flow`s for state and events,
  `Duration` for times and typed payloads.
- **Up to date with JavaScript.** Connection state recovery, dynamic
  authentication and ordered retries, which the
  [Java client](https://github.com/socketio/socket.io-client-java) does not have.
- **Easy to switch to.** The [migration guide](Documentation/Guides/Migration.md)
  maps the Java API to this one, and `org.json` adapters are included.

## Guides

| I want to … | Guide |
| --- | --- |
| send and receive events, binary data or my own classes | [Events and payloads](Documentation/Guides/Events.md) |
| wait for a reply, set timeouts or retry | [Acknowledgements](Documentation/Guides/Acknowledgements.md) |
| log in, use namespaces or control reconnects | [Connection lifecycle](Documentation/Guides/Connections.md) |
| handle network changes, background, Doze and logging | [Android integration](Documentation/Guides/Android.md) |
| configure transports, cookies, TLS, threads or limits | [Configuration](Documentation/Guides/Configuration.md) |
| find out why something does not connect or arrive | [Troubleshooting](Documentation/Guides/Troubleshooting.md) |
| move from `socket.io-client-java` | [Migration](Documentation/Guides/Migration.md) |

The [documentation index](Documentation/README.md) lists everything else.

## Requirements

| | Minimum |
| --- | --- |
| Server | Socket.IO 4 |
| Android | 8.0 (`minSdk` 26) |
| JVM | Java 17 |
| Kotlin | 2.2 (2.3 for `socketio-serialization`) |

[Compatibility](Documentation/Guides/Compatibility.md) has the details. The
[Swift client](https://github.com/kaeferfreund/socket.io-client-swift) for iOS
carries the same version number since 18.0.0.

## Good to know

- After a reconnect the socket has a new session: a new id, no rooms and no missed
  events. A Socket.IO 4.6+ server with
  [connection state recovery](Documentation/Guides/Connections.md#connection-state-recovery)
  can restore them, but does not guarantee it.
- Retries can deliver an event twice. Give events that must run only once
  [an id and check it on the server](Documentation/Guides/Acknowledgements.md#retries).
- OkHttp reads each WebSocket message whole, without a size limit. For servers you
  do not trust, see
  [Hardening](Documentation/Guides/Configuration.md#hardening-for-untrusted-servers).
- WebTransport and options that only exist in browsers or Node are not available.

<a id="coverage"></a>
## Tested against the JavaScript client

- All 252 upstream tests that apply to Android and the JVM are ported, and CI
  requires them to pass.
- 99 of the 100 applicable members of the JavaScript API are available.
- The parser gives the same results as the JavaScript parser for thousands of packets.
- CI also runs against real Node servers and on Android emulators. The tests cover
  97 % of the lines in the JVM modules.

[PARITY.md](PARITY.md) explains the scope and every exclusion, the
[review evidence](Documentation/ReviewEvidence/README.md) has the numbers. Passing
tests do not prove identical behaviour in every case, and emulators do not replace
tests on real devices. AI assists the development; changes are accepted on source
review and reproducible tests.

## Contributing

Bug reports and focused fixes are welcome: open an
[issue](https://github.com/kaeferfreund/socket.io-client-kotlin/issues) or read
[CONTRIBUTING.md](CONTRIBUTING.md). Please report vulnerabilities
[privately](SECURITY.md).

## Credits and license

The protocol logic is a port of the official
[JavaScript packages](https://github.com/socketio/socket.io). Test fixtures and the
review method come from the
[Swift client](https://github.com/kaeferfreund/socket.io-client-swift), which
continues the work of Erik Little and the
[socket.io-client-swift](https://github.com/socketio/socket.io-client-swift)
contributors. Thanks to them, to the Socket.IO maintainers and to the authors of
[socket.io-client-java](https://github.com/socketio/socket.io-client-java).

[MIT](LICENSE), provided **as is**.
