package io.reified.regolith.server.store

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.domain.Exec
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SnapshotId
import io.reified.regolith.server.ports.StateStore
import io.reified.regolith.server.ports.UnfinishedCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readText

/**
 * Records as JSON files under the state directory:
 *
 * ```
 * lock, namespace
 * sandboxes/<sandbox>/sandbox.json
 * sandboxes/<sandbox>/execs/<id>.json, <id>.log
 * unfinished/<sandbox>             a home being made for a sandbox that has no record yet
 * unfinished/<sandbox>-<snapshot>  a snapshot being taken, which the sandbox's record does not name yet
 * ```
 *
 * Each file is the domain model wrapped with [SCHEMA]. There are no migrations: a change to a
 * persisted domain type raises [SCHEMA], and a server refuses to start on records of another one.
 * Writes go through a temporary file and an atomic rename, so a crash leaves the old record or the
 * new one, never half of either.
 */
class FileStateStore private constructor(private val root: Path, private val lock: FileLock) : StateStore, AutoCloseable {
    @Serializable
    private data class Stored<T>(val schema: Int, val value: T)

    override suspend fun sandboxes(): List<Sandbox> = io {
        val dir = root.resolve("sandboxes")
        // a record is passed over only when it is known not to be there: one the disk cannot show is an error, or
        // its home would be taken for one that belongs to nobody.
        if (dir.notExists()) return@io emptyList()
        dir.listDirectoryEntries().filterNot { it.isRegularFile() }.mapNotNull { sandboxDir ->
            sandboxDir.resolve(SANDBOX_FILE).takeUnless { it.notExists() }?.let { readRecord(it, Sandbox.serializer()) }
        }
    }

    override suspend fun save(sandbox: Sandbox) = io {
        writeRecord(sandboxDir(sandbox.id).resolve(SANDBOX_FILE), sandbox, Sandbox.serializer())
    }

    override suspend fun delete(sandbox: SandboxId) = io {
        val dir = sandboxDir(sandbox)
        // the record first, and with it the sandbox is gone: left behind, it would bring the sandbox back at the
        // next start without the home it had. an exec being recorded this moment can put a file back under the
        // rest, hence the second try; what stays all the same belongs to nothing, and the next start sweeps it.
        dir.resolve(SANDBOX_FILE).deleteIfExists()
        if (!dir.toFile().deleteRecursively()) dir.toFile().deleteRecursively()
        Unit
    }

    override suspend fun execs(sandbox: SandboxId): List<Exec> = io {
        val dir = execDir(sandbox)
        if (!dir.exists()) return@io emptyList()
        dir.listDirectoryEntries("*.json").mapNotNull { readIfThere(it, Exec.serializer()) }
    }

    override suspend fun exec(sandbox: SandboxId, id: ExecId): Exec? = io { readIfThere(execDir(sandbox).resolve("$id.json"), Exec.serializer()) }

    // an exec outliving its sandbox — one that finished recording after the delete — has nowhere to go, and
    // writing it would make the sandbox's directory again with no record in it.
    override suspend fun save(exec: Exec) = io {
        if (!sandboxDir(exec.sandbox).resolve(SANDBOX_FILE).exists()) return@io
        writeRecord(execDir(exec.sandbox).resolve("${exec.id}.json"), exec, Exec.serializer())
    }

    override suspend fun deleteExec(sandbox: SandboxId, id: ExecId) = io {
        execDir(sandbox).resolve("$id.json").deleteIfExists()
        outputFile(sandbox, id).deleteIfExists()
        Unit
    }

    override fun outputFile(sandbox: SandboxId, id: ExecId): Path = execDir(sandbox).resolve("$id.log")

    override suspend fun making(copy: UnfinishedCopy) = io { writeSynced(note(copy), ByteArray(0)) }

    override suspend fun settled(copy: UnfinishedCopy) = io {
        note(copy).deleteIfExists()
        Unit
    }

    override suspend fun unfinished(): List<UnfinishedCopy> = io { unfinished(root) }

    private fun note(copy: UnfinishedCopy): Path =
        root.resolve(UNFINISHED).resolve(listOfNotNull(copy.sandbox.value, copy.snapshot?.value).joinToString("-"))

    override fun close() {
        lock.release()
        lock.channel().close()
    }

    private fun sandboxDir(sandbox: SandboxId): Path = root.resolve("sandboxes").resolve(sandbox.value)

    private fun execDir(sandbox: SandboxId): Path = sandboxDir(sandbox).resolve("execs")

    private fun <T> writeRecord(file: Path, value: T, serializer: KSerializer<T>) =
        writeSynced(file, json.encodeToString(Stored.serializer(serializer), Stored(SCHEMA, value)).toByteArray())

    // a record deleted between being listed and being read is one that is not there: old execs are pruned
    // while others are read.
    private fun <T> readIfThere(file: Path, serializer: KSerializer<T>): T? = try {
        readRecord(file, serializer)
    } catch (_: NoSuchFileException) {
        null
    }

    private suspend fun <T> io(action: () -> T): T = withContext(Dispatchers.IO) { action() }

