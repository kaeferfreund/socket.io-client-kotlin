package io.github.kaeferfreund.socketio.okhttp

import io.github.kaeferfreund.socketio.engineio.EngineHttpCallback
import io.github.kaeferfreund.socketio.engineio.EngineHttpRequest
import io.github.kaeferfreund.socketio.engineio.EngineHttpResponse
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The packets of a POST reach the server at most once, unless the server asked for them again. */
class PostDeliveryTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val listening = ServerSocket(0, 50, loopback)
    private val posts = CopyOnWriteArrayList<String>()

    /** What the server does with the n-th POST: an answer, or null to drop the connection. */
    @Volatile private var answer: (Int) -> String? = { OK }

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { listening.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        while (true) {
                            val (method, body) = runCatching { read(it.getInputStream()) }.getOrNull() ?: break
                            val response = if (method == "POST") answer(posts.apply { add(body) }.size) else OK
                            it.getOutputStream().write((response ?: break).toByteArray())
                        }
                    }
                }
            }
        }
    }

    @AfterEach
    fun stop() = listening.close()

    private fun read(input: InputStream): Pair<String, String>? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return null }.toChar())
        val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
        return head.split(' ').first() to String(input.readNBytes(length))
    }

    private fun execute(
        clients: OkHttpEngineClients,
        method: String,
    ): Result<EngineHttpResponse> {
        val future = CompletableFuture<Result<EngineHttpResponse>>()
        val body = if (method == "POST") BODY else null
        clients.execute(
            EngineHttpRequest(method, "http://server.test:${listening.localPort}/socket.io/", emptyList(), body, null),
            object : EngineHttpCallback {
                override fun onResponse(response: EngineHttpResponse) {
                    future.complete(Result.success(response))
                }

                override fun onFailure(error: Throwable) {
                    future.complete(Result.failure(error))
                }
            },
        )
        return future.get(10, TimeUnit.SECONDS)
    }

    private fun client(
        configure: OkHttpClient.Builder.() -> Unit = {
        },
    ) = OkHttpEngineClients(OkHttpClient.Builder().dns { listOf(loopback) }.apply(configure).build())

    @Test
    fun aPostWhosePooledConnectionBreaksIsNotSentAgain() {
        answer = { number -> if (number == 1) null else OK }
        val clients = client()
        assertEquals(200, execute(clients, "GET").getOrThrow().status)
        assertTrue(execute(clients, "POST").exceptionOrNull() is IOException)
        assertEquals(listOf(BODY), posts)
        // The client itself stays usable.
        assertEquals(200, execute(clients, "POST").getOrThrow().status)
        assertEquals(listOf(BODY, BODY), posts)
    }

    @Test
    fun aPostAfterAnAnsweredOneIsProtectedAsWell() {
        // The 401 allows one more try; the connection then breaks during that one.
        answer = { number -> if (number == 1) UNAUTHORIZED else null }
        val clients = client { authenticator(credentials) }
        assertTrue(execute(clients, "POST").exceptionOrNull() is IOException)
        assertEquals(2, posts.size)
    }

    @Test
    fun anAuthenticatorStillAnswersAChallenge() {
        answer = { number -> if (number == 1) UNAUTHORIZED else OK }
        assertEquals(200, execute(client { authenticator(credentials) }, "POST").getOrThrow().status)
        assertEquals(listOf(BODY, BODY), posts)
    }

    @Test
    fun aRedirectThatKeepsTheMethodStillCarriesTheBody() {
        answer = { number -> if (number == 1) "HTTP/1.1 307 Temporary Redirect\r\nLocation: /moved/\r\nContent-Length: 0\r\n\r\n" else OK }
        assertEquals(200, execute(client(), "POST").getOrThrow().status)
        assertEquals(listOf(BODY, BODY), posts)
    }

    @Test
    fun anUnreachableAddressDoesNotKeepThePostFromTheNextOne() {
        // Nothing listens on this port at ::1; no byte of the request was sent there.
        val clients = client { dns { listOf(InetAddress.getByName("::1"), loopback) }.fastFallback(false) }
        assertEquals(200, execute(clients, "POST").getOrThrow().status)
        assertEquals(listOf(BODY), posts)
    }

    private companion object {
        const val BODY = "42[\"pay\",100]"
        const val OK = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
        const val UNAUTHORIZED = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n\r\n"

        val credentials =
            Authenticator { _, response ->
                response.request
                    .newBuilder()
                    .header("Authorization", "Basic eDp5")
                    .build()
                    .takeIf { response.request.header("Authorization") == null }
            }
    }
}
