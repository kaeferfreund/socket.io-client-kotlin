package io.github.kaeferfreund.socketio.okhttp

import io.github.kaeferfreund.socketio.engineio.EngineHttpCallback
import io.github.kaeferfreund.socketio.engineio.EngineHttpRequest
import io.github.kaeferfreund.socketio.engineio.EngineHttpResponse
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okio.Buffer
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
        url: String = "http://server.test:${listening.localPort}/socket.io/",
    ): Result<EngineHttpResponse> {
        val future = CompletableFuture<Result<EngineHttpResponse>>()
        val body = if (method == "POST") BODY else null
        clients.execute(
            EngineHttpRequest(method, url, emptyList(), body, null),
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
        for (clients in listOf(client(), client { addInterceptor(wrapping) })) {
            posts.clear()
            assertEquals(200, execute(clients, "GET").getOrThrow().status)
            assertTrue(execute(clients, "POST").exceptionOrNull() is IOException)
            assertEquals(listOf(BODY), posts)
            // The client itself stays usable.
            assertEquals(200, execute(clients, "POST").getOrThrow().status)
            assertEquals(listOf(BODY, BODY), posts)
        }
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
        answer = { number -> if (number == 1) MOVED else OK }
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
        const val MOVED = "HTTP/1.1 307 Temporary Redirect\r\nLocation: /moved/\r\nContent-Length: 0\r\n\r\n"
        const val UNAUTHORIZED = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n\r\n"

        /** Replaces the body by one that passes the bytes on, and nothing else. */
        val wrapping = wrapping { false }

        fun wrapping(oneShot: (RequestBody) -> Boolean) =
            Interceptor { chain ->
                val request = chain.request()
                val body = request.body ?: return@Interceptor chain.proceed(request)
                val wrapped =
                    object : RequestBody() {
                        override fun contentType() = body.contentType()

                        override fun contentLength() = body.contentLength()

                        override fun isOneShot() = oneShot(body)

                        override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
                    }
                chain.proceed(request.newBuilder().method(request.method, wrapped).build())
            }

        val credentials =
            Authenticator { _, response ->
                response.request
                    .newBuilder()
                    .header("Authorization", "Basic eDp5")
                    .build()
                    .takeIf { response.request.header("Authorization") == null }
            }
    }

    @Test
    fun aServerThatIsBusyDoesNotGetThePostTwice() {
        // OkHttp repeats a 408, and a 503 with "Retry-After: 0"; a proxy may answer so for a request it passed on.
        for (status in listOf("408 Request Timeout", "503 Service Unavailable")) {
            answer = { number -> if (number == 1) "HTTP/1.1 $status\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n" else OK }
            // An interceptor of the application may hide that the body can be sent only once.
            for (clients in listOf(client(), client { addInterceptor(wrapping) }, client { addNetworkInterceptor(wrapping) })) {
                posts.clear()
                execute(clients, "GET")
                assertEquals(status.take(3).toInt(), execute(clients, "POST").getOrThrow().status)
                assertEquals(listOf(BODY), posts)
            }
        }
    }

    @Test
    fun aBodyThatAnInterceptorMadeReadableOnceIsNotReadAgain() {
        val once =
            Interceptor { chain ->
                val content = Buffer().writeUtf8(BODY)
                val body =
                    object : RequestBody() {
                        override fun contentType() = null

                        override fun contentLength() = BODY.length.toLong()

                        override fun isOneShot() = true

                        override fun writeTo(sink: okio.BufferedSink) = sink.write(content, contentLength())
                    }
                chain.proceed(chain.request().newBuilder().post(body).build())
            }
        // The 401 is reported as it is, instead of a second read that finds nothing.
        answer = { number -> if (number == 1) UNAUTHORIZED else OK }
        assertEquals(401, execute(client { authenticator(credentials).addInterceptor(once) }, "POST").getOrThrow().status)
        assertEquals(listOf(BODY), posts)
        posts.clear()
        answer = { MOVED }
        val refused = execute(client { addInterceptor(once) }, "POST").exceptionOrNull()
        assertTrue(refused?.message.orEmpty().contains("readable only once"), "$refused")
        assertEquals(listOf(BODY), posts)
    }

    /** Sends a GET and then a POST over HTTP/2, whose stream the server resets with [errorCode] at first. */
    private fun postOnAResetStream(
        errorCode: Int,
        check: (Result<EngineHttpResponse>, MockWebServer) -> Unit,
    ) = MockWebServer().use { server ->
        server.protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        server.enqueue(MockResponse(body = "ok"))
        // Not onRequestStart: it resets the stream before it takes this response from the queue, so a fast retry gets it again.
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseStream(errorCode)).build())
        server.enqueue(MockResponse(body = "ok"))
        server.start()
        val clients = client { protocols(server.protocols) }
        val url = "http://server.test:${server.port}/socket.io/"
        assertEquals(200, execute(clients, "GET", url).getOrThrow().status)
        check(execute(clients, "POST", url), server)
    }

    @Test
    fun aPostWhoseStreamTheServerRefusedIsSentAgain() =
        // REFUSED_STREAM: the server did not process it, for example because it is closing the connection.
        postOnAResetStream(errorCode = 7) { result, server ->
            assertEquals(200, result.getOrThrow().status)
            assertEquals(3, server.requestCount)
        }

    @Test
    fun aPostWhoseStreamBrokeIsNotSentAgain() =
        // INTERNAL_ERROR says nothing about what the server already did.
        postOnAResetStream(errorCode = 2) { result, server ->
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(2, server.requestCount)
        }

    @Test
    fun anAuthenticatorMayReadTheBodyAndAnInterceptorMayWrapIt() {
        val signing =
            Authenticator { route, response ->
                response.request.body!!.writeTo(okio.Buffer())
                credentials.authenticate(route, response)
            }
        for (clients in listOf(
            client { authenticator(signing) },
            client { authenticator(credentials).addNetworkInterceptor(wrapping) },
            client { authenticator(credentials).addInterceptor(wrapping) },
            client { authenticator(credentials).addInterceptor(wrapping { it.isOneShot() }) },
        )) {
            for (first in listOf(UNAUTHORIZED, MOVED)) {
                posts.clear()
                answer = { number -> if (number == 1) first else OK }
                assertEquals(200, execute(clients, "POST").getOrThrow().status)
                assertEquals(listOf(BODY, BODY), posts)
            }
        }
    }
}
