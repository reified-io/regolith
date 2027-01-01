package io.reified.regolith.server.support

import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.reified.regolith.sdk.RegolithClient
import io.reified.regolith.server.app.Execs
import io.reified.regolith.server.app.Health
import io.reified.regolith.server.app.OrphanHomes
import io.reified.regolith.server.app.SandboxFiles
import io.reified.regolith.server.app.SitePublishing
import io.reified.regolith.server.app.Sandboxes
import io.reified.regolith.server.app.Services
import io.reified.regolith.server.app.Sessions
import io.reified.regolith.server.app.Sweeper
import io.reified.regolith.server.app.SandboxRequest
import io.reified.regolith.server.config.ServerConfig
import io.reified.regolith.server.domain.Alias
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.http.regolithApi
import io.reified.regolith.server.store.FileStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.nio.file.Path

const val TEST_TOKEN = "test-token-that-is-long-enough-for-regolith"

/** A complete application over fakes and a real state store in a temporary directory. */
class TestServer(
    private val env: Map<String, String> = emptyMap(),
    val clock: MutableClock = MutableClock(),
    val stateDir: Path = Files.createTempDirectory("regolith-test"),
    val homes: FakeHomes = FakeHomes(),
) : AutoCloseable {

    val config = ServerConfig.fromEnvironment(
        mapOf("REGOLITH_TOKEN" to TEST_TOKEN, "REGOLITH_STATE_DIR" to stateDir.toString()) + env,
        version = "test",
    )
    val runtime = FakeRuntime()
    val enforcer = FakeEnforcer()
    val health = Health()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val store = FileStateStore.open(stateDir, config.namespace)
    val sessions = Sessions(runtime, homes, enforcer, health, clock, config.maxSessions, config.images)
    val publisher = FakePublisher()
    val sandboxes = Sandboxes(store, sessions, homes, publisher, config, clock)
    val execs = Execs(store, sandboxes, runtime, config, clock, scope)
    val files = SandboxFiles(sandboxes, runtime, config)
    val sites = SitePublishing(sandboxes, runtime, config, publisher, health, clock)
    val orphans = OrphanHomes(sandboxes, homes, store)
    val sweeper = Sweeper(sandboxes, sessions, execs, sites, clock)
    val services = Services(config, "test", health, sandboxes, sessions, execs, files, sites)

    /** A sandbox filed under [alias], as a caller would make one. */
    suspend fun sandbox(alias: String, request: SandboxRequest = SandboxRequest()): Sandbox =
        sandboxes.create(Alias.parse(alias), request).first

    /** The label the pages role serves this sandbox's site at, once it has published one. */
    fun siteOf(id: SandboxId): String = checkNotNull(sandboxes.require(id).site) { "Sandbox `$id` has published nothing" }.label.value

    /** Starts another server on the homes and the state as they are on the disk this moment, as if this one were killed in it. */
    suspend fun killed(): TestServer {
        val copy = Files.createTempDirectory("regolith-test")
        stateDir.toFile().copyRecursively(copy.toFile(), overwrite = true)
        close()
        val next = TestServer(env, clock, copy, homes)
        next.sandboxes.load()
        next.orphans.requireNone()
        next.execs.recover(next.sandboxes.all())
        next.sites.recover()
        next.orphans.dropUnfinished()

        return next
    }

    override fun close() {
        scope.cancel()
        store.close()
        stateDir.toFile().deleteRecursively()
    }
}

/** Runs [block] against the api of a fresh [TestServer], through the real sdk. */
fun apiTest(
    env: Map<String, String> = emptyMap(),
    block: suspend ApplicationTestBuilder.(server: TestServer, client: RegolithClient) -> Unit,
) {
    TestServer(env).use { server ->
        testApplication {
            application { regolithApi(server.services) }
            val client = RegolithClient("http://localhost", TEST_TOKEN, createClient {})
            block(server, client)
        }
    }
}
