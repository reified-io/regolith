package io.reified.regolith.server.publish

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.reified.regolith.pages.PagesConfig
import io.reified.regolith.pages.ReleaseStore
import io.reified.regolith.pages.pagesIntake
import io.reified.regolith.server.domain.RegolithError
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The control plane's client and the pages role's intake, as one contract over a real connection. */
class PagesPublisherTest {
    private val dir: Path = Files.createTempDirectory("regolith-publisher")
    private val token = "test-token-that-is-long-enough-for-pages"
    private val config = PagesConfig.fromEnvironment(
        mapOf("REGOLITH_PAGES_DOMAIN" to "example.test", "REGOLITH_PAGES_TOKEN" to token, "REGOLITH_PAGES_DIR" to dir.resolve("pages").toString()),
    )
    private val intake = embeddedServer(CIO, port = 0, host = "127.0.0.1") { pagesIntake(config, ReleaseStore(config.dir, config.limits)) }.start()
    private val url = "http://127.0.0.1:${runBlocking { intake.engine.resolvedConnectors().first().port }}"

    @AfterTest
    fun close() {
        intake.stop(0, 0)
        dir.toFile().deleteRecursively()
    }

    private fun snapshot(vararg files: Pair<String, String>): Path {
        val snapshot = Files.createTempDirectory(dir, "snapshot")
        for ((path, text) in files) snapshot.resolve(path).also { it.parent.createDirectories() }.writeText(text)

        return snapshot
    }

    @Test
    fun `a directory goes up, is read back, goes up again changed and comes down`() = runBlocking {
        PagesPublisher(url, token).use { publisher ->
            val first = publisher.publish("demo", snapshot("index.html" to "one", "docs/a.html" to "same", "docs/b.html" to "same", "empty.txt" to ""))

            assertEquals(4, first.files)
            assertEquals(11, first.bytes)
            assertEquals(first, publisher.published("demo"))
            assertEquals(listOf("demo"), publisher.sites().map { it.site })
            assertFalse(publisher.publish("demo", snapshot("docs/a.html" to "same")).hasIndex)
            publisher.unpublish("demo")
            assertNull(publisher.published("demo"))
        }
    }

    @Test
    fun `what the role refuses arrives as its own reason, and a role that is not there names no address`() = runBlocking {
        PagesPublisher(url, token).use { publisher ->
            assertFailsWith<RegolithError.Invalid> { publisher.publish("demo", snapshot(".env" to "SECRET=1")) }
        }
        PagesPublisher(url, "another-token-that-is-long-enough-too").use { publisher ->
            assertFailsWith<RegolithError.Unavailable> { publisher.limits() }
        }
        for (nowhere in listOf("http://127.0.0.1:9", "http://pages.invalid:8082")) {
            PagesPublisher(nowhere, token).use { publisher ->
                val gone = assertFailsWith<RegolithError.Unavailable> { publisher.limits() }
                assertFalse(nowhere.removePrefix("http://") in gone.message.orEmpty(), gone.message)
            }
        }
    }
}
