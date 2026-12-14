package io.reified.regolith.server.app

import io.reified.regolith.server.domain.Alias
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecOutcome
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.support.Gate
import io.reified.regolith.server.support.TestServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What is left when a step that changes the host fails halfway: a container that will not go, a home that
 * will not be destroyed, a floor that must come back with a start under way.
 */
class FailuresTest {

    // a container the server forgot would run on with nothing watching it and its slot handed to another.
    @Test
    fun `a session whose container will not go stays known, holds its slot and is stopped on a later tick`() = runBlocking<Unit> {
        TestServer(mapOf("REGOLITH_MAX_SESSIONS" to "1")).use { server ->
            val id = server.sandbox("stubborn").id
            server.sandboxes.start(id)
            server.runtime.unstoppable += id

            assertFailsWith<IllegalStateException> { server.sandboxes.stop(id) }

            val session = server.sessions.get(id)
            assertEquals(StopReason.STOPPED, session?.endReason, "the session left the pool with its container still there")
            assertFailsWith<RegolithError.Unavailable> { server.sandboxes.start(id) }
            val other = server.sandbox("other").id
            assertFailsWith<RegolithError.CapacityExhausted> { server.sandboxes.start(other) }

            server.runtime.unstoppable -= id
            server.sweeper.tick()

            assertNull(server.sessions.get(id))
            assertEquals(StopReason.STOPPED, server.sessions.lastEnd(id)?.reason)
            server.sandboxes.start(other)
        }
    }

    @Test
    fun `the network guard does not put the floor back under a session that would not stop`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("held").id
            server.sandboxes.start(id)
            val guard = NetworkGuard(server.runtime, server.enforcer, server.sandboxes, server.sessions, server.health)
            server.runtime.unstoppable += id
            val installs = server.enforcer.installed.size

            server.enforcer.holds = false
            guard.tick()

            assertEquals(installs, server.enforcer.installed.size, "the floor went back under a session still running")
            assertFalse(server.health.healthy)
            server.runtime.unstoppable -= id
            guard.tick()
            assertNull(server.sessions.get(id))
            assertTrue(server.health.healthy, "the floor came back once the session was gone")
        }
    }

    @Test
    fun `a start under way when the floor is lost is stopped before the floor goes back`() = runBlocking<Unit> {
        TestServer().use { server ->
            val id = server.sandbox("racing").id
            val guard = NetworkGuard(server.runtime, server.enforcer, server.sandboxes, server.sessions, server.health)
            val gate = Gate().also { server.runtime.startGate = it }
            val start = async(Dispatchers.Default) { runCatching { server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null) } }
            gate.reached.await()

            server.enforcer.holds = false
            val tick = async(Dispatchers.Default) { guard.tick() }
            delay(100.milliseconds)
            server.runtime.startGate = null
            gate.open()
            tick.await()

            assertNull(server.sessions.get(id), "a session started on a lost floor outlived its restoration")
            assertEquals(StopReason.POLICY_FAILED, server.sessions.lastEnd(id)?.reason)
            start.await().getOrNull()?.let { exec ->
                assertEquals(ExecOutcome.Interrupted(StopReason.POLICY_FAILED), server.execs.await(id, exec.id, 10.seconds).outcome)
            }
        }
    }

    @Test
    fun `a delete whose home cannot be destroyed leaves the sandbox usable, under its alias`() = runBlocking {
        TestServer().use { server ->
            val sandbox = server.sandbox("kept")
            server.homes.stuck += sandbox.id

            assertFailsWith<IllegalStateException> { server.sandboxes.delete(sandbox.id) }

            assertEquals(sandbox.id, server.sandboxes.byAlias(Alias.parse("kept"))?.id)
            server.homes.stuck -= sandbox.id
            server.sandboxes.start(sandbox.id)
            server.sandboxes.delete(sandbox.id)
            assertNull(server.sandboxes.find(sandbox.id))
        }
    }

    // two records must never claim one alias: after a restart either could win it.
    @Test
    fun `an alias taken while a delete was failing stays with the sandbox that took it`() = runBlocking {
        TestServer().use { server ->
            val first = server.sandbox("contested").id
            server.homes.stuck += first
            val gate = Gate().also { server.homes.destroyGate = it }
            val delete = async(Dispatchers.Default) { runCatching { server.sandboxes.delete(first) } }
            gate.reached.await()

            val second = server.sandbox("contested").id
            server.homes.destroyGate = null
            gate.open()

            assertTrue(delete.await().isFailure)
            assertTrue(first != second)
            assertEquals(second, server.sandboxes.byAlias(Alias.parse("contested"))?.id)
            assertNull(server.sandboxes.require(first).alias, "the failed delete took its alias back from its new holder")
        }
    }

    @Test
    fun `a second delete answers once the first is done, not before`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("twice").id
            val gate = Gate().also { server.homes.destroyGate = it }
            val first = async(Dispatchers.Default) { server.sandboxes.delete(id) }
            gate.reached.await()

            val second = async(Dispatchers.Default) { server.sandboxes.delete(id) }
            delay(100.milliseconds)
            assertFalse(second.isCompleted, "the second delete answered while the first was still taking the home apart")
            server.homes.destroyGate = null
            gate.open()
            first.await()
            second.await()

            assertNull(server.sandboxes.find(id))
        }
    }

    @Test
    fun `every command in a container that died says so, not only the one that noticed first`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("crowded").id
            val one = server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null)
            val two = server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null)

            server.runtime.exitContainer(id)

            for (exec in listOf(one, two)) {
                assertEquals(ExecOutcome.Interrupted(StopReason.CONTAINER_EXITED), server.execs.await(id, exec.id, 10.seconds).outcome)
            }
        }
    }

    @Test
    fun `a command that cannot start leaves no record behind`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("broken").id
            server.sandboxes.start(id)
            server.runtime.sessions -= id

            assertFailsWith<IllegalStateException> { server.execs.start(id, ExecRequest(ExecCommand.Shell("echo hi")), "key-1") }

            assertEquals(emptyList(), server.execs.list(id))
        }
    }
}
