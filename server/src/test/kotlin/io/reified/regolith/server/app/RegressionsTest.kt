package io.reified.regolith.server.app

import io.reified.regolith.server.domain.Cidr
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecOutcome
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.ports.Signal
import io.reified.regolith.server.support.Gate
import io.reified.regolith.server.support.TestServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Sequences that once lost something, each written down as the sequence it was. */
class RegressionsTest {
    @Test
    fun `retention counts from the end of a long command, not from its start`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("builder", SandboxRequest(lifecycle = LifecycleRequest(idleStop = 1.minutes, retain = Duration.ZERO))).id
            server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep"), timeout = 30.minutes), null)
            server.clock.advance(20.minutes)
            server.sandboxes.stop(id)

            server.sweeper.tick()
            assertNotNull(server.sandboxes.find(id), "the sandbox went with what its command had just made")
            server.clock.advance(61.seconds)
            server.sweeper.tick()
            assertNull(server.sandboxes.find(id))
        }
    }

    @Test
    fun `restoring a snapshot of a larger home makes the sandbox that large again`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("resized", SandboxRequest(homeMb = 1024)).id
            server.sandboxes.start(id)
            val small = server.sandboxes.snapshot(id, null)
            server.sandboxes.update(id, SandboxPatch(resources = ResourcesRequest(homeMb = 2048)))
            server.sandboxes.start(id)
            val large = server.sandboxes.snapshot(id, null)
            server.sandboxes.restore(id, small.id)
            server.sandboxes.update(id, SandboxPatch(resources = ResourcesRequest(homeMb = 1024)))

            assertEquals(2048, server.sandboxes.restore(id, large.id).resources.homeMb)
            server.sandboxes.start(id)
        }
    }

    @Test
    fun `a cancel kills what a command left behind, and lets go of a command it cannot find`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("canceled").id
            val parent = server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null)
            val hidden = server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep"), timeout = 30.minutes), null)
            server.runtime.unmarked += hidden.id

            server.execs.cancel(id, parent.id)
            server.execs.cancel(id, hidden.id)

            assertEquals(ExecOutcome.Canceled, server.execs.await(id, parent.id, 3.seconds).outcome, "a cancel waited for what it need not")
            assertEquals(ExecOutcome.Canceled, server.execs.await(id, hidden.id, 20.seconds).outcome)
            withTimeout(20.seconds) { while (parent.id to Signal.KILL !in server.runtime.signals) delay(50) }
        }
    }

    @Test
    fun `one container that will not go does not keep the cpu guard from the others`() = runBlocking {
        TestServer().use { server ->
            val guard = CpuGuard(server.sessions, server.runtime, server.clock, 60.seconds, server.sandboxes::stopIfIdle)
            val ids = listOf("first", "second").map { server.sandbox(it).id }
            for (id in ids) server.sandboxes.start(id)
            server.clock.advance(1.seconds)
            guard.tick()
            for (id in ids) server.runtime.cpu[id] = 120_000_000
            server.runtime.unstoppable += ids
            server.clock.advance(30.seconds)

            guard.tick()

            assertEquals(listOf(StopReason.CPU_LIMIT, StopReason.CPU_LIMIT), ids.map { server.sessions.get(it)?.endReason })
        }
    }

    @Test
    fun `a first publish whose answer is lost leaves no site nobody knows of`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("lost").id
            server.runtime.place(id, "/home/sandbox/dist/index.html", "hi")
            server.publisher.answerLost = true

            assertFailsWith<RegolithError.Unavailable> { server.sites.publish(id, "dist", until = null) }

            assertEquals(emptyMap(), server.publisher.sites)
            assertNull(server.sandboxes.require(id).site)
            assertEquals(0, Files.list(server.stateDir.resolve("publish")).use { it.count() })
        }
    }

    @Test
    fun `a sweep does not wait for a publish that hangs`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("hanging").id
            server.runtime.place(id, "/home/sandbox/dist/index.html", "hi")
            server.sites.publish(id, "dist", until = server.clock.now() + 1.minutes)
            val gate = Gate().also { server.publisher.publishGate = it }
            val publish = async(Dispatchers.Default) { runCatching { server.sites.publish(id, "dist", until = null) } }
            gate.reached.await()
            server.clock.advance(2.minutes)

            withTimeout(5.seconds) { server.sweeper.tick() }

            gate.open()
            publish.await()
        }
    }

    // the variables are the caller's, and a container's own environment reaches the server's helpers as well.
    @Test
    fun `a command gets the environment its session started with, and its own over it`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("env", SandboxRequest(env = mapOf("A" to "sandbox", "B" to "sandbox"))).id
            server.sandboxes.start(id)
            server.sandboxes.update(id, SandboxPatch(env = mapOf("A" to "later")))
            server.execs.start(id, ExecRequest(ExecCommand.Shell("echo"), env = mapOf("B" to "command")), null)

            assertEquals(mapOf("A" to "sandbox", "B" to "command"), server.runtime.ran.single().env)
        }
    }

    @Test
    fun `a running session is held still from its new address to the rules for it`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("attached", SandboxRequest(network = NetworkPolicy.None)).id
            server.sandboxes.start(id)
            val gate = Gate().also { server.enforcer.applyGate = it }
            val patch = async(Dispatchers.Default) {
                server.sandboxes.update(id, SandboxPatch(network = NetworkPolicy.Allowlist(listOf(Cidr.parse("140.82.112.0/20")))))
            }
            gate.reached.await()

            assertTrue(id in server.runtime.frozen, "what runs in the session ran on an address with no rules of its own")
            gate.open()
            patch.await()
            assertTrue(id !in server.runtime.frozen)
        }
    }

    @Test
    fun `a session that could not be given its policy never runs again`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("unconfined", SandboxRequest(network = NetworkPolicy.None)).id
            server.sandboxes.start(id)
            server.enforcer.applyFails = true
            server.runtime.unstoppable += id

            assertFailsWith<IllegalStateException> { server.sandboxes.update(id, SandboxPatch(network = NetworkPolicy.Public)) }

            assertTrue(id in server.runtime.frozen, "its processes ran on with an address and no rules of their own")
            assertEquals(StopReason.POLICY_FAILED, server.sessions.get(id)?.endReason)
        }
    }

    @Test
    fun `an outcome that could not be written is written once it can be`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("diskless").id
            val exec = server.execs.start(id, ExecRequest(ExecCommand.Shell("sleep")), null)
            val record = server.stateDir.resolve("sandboxes/$id/execs/${exec.id}.json")
            // a directory in the record's place, which no rename goes over.
            Files.delete(record)
            Files.createDirectories(record.resolve("in-the-way"))
            server.execs.cancel(id, exec.id)
            assertEquals(ExecOutcome.Canceled, server.execs.await(id, exec.id, 10.seconds).outcome)

            record.toFile().deleteRecursively()
            server.sweeper.tick()

            assertEquals(ExecOutcome.Canceled, server.store.exec(id, exec.id)?.outcome)
        }
    }

    @Test
    fun `a body that ends before its declared length replaces nothing`() = runBlocking {
        TestServer().use { server ->
            val id = server.sandbox("upload").id
            server.files.write(id, "notes.txt", "the whole file".byteInputStream(), declaredBytes = 14)

            assertFailsWith<RegolithError.Invalid> { server.files.write(id, "notes.txt", "the wh".byteInputStream(), declaredBytes = 14) }

            assertEquals("the whole file", server.runtime.content(id, "/home/sandbox/notes.txt"))
        }
    }
}
