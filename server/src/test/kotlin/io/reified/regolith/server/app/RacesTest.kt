package io.reified.regolith.server.app

import io.reified.regolith.server.domain.Cidr
import io.reified.regolith.server.domain.Exec
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.ports.StateStore
import io.reified.regolith.server.support.Gate
import io.reified.regolith.server.support.TestServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Work on one sandbox that arrives from two sides at once. Each test stops one side at a gate in a fake,
 * sends the other, and checks what is left once both are done.
 */
class RacesTest {

    @Test
    fun `a delete that comes while a command starts its session leaves no session and no home behind`() = runBlocking<Unit> {
        TestServer().use { server ->
            val id = server.sandbox("racing").id
            val gate = Gate().also { server.runtime.startGate = it }
            val start = async(Dispatchers.Default) { server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null) }
            gate.reached.await()

            val delete = async(Dispatchers.Default) { server.sandboxes.delete(id) }
            // the delete waits for the lock the starting command holds, rather than running beside it.
            delay(100.milliseconds)
            server.runtime.startGate = null
            gate.open()
            start.await()
            delete.await()

            assertNull(server.sandboxes.find(id))
            assertNull(server.sessions.get(id))
            assertTrue(id !in server.runtime.sessions, "a container outlived its sandbox")
            assertFalse(server.homes.disks.containsKey(id), "a home outlived its sandbox, and the next start would refuse it")
            assertFailsWith<RegolithError.NotFound> { server.execs.start(id, ExecRequest(ExecCommand.Shell("echo hi")), null) }
        }
    }

    @Test
    fun `a policy change that comes while a session starts is the policy the session runs with`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("tightened").id
            val gate = Gate().also { server.runtime.startGate = it }
            val start = async(Dispatchers.Default) { server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null) }
            gate.reached.await()

            val patch = async(Dispatchers.Default) { server.sandboxes.update(id, SandboxPatch(network = NetworkPolicy.None)) }
            delay(100.milliseconds)
            server.runtime.startGate = null
            gate.open()
            start.await()
            patch.await()

            assertTrue(server.sessions.get(id) != null)
            assertTrue(id !in server.runtime.attached, "the session kept the network it was started with")
            assertNull(server.enforcer.applied[id])
        }
    }

    @Test
    fun `a policy that cannot be put on a running session stops it, and the record keeps what was asked`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("refused").id
            server.sandboxes.start(id)
            server.enforcer.applyFails = true
            val allowlist = NetworkPolicy.Allowlist(listOf(Cidr.parse("140.82.112.0/20")))

            val updated = server.sandboxes.update(id, SandboxPatch(network = allowlist))

            assertEquals(allowlist, updated.network)
            assertNull(server.sessions.get(id), "a session ran on a policy it was not given")
            assertEquals(StopReason.POLICY_FAILED, server.sessions.lastEnd(id)?.reason)
        }
    }

    // a start that needs a slot may hold its own sandbox's lock while it looks for one, so it must never wait
    // for another's: that one may be waiting for a slot in turn.
    @Test
    fun `a start that needs a slot skips a sandbox whose lock is held instead of waiting for it`() = runBlocking {
        TestServer(mapOf("REGOLITH_MAX_SESSIONS" to "1")).use { server ->
            val busy = server.sandbox("busy").id
            server.sandboxes.start(busy)
            val gate = Gate().also { server.enforcer.applyGate = it }
            val allowlist = NetworkPolicy.Allowlist(listOf(Cidr.parse("140.82.112.0/20")))
            val patch = async(Dispatchers.Default) { server.sandboxes.update(busy, SandboxPatch(network = allowlist)) }
            gate.reached.await()
            val other = server.sandbox("other").id

            withTimeout(5.seconds) { assertFailsWith<RegolithError.CapacityExhausted> { server.sandboxes.start(other) } }

            server.enforcer.applyGate = null
            gate.open()
            patch.await()
            assertTrue(server.sessions.get(busy) != null)
        }
    }

    @Test
    fun `a command whose outcome cannot be recorded still lets go of its session`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("full-disk").id
            val failing = object : StateStore by server.store {
                override suspend fun save(exec: Exec) {
                    if (exec.finished) throw IOException("No space left on device")
                    server.store.save(exec)
                }
            }
            val execs = Execs(failing, server.sandboxes, server.runtime, server.config, server.clock, server.scope)

            val exec = execs.start(id, ExecRequest(ExecCommand.Shell("echo hi")), null)
            val done = execs.await(id, exec.id, 10.seconds)

            assertTrue(done.finished)
            assertFalse(checkNotNull(server.sessions.get(id)).busy, "the lease of a command nobody could record stayed open")
        }
    }

    @Test
    fun `an ephemeral sandbox counts from its last use, not from the last one written to disk`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("brief", SandboxRequest(lifecycle = LifecycleRequest(idleStop = 60.seconds, retain = 0.days))).id
            server.clock.advance(50.seconds)
            server.execs.await(id, server.execs.start(id, ExecRequest(ExecCommand.Shell("echo hi")), null).id, 10.seconds)
            server.sandboxes.stop(id)

            server.clock.advance(20.seconds)
            server.sweeper.tick()
            assertTrue(server.sandboxes.find(id) != null, "deleted 20 seconds after its last use, with an idle window of 60")

            server.clock.advance(60.seconds)
            server.sweeper.tick()
            assertNull(server.sandboxes.find(id))
        }
    }

    @Test
    fun `a publish that finishes after its sandbox was deleted takes its site down again`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("vanishing").id
            server.runtime.place(id, "/home/sandbox/dist/index.html", "<h1>gone</h1>")
            val gate = Gate().also { server.publisher.publishGate = it }
            val publish = async(Dispatchers.Default) { runCatching { server.sites.publish(id, "dist", until = null) } }
            gate.reached.await()

            server.sandboxes.delete(id)
            server.publisher.publishGate = null
            gate.open()

            assertTrue(publish.await().isFailure)
            assertEquals(emptyMap(), server.publisher.sites, "a site was left up with no record to take it down")
        }
    }

    @Test
    fun `a stop decided about one session never ends the one started after it`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("replaced").id
            server.sandboxes.start(id)
            val first = checkNotNull(server.sessions.get(id))
            server.sandboxes.stop(id)
            server.sandboxes.start(id)

            assertFalse(server.sandboxes.stopSession(id, first, StopReason.SESSION_EXPIRED))
            assertTrue(server.sessions.get(id) != null)
        }
    }
}
