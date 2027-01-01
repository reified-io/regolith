package io.reified.regolith.server.app

import io.reified.regolith.server.domain.Alias
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecOutcome
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.support.Gate
import io.reified.regolith.server.support.TestServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What a server finds on the disk of one that was killed, and makes of it. */
class RestartTest {
    @Test
    fun `a command the server died with is closed as interrupted, and says its output was cut when it was`() = runBlocking {
        val first = TestServer(mapOf("REGOLITH_MAX_OUTPUT_MB" to "1"))
        val id = first.sandbox("worker").id
        val quiet = first.execs.start(id, ExecRequest(ExecCommand.Shell("echo hi; sleep")), null)
        val loud = first.execs.start(id, ExecRequest(ExecCommand.Shell("bytes 3000000; sleep")), null)
        // the record on the disk, which is all the next server has.
        withTimeout(10.seconds) { while (first.store.exec(id, loud.id)?.outputTruncated != true || first.execs.get(id, quiet.id).outputEnd == 0L) delay(10) }

        first.killed().use { server ->
            for (exec in listOf(quiet, loud)) {
                assertEquals(ExecOutcome.Interrupted(StopReason.SERVER_RESTARTED), server.execs.get(id, exec.id).outcome)
            }
            assertEquals(false, server.execs.get(id, quiet.id).outputTruncated)
            assertTrue(server.execs.get(id, loud.id).outputTruncated, "the tail died with the server, and the record does not say so")
            val page = server.execs.read(id, quiet.id, ReadFrom.Offset(0), 1024, Duration.ZERO)
            assertEquals("hi\n", page.frames.single().text)
        }
    }

    // the home is made before the record, so what a killed copy leaves looks like somebody's files.
    @Test
    fun `a copy cut short leaves no home that keeps the next server from starting`() = runBlocking {
        val first = TestServer()
        val source = first.sandbox("source").id
        val snapshot = first.sandboxes.snapshot(source, null)
        val gate = Gate().also { first.homes.cloneGate = it }
        val copy = async(Dispatchers.Default) { runCatching { first.sandboxes.create(null, SandboxRequest(from = SnapshotRef(source, snapshot.id))) } }
        gate.reached.await()
        val target = first.homes.cloned.single()
        first.homes.disks[target] = 4096

        first.killed().use { server ->
            assertTrue(target in server.homes.destroyed)
            assertEquals(listOf(source), server.homes.list())
            assertEquals(emptyList(), server.store.unfinished())
        }
        copy.cancel()
    }

    // what a lost record once named is not in the one an adopted home is given, and is somebody's all the same.
    @Test
    fun `a snapshot cut short goes, and one the record merely does not name stays`() = runBlocking {
        val first = TestServer()
        val id = first.sandbox("copied").id
        val kept = first.sandboxes.snapshot(id, null).id
        first.store.save(first.sandboxes.require(id).copy(snapshots = emptyList()))
        val gate = Gate().also { first.homes.snapshotGate = it }
        val copy = async(Dispatchers.Default) { runCatching { first.sandboxes.snapshot(id, null) } }
        gate.reached.await()

        first.killed().use { server -> assertEquals(listOf(id to kept), server.homes.snapshots.keys.toList()) }
        copy.cancel()
    }

    @Test
    fun `an alias found on two records belongs to the newer sandbox`() = runBlocking {
        val first = TestServer()
        val older = first.sandbox("mine")
        first.clock.advance(1.minutes)
        val newer = first.sandbox("other")
        first.store.save(newer.copy(alias = Alias.parse("mine")))

        first.killed().use { server ->
            assertEquals(newer.id, server.sandboxes.byAlias(Alias.parse("mine"))?.id)
            assertNull(server.sandboxes.require(older.id).alias)
            assertNull(server.store.sandboxes().single { it.id == older.id }.alias)
        }
    }

    // a use is on disk at most once a minute, so right after a start the record may be older than the work was.
    @Test
    fun `an ephemeral sandbox used just before a restart is kept for its idle window after it`() = runBlocking {
        val first = TestServer()
        val id = first.sandbox("brief", SandboxRequest(lifecycle = LifecycleRequest(idleStop = 30.seconds, retain = Duration.ZERO))).id
        first.clock.advance(25.seconds)
        first.sandboxes.start(id)
        first.clock.advance(10.seconds)

        first.killed().use { server ->
            server.sweeper.tick()
            assertNotNull(server.sandboxes.find(id), "a sandbox used ten seconds ago went")
            server.clock.advance(31.seconds)
            server.sweeper.tick()
            assertNull(server.sandboxes.find(id))
        }
    }

    @Test
    fun `a directory a delete left without its record is swept`() = runBlocking {
        val first = TestServer()
        val leftover = first.stateDir.resolve("sandboxes").resolve(SandboxId.random().value).resolve("execs")
        leftover.toFile().mkdirs()

        first.killed().use { assertTrue(!leftover.parent.toFile().exists()) }
    }
}
