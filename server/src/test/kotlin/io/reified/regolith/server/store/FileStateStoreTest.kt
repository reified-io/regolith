package io.reified.regolith.server.store

import io.reified.regolith.server.domain.Exec
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.ExecOutcome
import io.reified.regolith.server.domain.ImagePolicy
import io.reified.regolith.server.domain.Lifecycle
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.PlatformFloor
import io.reified.regolith.server.domain.Alias
import io.reified.regolith.server.domain.Cidr
import io.reified.regolith.server.domain.Resources
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.Snapshot
import io.reified.regolith.server.domain.SnapshotId
import io.reified.regolith.server.domain.SnapshotNote
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class FileStateStoreTest {
    private val root = Files.createTempDirectory("regolith-store")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private val sandbox = Sandbox(
        id = SandboxId.random(),
        alias = Alias.parse("keeper"),
        imagePolicy = ImagePolicy.Pin("example/sandbox:1"),
        resources = Resources(1.5, 1024, 4096),
        network = NetworkPolicy.Allowlist(listOf(Cidr.parse("140.82.112.0/20"))),
        lifecycle = Lifecycle(15.minutes, 1.days, 14.days),
        env = mapOf("LANG" to "C.UTF-8"),
        labels = mapOf("team" to "core"),
        createdAt = Instant.parse("2026-09-13T12:00:00Z"),
        lastUsedAt = Instant.parse("2026-09-13T12:30:00Z"),
    )

    @Test
    fun `records survive a reopen and deletion takes everything`() = runBlocking {
        val exec = Exec(
            id = ExecId.random(),
            sandbox = sandbox.id,
            command = ExecCommand.Argv(listOf("make", "test")),
            cwd = "/home/sandbox",
            env = emptyMap(),
            timeout = 2.minutes,
            stdin = false,
            idempotencyKey = "k1",
            startedAt = sandbox.lastUsedAt,
            outcome = ExecOutcome.Exited(2),
        )
        FileStateStore.open(root, "regolith").use { store ->
            store.save(sandbox)
            store.save(exec)
            Files.writeString(store.outputFile(sandbox.id, exec.id), "log")
        }

        FileStateStore.open(root, "regolith").use { store ->
            assertEquals(listOf(sandbox), store.sandboxes())
            assertEquals(listOf(exec), store.execs(sandbox.id))
            store.delete(sandbox.id)
            assertEquals(emptyList(), store.sandboxes())
            assertTrue(!Files.exists(store.outputFile(sandbox.id, exec.id)))
        }
    }

    @Test
    fun `a snapshot recorded before notes reads without a new schema`() = runBlocking {
        val noted = Snapshot(SnapshotId.random(), sandbox.createdAt, 1024, 4096, SnapshotNote.parse("before the upgrade"))
        val plain = Snapshot(SnapshotId.random(), sandbox.lastUsedAt, 2048, 4096)
        val kept = sandbox.copy(snapshots = listOf(noted, plain))

        FileStateStore.open(root, "regolith").use { store ->
            store.save(kept)
            val record = root.resolve("sandboxes").resolve(kept.id.value).resolve("sandbox.json")
            val written = Files.readString(record)
            assertTrue(""","note":null""" in written)
            // a record written before notes has no such field at all
            Files.writeString(record, written.replace(""","note":null""", ""))

            assertEquals(listOf(kept), store.sandboxes())
        }
    }

    @Test
    fun `a record edited by hand is read through the same parsers as a request`() = runBlocking<Unit> {
        FileStateStore.open(root, "regolith").use { store ->
            store.save(sandbox)
            val record = root.resolve("sandboxes").resolve(sandbox.id.value).resolve("sandbox.json")
            Files.writeString(record, Files.readString(record).replace("140.82.112.0/20", "140.82.112.0 -j RETURN\\n-A X -s 1.1.1.1/20"))

            val refused = assertFailsWith<IllegalStateException> { store.sandboxes() }
            assertContains(refused.message.orEmpty(), record.toString())
        }
    }

    // the floor has grown since, and a record that allowed what it refuses now is no reason not to start.
    @Test
    fun `an allowlist recorded before the floor refused an address in it still reads`() = runBlocking {
        val before = sandbox.copy(network = NetworkPolicy.Allowlist(listOf(Cidr.parse("168.63.129.16"))))

        FileStateStore.open(root, "regolith").use { store ->
            store.save(before)
            assertEquals(listOf(before), store.sandboxes())
        }
        assertTrue(PlatformFloor.refuses(Cidr.parse("168.63.129.16")))
    }

    @Test
    fun `one directory serves one server and one namespace`() {
        FileStateStore.open(root, "regolith").use {
            assertFailsWith<IllegalStateException> { FileStateStore.open(root, "regolith") }
        }
        assertFailsWith<IllegalStateException> { FileStateStore.open(root, "other") }
    }
}
