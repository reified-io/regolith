package io.reified.regolith.sdk

import kotlin.time.Duration
import kotlin.test.assertTrue
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.reified.regolith.protocol.ErrorCodes
import io.reified.regolith.protocol.ExecRequest
import io.reified.regolith.protocol.IDEMPOTENCY_KEY_HEADER
import kotlinx.coroutines.runBlocking
import java.net.ConnectException
import java.nio.channels.UnresolvedAddressException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

private const val SANDBOX = "5f2b9c7d1e3a4f6b8c0d2e4f6a8b0c1d"

private const val INFO =
    """{"version":"test","protocol":2,"defaults":{"image":"ghcr.io/example/sandbox:1.0",""" +
        """"resources":{"cpus":1.0,"memoryMb":1024,"homeMb":4096},"network":{"mode":"public","allow":[]},""" +
        """"lifecycle":{"idleStopSeconds":900,"maxSessionSeconds":86400,"retainDays":30},"execTimeoutSeconds":120,"siteDays":30},""" +
        """"limits":{"images":[],"maxCpus":2.0,"maxMemoryMb":4096,"maxHomeMb":16384,"maxSessionSeconds":86400,""" +
        """"maxRetainDays":90,"maxSiteDays":365,"maxExecTimeoutSeconds":3600,"maxFileBytes":1,"maxOutputBytes":1,"maxLabels":32,""" +
        """"unattendedCpuSeconds":600}}"""

private const val EXEC = "0a1b2c3d4e5f60718293a4b5c6d7e8f9"

private const val STARTED =
    """{"frames":[],"nextOffset":0,"complete":false,"exec":{"id":"$EXEC","status":"running",""" +
        """"startedAt":"2026-12-14T12:00:00Z","outputEnd":0,"outputTruncated":false,"stdinOpen":false}}"""

class RegolithClientTest {
    @Test
    fun `a refusal keeps the server's sentence and how long to wait`() = runBlocking {
        val engine = MockEngine {
            respond(
                """{"type":"urn:regolith:error:capacity_exhausted","title":"No session capacity","status":503,"detail":"All 2 sessions are busy","code":"capacity_exhausted"}""",
                HttpStatusCode.ServiceUnavailable,
                headersOf(HttpHeaders.ContentType to listOf("application/problem+json"), HttpHeaders.RetryAfter to listOf("5")),
            )
        }

        RegolithClient("http://localhost", "test-token", HttpClient(engine)).use { client ->
            val refused = assertFailsWith<RegolithException> { client.info() }

            assertEquals(ErrorCodes.CAPACITY_EXHAUSTED, refused.code)
            assertEquals("All 2 sessions are busy", refused.detail)
            assertEquals(5.seconds, refused.retryAfter)
        }
    }

    @Test
    fun `an answer from something in front of the server is kept as it came`() = runBlocking {
        val engine = MockEngine { respond("Bad gateway", HttpStatusCode.BadGateway) }

        RegolithClient("http://localhost", "test-token", HttpClient(engine)).use { client ->
            val refused = assertFailsWith<RegolithException> { client.info() }

            assertEquals("http_502", refused.code)
            assertEquals("Bad gateway", refused.detail)
            assertNull(refused.retryAfter)
        }
    }

    @Test
    fun `no answer is one exception whatever the engine threw, and it names no address`() = runBlocking {
        val failures = listOf(
            ConnectException("Connection refused: 10.0.0.4:8080"),
            UnresolvedAddressException(),
            HttpRequestTimeoutException("http://10.0.0.4:8080/v1/sandboxes/5f2b9c7d1e3a4f6b8c0d2e4f6a8b0c1d/files/content", 120_000),
        )

        for (failure in failures) {
            RegolithClient("http://10.0.0.4:8080", "test-token", HttpClient(MockEngine { throw failure })).use { client ->
                val sandbox = client.sandbox(SANDBOX)
                val operations = listOf<suspend () -> Unit>({ client.info() }, { sandbox.delete() }, { sandbox.files.read("notes/today.txt", 16) })

                for (operation in operations) {
                    val unanswered = assertFailsWith<RegolithConnectionException> { operation() }
                    assertEquals(failure::class, unanswered.cause?.let { it::class })
                    assertFalse("10.0.0.4" in unanswered.message.orEmpty(), unanswered.message)
                }
            }
        }
    }

