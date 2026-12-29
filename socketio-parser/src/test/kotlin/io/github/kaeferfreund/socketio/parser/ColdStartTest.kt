package io.github.kaeferfreund.socketio.parser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

/**
 * Whatever a process parses or creates first must work: the value classes initialize each other,
 * so each test loads them into a class loader of its own.
 */
class ColdStartTest {
    private fun <T> cold(block: (ClassLoader) -> T): T {
        val classPath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        return URLClassLoader(classPath.toTypedArray(), ClassLoader.getPlatformClassLoader()).use(block)
    }

    private fun ClassLoader.parse(json: String): String =
        loadClass("io.github.kaeferfreund.socketio.parser.SocketIOJson").getMethod("parse", String::class.java).invoke(null, json).toString()

    @ParameterizedTest
    @ValueSource(strings = ["true", "false", "null", "1", "1.5", "\"text\"", "[]", "{}", "[true]", """{"ok":true}""", """["event",false]"""])
    fun theFirstValueCanBeAnything(json: String) {
        assertEquals(json, cold { it.parse(json).trim('"') }.let { if (json.startsWith('"')) "\"$it\"" else it })
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["SocketIOValue", "SocketIOValue\$Bool", "SocketIOValue\$Number", "SocketIOValue\$Object", "SocketIOValue\$Array", "SocketIOValue\$Null"],
    )
    fun everyValueClassCanBeTheFirstOne(name: String) =
        cold { loader ->
            Class.forName("io.github.kaeferfreund.socketio.parser.$name", true, loader)
            assertEquals("true", loader.parse("true"))
        }

    @Test
    fun severalThreadsCanStartAtOnce() {
        repeat(20) {
            cold { loader ->
                val inputs = listOf("true", "{}", "[]", "1", "null")
                val barrier = CyclicBarrier(inputs.size)
                val parsed = ConcurrentHashMap<String, String>()
                val threads =
                    inputs.map { json ->
                        thread(isDaemon = true) {
                            barrier.await()
                            parsed[json] = loader.parse(json)
                        }
                    }
                threads.forEach { it.join(10_000) }
                assertTrue(threads.none { it.isAlive }, "the value classes deadlock")
                assertEquals(inputs.associateWith { it }, parsed)
            }
        }
    }
}