    companion object {
        /** Version of the persisted records; see the class comment. */
        const val SCHEMA = 5

        private val log = KotlinLogging.logger {}
        private const val SANDBOX_FILE = "sandbox.json"
        private const val UNFINISHED = "unfinished"
        private val json = Json { encodeDefaults = true }
        private val headers = Json { ignoreUnknownKeys = true }

        @Serializable
        private data class Header(val schema: Int)

        // synced before and after the rename: a crash then leaves the old file or the new one, and never an
        // empty one under its name, which the rename alone allows on ext4 and xfs.
        private fun writeSynced(file: Path, bytes: ByteArray) {
            file.parent.createDirectories()
            val temporary = file.resolveSibling("${file.name}.tmp")
            FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            temporary.moveTo(file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            // from the rename on the new file is what anyone reads, so the write has happened: a failure here only
            // means a power cut could undo it, and to report it as one would leave memory and disk apart.
            try {
                FileChannel.open(file.parent, StandardOpenOption.READ).use { it.force(true) }
            } catch (e: IOException) {
                log.warn { "A directory could not be synced after a write: file=[$file] ${e.message}" }
            }
        }

        /** What was being copied, read without taking the lock. */
        fun unfinished(root: Path): List<UnfinishedCopy> {
            val dir = root.resolve(UNFINISHED)
            if (!dir.exists()) return emptyList()

            return dir.listDirectoryEntries().mapNotNull { file ->
                val (sandbox, snapshot) = file.name.split('-').let { it.first() to it.getOrNull(1) }
                runCatching { UnfinishedCopy(SandboxId.parse(sandbox), snapshot?.let(SnapshotId::parse)) }.getOrNull()
            }
        }

        /** Every record under [root] this server could not read, with why, without taking the lock: what stops a start. */
        fun unreadable(root: Path): List<String> {
            val dir = root.resolve("sandboxes")
            if (!dir.exists()) return emptyList()
            val records = Files.walk(dir).use { paths -> paths.filter { it.name.endsWith(".json") }.toList() }

            return records.mapNotNull { file ->
                try {
                    if (file.name == SANDBOX_FILE) readRecord(file, Sandbox.serializer()) else readRecord(file, Exec.serializer())
                    null
                } catch (_: NoSuchFileException) {
                    null
                } catch (e: IOException) {
                    "$file: ${e.message}"
                } catch (e: IllegalStateException) {
                    e.message
                }
            }
        }

        /**
         * How many records under [root] carry each schema, every exec record included, read without taking
         * the lock and without decoding anything but the schema: what a server would refuse, told ahead.
         */
        fun schemas(root: Path): Map<Int, Int> {
            val dir = root.resolve("sandboxes")
            if (!dir.exists()) return emptyMap()
            val records = Files.walk(dir).use { paths -> paths.filter { it.name.endsWith(".json") }.toList() }

            return records.groupingBy { headers.decodeFromString(Header.serializer(), it.readText()).schema }.eachCount()
        }

        /** Ids of the sandboxes recorded under [root], read without taking the lock. */
        fun recordedIds(root: Path): List<String> {
            val dir = root.resolve("sandboxes")
            if (!dir.exists()) return emptyList()

            return dir.listDirectoryEntries().filter { it.resolve(SANDBOX_FILE).exists() }.map { it.name }.sorted()
        }

        /** Every sandbox recorded under [root], read without taking the lock, for the read-only commands. */
        fun recorded(root: Path): List<Sandbox> {
            val dir = root.resolve("sandboxes")
            if (!dir.exists()) return emptyList()

            return dir.listDirectoryEntries()
                .filter { it.resolve(SANDBOX_FILE).exists() }
                .map { readRecord(it.resolve(SANDBOX_FILE), Sandbox.serializer()) }
        }

        // the schema is read on its own first: a record of another one need not even decode as this one's.
        private fun <T> readRecord(file: Path, serializer: KSerializer<T>): T {
            val text = file.readText()

            return try {
                val schema = headers.decodeFromString(Header.serializer(), text).schema
                check(schema == SCHEMA) { "State file $file has schema $schema, this server reads schema $SCHEMA" }
                json.decodeFromString(Stored.serializer(serializer), text).value
            } catch (e: IllegalArgumentException) {
                // what a value refused by its own constructor and malformed json both are.
                throw IllegalStateException("State file $file cannot be read: ${e.message?.lineSequence()?.first()}", e)
            } catch (e: RegolithError.Invalid) {
                throw IllegalStateException("State file $file cannot be read: ${e.message}", e)
            }
        }

        /**
         * Deletes what a delete cut short left of a sandbox: a directory known to be without the record, which
         * nothing else finds. That a record could not be looked at says nothing of whether it is there.
         */
        private fun sweepUnrecorded(root: Path) {
            val dir = root.resolve("sandboxes")
            if (!dir.exists()) return
            dir.listDirectoryEntries().filter { it.isDirectory() && it.resolve(SANDBOX_FILE).notExists() }.forEach { it.toFile().deleteRecursively() }
        }

        /** Whether another process holds the lock on [root]. */
        fun inUse(root: Path): Boolean {
            val file = root.resolve("lock")
            if (!file.exists()) return false
            FileChannel.open(file, StandardOpenOption.WRITE).use { channel ->
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    return true
                }
                lock?.release()
                return lock == null
            }
        }

        /**
         * Opens [root] for exclusive use by this process and pins it to [namespace]: two servers on one
         * state directory, or one directory reused under another namespace, would each believe they
         * own the other's sessions.
         */
        fun open(root: Path, namespace: String): FileStateStore {
            root.createDirectories()
            val channel = FileChannel.open(root.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            // another process holding the lock yields null; this process holding it throws instead.
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }

            if (lock == null) {
                channel.close()
                error("Another regolith server is using $root")
            }

            val pin = root.resolve("namespace")

            if (pin.exists()) {
                val pinned = pin.readText().trim()
                check(pinned == namespace) { "$root belongs to namespace `$pinned`, not `$namespace`" }
            } else {
                writeSynced(pin, namespace.toByteArray())
            }
            sweepUnrecorded(root)

            return FileStateStore(root, lock)
        }
    }
}