    @Test
    fun `a read and a start are sent again after no answer, a start with the same key every time`() = runBlocking {
        val keys = mutableListOf<String?>()
        var infoCalls = 0
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/v1/info" && infoCalls++ == 0 -> throw ConnectException("Connection refused")
                request.url.encodedPath == "/v1/info" -> respond(INFO, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> {
                    keys += request.headers[IDEMPOTENCY_KEY_HEADER]
                    if (keys.size < 3) throw ConnectException("Connection refused")
                    respond(STARTED, HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }

        RegolithClient("http://localhost", "test-token", HttpClient(engine)).use { client ->
            assertEquals("test", client.info().version)
            val exec = client.sandbox(SANDBOX).startExec(ExecRequest(shell = "make"))

            assertEquals(EXEC, exec.id)
            assertEquals(3, keys.size)
            assertEquals(1, keys.toSet().size, "the retries carried different keys: $keys")
            assertNotNull(keys.first())
        }
    }

    @Test
    fun `a call that is not safe to repeat is sent once`() = runBlocking {
        var calls = 0
        RegolithClient("http://localhost", "test-token", HttpClient(MockEngine { calls++; throw ConnectException("Connection refused") })).use { client ->
            assertFailsWith<RegolithConnectionException> { client.sandbox(SANDBOX).delete() }

            assertEquals(1, calls)
        }
    }

    // an alias reached this call before ids existed, and nothing stopped it from landing in a path.
    @Test
    fun `anything but an id is refused before it reaches a request path`() {
        RegolithClient("http://localhost", "test-token", HttpClient(MockEngine { respond("", HttpStatusCode.OK) })).use { client ->
            listOf("user-23", "", "../info", SANDBOX.uppercase(), SANDBOX + "0").forEach { raw ->
                assertFailsWith<IllegalArgumentException>(raw) { client.sandbox(raw) }
            }
            assertFailsWith<IllegalArgumentException> { client.sandbox(SANDBOX).exec("user-23") }
            assertEquals(SANDBOX, client.sandbox(SANDBOX).id)
        }
    }

    @Test
    fun `what the server says about itself is read once and can be read again on purpose`() = runBlocking {
        var reads = 0
        val engine = MockEngine {
            reads++
            respond(INFO, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }

        RegolithClient("http://localhost", "test-token", HttpClient(engine)).use { client ->
            repeat(3) { client.info() }
            assertEquals(1, reads)

            client.refreshInfo()

            assertEquals(2, reads)
        }
    }

    @Test
    fun `an answer that is not a server's is a refusal a caller already handles`() = runBlocking<Unit> {
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.BadGateway)) {
            RegolithClient("http://localhost", "test-token", HttpClient(MockEngine { respond("<html>gateway</html>", status) })).use { client ->
                assertEquals("http_${status.value}", assertFailsWith<RegolithException> { client.health() }.code)
                assertEquals("http_${status.value}", assertFailsWith<RegolithException> { client.info() }.code)
            }
        }
    }

    // the server holds no request longer than its own ceiling, so one long wait is several requests.
    @Test
    fun `a read within a budget asks again until the command ends, however long the budget`() = runBlocking {
        val waits = mutableListOf<String?>()
        val engine = MockEngine { request ->
            waits += request.url.parameters["waitSeconds"]
            val complete = waits.size == 3
            val status = if (complete) "finished" else "running"
            respond(STARTED.replace("\"complete\":false", "\"complete\":$complete").replace("\"running\"", "\"$status\""))
        }

        RegolithClient("http://localhost", "test-token", HttpClient(engine)).use { client ->
            val read = client.sandbox(SANDBOX).exec(EXEC).readWithin(budget = Duration.INFINITE, maxChars = 100)

            assertTrue(read.complete)
            assertEquals(listOf<String?>("20", "20", "20"), waits)
        }
    }
}
