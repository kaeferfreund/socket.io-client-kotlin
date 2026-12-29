package io.github.kaeferfreund.socketio.e2e

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Leaves "/foo" and joins it again at once. The server ends a session one tick after it read the
 * DISCONNECT and closes the whole connection for a CONNECT it reads together with it.
 */
class RejoinE2ETest {
    @ParameterizedTest
    @ValueSource(strings = ["polling", "websocket"])
    fun rejoiningANamespaceKeepsTheConnection(name: String) =
        e2e {
            val manager =
                manager {
                    transports = listOf(name)
                    reconnection = false
                }
            val closes = CopyOnWriteArrayList<String>()
            val main = manager.socket("/") { onDisconnect { reason, _ -> closes += reason.wireValue } }
            main.awaitConnect()
            val socket = manager.socket("/foo")
            socket.awaitConnect()
            repeat(5) {
                val last = socket.id
                // Keeps a polling request busy, so DISCONNECT and CONNECT would share the next one.
                main.emit("hi")
                socket.disconnect().connect()
                eventually { (socket.connected && socket.id != last) || closes.isNotEmpty() }
                assertEquals(emptyList<String>(), closes)
            }
            // Before the answer to the CONNECT: the session it opens must end first.
            repeat(5) {
                socket.disconnect()
                eventually { !socket.connected }
                socket.connect().disconnect().connect()
                eventually { socket.connected || closes.isNotEmpty() }
                assertEquals(emptyList<String>(), closes)
            }
            assertTrue(main.connected)
        }

    /** A pause is no help here: however long the client waits, both packets may arrive together. */
    @ParameterizedTest
    @ValueSource(strings = ["polling", "websocket"])
    fun rejoiningANamespaceKeepsTheConnectionWhenTheNetworkHoldsPacketsBack(name: String) =
        e2e {
            HoldingProxy(URI(url).port).use { proxy ->
                val manager =
                    manager(proxy.url) {
                        transports = listOf(name)
                        reconnection = false
                    }
                val closes = CopyOnWriteArrayList<String>()
                val main = manager.socket("/") { onDisconnect { reason, _ -> closes += reason.wireValue } }
                main.awaitConnect()
                val socket = manager.socket("/foo")
                socket.awaitConnect()
                repeat(3) {
                    val last = socket.id
                    socket.disconnect().connect()
                    eventually { (socket.connected && socket.id != last) || closes.isNotEmpty() }
                    assertEquals(emptyList<String>(), closes)
                }
                assertTrue(main.connected)
            }
        }
}
