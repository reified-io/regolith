package io.reified.regolith.server.http

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.reified.regolith.server.support.TEST_TOKEN
import io.reified.regolith.server.support.TestServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What only a real connection shows: the test host never breaks one. */
class WireTest {
    @Test
    fun `an upload whose connection breaks leaves the file as it was`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("broken-upload").id
            server.files.write(id, "notes.txt", "the whole file".byteInputStream(), declaredBytes = null)
            val engine = embeddedServer(CIO, port = 0, host = "127.0.0.1") { regolithApi(server.services) }.start()

            try {
                Socket(InetAddress.getLoopbackAddress(), engine.engine.resolvedConnectors().first().port).use { socket ->
                    val head = "PUT /v1/sandboxes/$id/files/content?path=notes.txt HTTP/1.1\r\nHost: localhost\r\n" +
                        "Authorization: Bearer $TEST_TOKEN\r\nContent-Length: 1000\r\n\r\n"
                    socket.getOutputStream().write((head + "a fragment").toByteArray())
                    socket.shutdownOutput()
                    socket.soTimeout = 5000
                    val answer = socket.getInputStream().readAllBytes().decodeToString()
                    assertTrue(answer.isEmpty() || "400" in answer.lines().first(), answer)
                }
                // the one that made the file and the one that broke: an answer cut short says nothing of the handler.
                withTimeout(5.seconds) { while (server.runtime.uploads.get() < 2) delay(10) }
                assertEquals("the whole file", server.runtime.content(id, "/home/sandbox/notes.txt"))
            } finally {
                engine.stop(0, 0)
            }
        }
    }
}
