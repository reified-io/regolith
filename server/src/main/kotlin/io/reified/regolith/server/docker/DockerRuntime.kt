package io.reified.regolith.server.docker

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.domain.EntryType
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.FileEntry
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SandboxLayout
import io.reified.regolith.server.domain.requireValid
import io.reified.regolith.server.ports.ByteRange
import io.reified.regolith.server.ports.ExecSpec
import io.reified.regolith.server.ports.HomeUsage
import io.reified.regolith.server.ports.HomeMount
import io.reified.regolith.server.ports.LimitEvents
import io.reified.regolith.server.ports.RunningProcess
import io.reified.regolith.server.ports.SandboxNetwork
import io.reified.regolith.server.ports.SandboxRuntime
import io.reified.regolith.server.ports.SessionHandle
import io.reified.regolith.server.ports.Signal
import io.reified.regolith.server.ports.SnapshotBounds
import io.reified.regolith.server.ports.TreeFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** [SandboxRuntime] on one Docker host, driven through [DockerCli]. */
class DockerRuntime(private val docker: DockerCli, private val spec: ContainerSpec) : SandboxRuntime {
    // docker refuses a quota above what the host has, where it would bound nothing anyway.
    @Volatile
    private var hostCpus = Double.MAX_VALUE

    override suspend fun initialize(): SandboxNetwork {
        // before anything is created: on such a daemon the floor installs and proves itself, and means
        // nothing, or a container's limits are taken and not kept.
        val info = DockerHost.info(docker)
        val refusals = DockerHost.refusals(info)
        check(refusals.isEmpty()) { "This Docker host cannot be policed: ${refusals.joinToString("; ")}" }
        val unbounded = DockerHost.unbounded(info)
        check(unbounded.isEmpty()) { "This Docker host cannot bound a sandbox: ${unbounded.joinToString("; ")}" }
        DockerHost.cpus(info).takeIf { it > 0 }?.let { hostCpus = it.toDouble() }
        removeLeftovers()

        return network()
    }

    // a helper that was ending on its own refuses a second removal and is gone a moment later, so what counts is
    // that nothing is left, not that every removal was this one.
    private suspend fun removeLeftovers() {
        val leftovers = containers()
        if (leftovers.isEmpty()) return
        var removed = docker.run(listOf("rm", "--force") + leftovers)

        repeat(REMOVAL_CHECKS) {
            val left = containers()
            if (left.isEmpty()) {
                log.info { "Leftover sessions removed: count=[${leftovers.size}]" }
                return
            }
            delay(1.seconds)
            removed = docker.run(listOf("rm", "--force") + left)
        }
        check(containers().isEmpty()) { "Leftover sessions could not be removed: ${removed.stderr}" }
    }

    /** How many containers of this namespace there are, for a command that must not run beside a server. */
    suspend fun leftovers(): Int = containers().size

    private suspend fun containers(): List<String> =
        docker.run(listOf("ps", "--all", "--quiet", "--filter", "label=${spec.namespaceLabel}"))
            .requireOk("Listing leftover sessions").text.lines().filter { it.isNotBlank() }

    override suspend fun network(): SandboxNetwork {
        if (!docker.run(listOf("network", "inspect", spec.network)).ok) {
            docker.run(spec.networkCreate()).requireOk("Creating the sandbox network")
        }

        val inspect = docker.run(
            listOf("network", "inspect", "--format", "{{.Id}} {{range .IPAM.Config}}{{.Subnet}} {{.Gateway}}{{end}}", spec.network),
        ).requireOk("Inspecting the sandbox network").text.trim().split(' ')
        check(inspect.size == 3) { "The sandbox network ${spec.network} has no single IPv4 subnet: $inspect" }
        val (id, subnet, gateway) = inspect

        // docker names the bridge of a user-defined network after the first 12 characters of its id.
        return SandboxNetwork(name = spec.network, bridge = "br-${id.take(12)}", subnet = subnet, gateway = gateway)
    }

    override suspend fun pull(image: String) {
        docker.run(spec.pull(image), timeout = PULL_TIMEOUT).requireOk("Pulling $image")
    }

    override suspend fun startSession(sandbox: Sandbox, home: HomeMount, image: String): SessionHandle {
        // and below a hundredth it reads no quota at all, which a record from before that was refused may ask for.
        val bounded = sandbox.copy(resources = sandbox.resources.copy(cpus = sandbox.resources.cpus.coerceIn(MIN_CPUS, hostCpus)))
        docker.run(spec.run(bounded, home, image), timeout = START_TIMEOUT).requireOk("Starting session ${sandbox.id}")

        // a container started in docker's `none` mode can never be connected afterward, so a `none`
        // session starts on the network and is detached before anything runs in it; until then its
        // address has no policy and reaches nothing.
        if (sandbox.network == NetworkPolicy.None) {
            detachNetwork(sandbox.id)
            return SessionHandle(address = null)
        }

        return SessionHandle(address(sandbox.id))
    }

    override suspend fun freeze(sandbox: SandboxId) {
        docker.run(spec.pause(sandbox)).requireOk("Pausing session $sandbox")
    }

    override suspend fun thaw(sandbox: SandboxId) {
        docker.run(spec.unpause(sandbox)).requireOk("Resuming session $sandbox")
    }

    override suspend fun attachNetwork(sandbox: SandboxId): String {
        docker.run(spec.connect(sandbox)).requireOk("Attaching session $sandbox to ${spec.network}")

        return address(sandbox)
    }

    override suspend fun detachNetwork(sandbox: SandboxId) {
        docker.run(spec.disconnect(sandbox)).requireOk("Detaching session $sandbox from ${spec.network}")
        check(docker.run(spec.address(sandbox)).text.isBlank()) { "Session $sandbox still has an address after detaching" }
    }

    private suspend fun address(sandbox: SandboxId): String {
        val address = docker.run(spec.address(sandbox)).requireOk("Inspecting session $sandbox").text.trim()
        check(address.isNotEmpty()) { "Session $sandbox has no address on ${spec.network}" }

        return address
    }

    override suspend fun stopSession(sandbox: SandboxId) {
        val result = docker.run(listOf("rm", "--force", spec.container(sandbox)))
        if (!result.ok && "No such container" !in result.stderr) result.requireOk("Stopping session $sandbox")
    }

    override suspend fun exec(sandbox: SandboxId, spec: ExecSpec): RunningProcess = withContext(Dispatchers.IO) {
        DockerProcess(docker.start(this@DockerRuntime.spec.exec(sandbox, spec), stdin = spec.stdin), spec.stdin)
    }

    override suspend fun isRunning(sandbox: SandboxId): Boolean {
        val result = docker.run(spec.running(sandbox))
        // the client words it `Error: No such object` or, since docker 29, `error: no such object`.
        if (!result.ok && result.stderr.contains("no such object", ignoreCase = true)) return false

        return result.requireOk("Inspecting session $sandbox").text.trim() == "true"
    }

    override suspend fun cpuMicros(sandbox: SandboxId): Long {
        val stat = inside(spec.cpuStat(sandbox), timeout = COUNTER_TIMEOUT).requireOk("Reading the cpu usage of session $sandbox").text
        val usage = stat.lineSequence().firstOrNull { it.startsWith("usage_usec ") }?.substringAfter(' ')?.trim()?.toLongOrNull()

        return checkNotNull(usage) { "Session $sandbox reports no cpu usage" }
    }

    override suspend fun limitEvents(sandbox: SandboxId): LimitEvents {
        val text = inside(spec.limitEvents(sandbox), timeout = COUNTER_TIMEOUT).requireOk("Reading the limit events of session $sandbox").text
        val memory = text.substringBefore("\n--\n")
        val pids = text.substringAfter("\n--\n", "")
        fun counter(section: String, key: String): Long =
            section.lineSequence().firstOrNull { it.startsWith("$key ") }?.substringAfter(' ')?.trim()?.toLongOrNull() ?: 0

        return LimitEvents(oomKills = counter(memory, "oom_kill"), forksRefused = counter(pids, "max"))
    }

    override suspend fun signal(sandbox: SandboxId, exec: ExecId, signal: Signal) {
        inside(spec.signal(sandbox, exec, signal), timeout = COUNTER_TIMEOUT).requireOk("Signaling exec $exec")
    }

    /**
     * Runs a helper in the session to its end. One held still while it is given its network takes none until that
     * is done, which is a matter of waiting and not a session out of reach.
     */
    private suspend fun inside(args: List<String>, maxStdout: Int = DockerCli.DEFAULT_MAX_STDOUT, timeout: Duration = 2.minutes): DockerCli.Result {
        var result = docker.run(args, maxStdout = maxStdout, timeout = timeout)

        repeat(THAW_CHECKS) {
            if (result.ok || PAUSED !in result.stderr) return result
            delay(1.seconds)
            result = docker.run(args, maxStdout = maxStdout, timeout = timeout)
        }

        return result
    }

    override suspend fun stat(sandbox: SandboxId, path: String, follow: Boolean): FileEntry {
        val result = inside(spec.stat(sandbox, path, follow))
        failOn(result, path)
        val fields = result.text.split(Char(0))
        check(fields.size >= 4) { "Unexpected stat output for $path" }

        return FileEntry(
            path = path,
            name = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" },
            type = statType(fields[0]),
            size = fields[1].toLong(),
            modifiedAt = Instant.fromEpochSeconds(fields[2].toLong()),
            mode = fields[3].toInt(8),
        )
    }

    override suspend fun list(sandbox: SandboxId, path: String, maxEntries: Int): List<FileEntry> {
        val directory = stat(sandbox, path)
        requireValid(directory.type == EntryType.DIRECTORY) { "`$path` is not a directory" }
        val result = inside(spec.list(sandbox, path), maxStdout = maxEntries * ENTRY_BYTES_ESTIMATE)
        failOn(result, path)

        // find prints five NUL-terminated fields per entry: sandbox, type, size, mtime, mode.
        return result.text.split(Char(0)).dropLast(1).chunked(5).filter { it.size == 5 }.take(maxEntries).map { fields ->
            FileEntry(
                path = "${path.trimEnd('/')}/${fields[0]}",
                name = fields[0],
                type = findType(fields[1]),
                size = fields[2].toLong(),
                modifiedAt = Instant.fromEpochMilliseconds((fields[3].toDouble() * 1000).toLong()),
                mode = fields[4].toInt(8),
            )
        }.sortedBy { it.name }
    }

    override suspend fun readable(sandbox: SandboxId, path: String): Boolean {
        val result = inside(spec.readable(sandbox, path))
        // `test` answers by exit code alone, so anything on stderr is docker failing, not its answer.
        if (!result.ok && result.stderr.isNotBlank()) failOn(result, path)

        return result.ok
    }

    override suspend fun read(sandbox: SandboxId, path: String, sink: OutputStream, maxBytes: Long, range: ByteRange?) =
        streamOut(sandbox, { spec.read(sandbox, path, it, range) }, path, sink, maxBytes) { "`$path` grew past $maxBytes bytes while it was read" }

    override suspend fun readArchive(sandbox: SandboxId, path: String, sink: OutputStream, maxBytes: Long) =
        streamOut(sandbox, { spec.archiveOut(sandbox, path, it) }, path, sink, maxBytes) { "An archive of `$path` is larger than $maxBytes bytes" }

    override suspend fun write(sandbox: SandboxId, path: String, source: InputStream, maxBytes: Long): FileEntry {
        requireValid(path.trimEnd('/') != SandboxLayout.HOME && path.trimEnd('/').isNotEmpty()) { "`$path` cannot be replaced" }
        val temporaryName = ".regolith-upload-${UUID.randomUUID()}"

        try {
            streamIn(sandbox, { spec.write(sandbox, path, temporaryName, it) }, path, source, maxBytes)
        } catch (e: Exception) {
            // nothing renames the temporary file of a body that failed or ran past its limit, so it goes.
            withContext(NonCancellable) { removeUpload(sandbox, path, temporaryName) }
            throw e
        }

        val moved = inside(spec.move(sandbox, path, temporaryName))
        if (!moved.ok) {
            removeUpload(sandbox, path, temporaryName)
            failOn(moved, path)
        }

        return stat(sandbox, path)
    }

    override suspend fun writeArchive(sandbox: SandboxId, path: String, source: InputStream, maxBytes: Long) =
        streamIn(sandbox, { spec.archiveIn(sandbox, path, it) }, path, source, maxBytes)

    override suspend fun homeUsage(sandbox: SandboxId): HomeUsage {
        val result = inside(spec.homeUsage(sandbox))
        failOn(result, SandboxLayout.HOME)
        // block size, blocks, free blocks, blocks free to an unprivileged user.
        val fields = result.text.trim().split(' ').map { it.toLong() }
        check(fields.size == 4) { "Unexpected statfs output: ${result.text}" }
        val blockSize = fields[0]
        val blocks = fields[1]

        return HomeUsage(totalBytes = blocks * blockSize, usedBytes = (blocks - fields[2]) * blockSize, freeBytes = fields[3] * blockSize)
    }

    /**
     * Runs a helper that writes to its stdout and copies that into [sink], stopping it the moment more than
     * [maxBytes] arrive.
     */
    private suspend fun streamOut(
        sandbox: SandboxId,
        args: (transfer: String) -> List<String>,
        path: String,
        sink: OutputStream,
        maxBytes: Long,
        tooLarge: () -> String,
    ) = transfer(sandbox, args, path, stdin = false) { process, patience ->
        val stderr = async(drains) { quietly { DockerCli.drain(process.errorStream, MAX_STDERR).toString(StandardCharsets.UTF_8) } }
        var total = 0L
        patience.input(process.inputStream).use { input ->
            val buffer = ByteArray(COPY_CHUNK)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxBytes) throw RegolithError.TooLarge(tooLarge())
                sink.write(buffer, 0, count)
            }
        }
        val code = patience.waiting { process.onExit().await().exitValue() }
        if (code != 0) failOn(DockerCli.Result(code, ByteArray(0), stderr.await()), path)
    }

    /**
     * Runs a helper that reads its stdin and feeds it [source], refusing a body past [maxBytes]. A helper that
     * exits before the body ends explains why in its exit; one that exits cleanly anyway took less than it
     * was sent, which is a failure too.
     */
    private suspend fun streamIn(sandbox: SandboxId, args: (transfer: String) -> List<String>, path: String, source: InputStream, maxBytes: Long) =
        transfer(sandbox, args, path, stdin = true) { process, patience ->
            val stderr = async(drains) { quietly { DockerCli.drain(process.errorStream, MAX_STDERR).toString(StandardCharsets.UTF_8) } }
            val stdout = async(drains) { quietly { DockerCli.drain(process.inputStream, 0).size.toString() } }
            val delivered = copyBody(source, patience.output(process.outputStream), maxBytes)
            val code = patience.waiting { process.onExit().await().exitValue() }
            stdout.await()
            // a writer that stopped taking the body, a full disk most often, explains itself in its exit.
            if (code != 0) failOn(DockerCli.Result(code, ByteArray(0), stderr.await()), path)
            check(delivered) { "The writer of $path exited before the body ended" }
        }

    /**
     * Runs a helper that streams, on a thread of its own, with [body] moving its data. The helper never
     * outlives the call. It is a process of the sandbox user, so whatever runs in the sandbox can stop it, and
     * it is given [TRANSFER_STALL] to move; and ending the docker client ends nothing in the container, so a
     * helper let go of before it exited is killed there too.
     */
    private suspend fun transfer(
        sandbox: SandboxId,
        args: (transfer: String) -> List<String>,
        path: String,
        stdin: Boolean,
        body: suspend CoroutineScope.(Process, Patience) -> Unit,
    ) = withContext(streams) {
        val id = UUID.randomUUID().toString()
        val process = docker.start(args(id), stdin)
        val patience = Patience()
        var abandoned = false

        try {
            coroutineScope {
                // the body blocks its thread on the process's pipes, where a cancel does not reach it: the
                // client goes the moment the wait or the call is over, and the pipes with it. undispatched, so it is
                // past its `try` before the body begins, and no cancel finds it not yet started.
                val watch = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                    try {
                        patience.watch()
                    } finally {
                        if (process.isAlive) abandoned = true
                        process.destroyForcibly()
                    }
                }
                try {
                    body(process, patience)
                } finally {
                    if (process.isAlive) abandoned = true
                    // before the scope waits for its children: the drains block on the pipes and end only with them.
                    watch.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (patience.spent) throw RegolithError.Unavailable("Nothing moved for $TRANSFER_STALL while `$path` was being copied; the transfer was stopped")
            throw e
        } finally {
            if (stdin) runCatching { process.outputStream.close() }
            if (abandoned) withContext(NonCancellable) { killTransfer(sandbox, id) }
        }
    }

    private suspend fun killTransfer(sandbox: SandboxId, id: String) {
        try {
            val result = inside(spec.killTransfer(sandbox, id), timeout = COUNTER_TIMEOUT)
            if (!result.ok) log.warn { "A file helper may still run in its session: sandbox=[$sandbox] ${result.stderr}" }
        } catch (e: RegolithError.Unavailable) {
            log.warn { "A file helper may still run in its session: sandbox=[$sandbox] ${e.message}" }
        }
    }

    /**
     * How long a transfer has waited on its helper, and the end of that wait. Only the helper's side counts:
     * the client at the other end may be as slow as its link.
     */
    private class Patience {
        @Volatile
        private var since: Long? = null

        @Volatile
        var spent = false
            private set

        inline fun <T> waiting(block: () -> T): T {
            begin()
            try {
                return block()
            } finally {
                end()
            }
        }

        fun begin() {
            since = System.nanoTime()
        }

        fun end() {
            since = null
        }

        /** Returns once the wait has been too long; the caller ends the process. */
        suspend fun watch() {
            while (true) {
                delay(TRANSFER_STALL / 10)
                val waited = since?.let { System.nanoTime() - it } ?: continue
                if (waited < TRANSFER_STALL.inWholeNanoseconds) continue
                spent = true
                return
            }
        }

        fun input(stream: InputStream): InputStream = object : FilterInputStream(stream) {
            override fun read(): Int = waiting { super.read() }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = waiting { super.read(buffer, offset, length) }
        }

        fun output(stream: OutputStream): OutputStream = object : OutputStream() {
            override fun write(byte: Int) = waiting { stream.write(byte) }

            override fun write(buffer: ByteArray, offset: Int, length: Int) = waiting { stream.write(buffer, offset, length) }

            override fun flush() = waiting { stream.flush() }

            override fun close() = waiting { stream.close() }
        }
    }

    /** Copies [source] into a writer's stdin and closes it; false when the writer stopped taking it first. */
    private fun copyBody(source: InputStream, stdin: OutputStream, maxBytes: Long): Boolean {
        val buffer = ByteArray(COPY_CHUNK)
        var total = 0L

        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw RegolithError.TooLarge("A transfer is limited to $maxBytes bytes")
            if (!writerTakes { stdin.write(buffer, 0, count) }) return false
        }

        return writerTakes { stdin.close() }
    }

    /** A write to a writer that has exited breaks its pipe, which is the writer's failure, not the body's. */
    private inline fun writerTakes(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (_: IOException) {
        false
    }

    private suspend fun removeUpload(sandbox: SandboxId, path: String, temporaryName: String) {
        val directory = path.substringBeforeLast('/', SandboxLayout.HOME).ifEmpty { "/" }
        inside(spec.delete(sandbox, "$directory/$temporaryName", recursive = false, directory = false))
    }

    override suspend fun tree(sandbox: SandboxId, path: String, maxFiles: Int): List<TreeFile> {
        val directory = stat(sandbox, path)
        requireValid(directory.type == EntryType.DIRECTORY) { "`$path` is not a directory" }
        val result = inside(spec.tree(sandbox, path), maxStdout = maxFiles * TREE_BYTES_ESTIMATE)
        failOn(result, path)

        // find prints two NUL-terminated fields per file: size and the path relative to the directory.
        return result.text.split(Char(0)).dropLast(1).chunked(2).filter { it.size == 2 }.map { (size, relative) ->
            TreeFile(relative, size.toLongOrNull() ?: 0)
        }
    }

    override suspend fun copyOut(sandbox: SandboxId, path: String, destination: Path, bounds: SnapshotBounds) =
        transfer(sandbox, { spec.archiveOut(sandbox, path, it) }, path, stdin = false) { process, patience ->
            destination.createDirectories()
            val stderr = async(drains) { quietly { DockerCli.drain(process.errorStream, MAX_STDERR).toString(StandardCharsets.UTF_8) } }
            val ended = try {
                patience.input(process.inputStream).use { TarSnapshot.unpack(it, destination, bounds) }
                true
            } catch (e: EOFException) {
                // the writer stopped before the end of the archive: its exit explains why, below.
                log.debug(e) { "Snapshot of $path ended early" }
                false
            }
            val code = patience.waiting { process.onExit().await().exitValue() }
            if (code != 0) failOn(DockerCli.Result(code, ByteArray(0), stderr.await()), path)
            check(ended) { "The snapshot of $path ended before its archive did" }
        }

    override suspend fun delete(sandbox: SandboxId, path: String, recursive: Boolean) {
        // by where the text leads, `..` and all: the home goes with its sandbox and never on its own.
        requireValid(!Path.of(SandboxLayout.HOME).startsWith(Path.of(path).normalize())) { "`$path` cannot be deleted" }
        val entry = stat(sandbox, path)
        val result = inside(spec.delete(sandbox, path, recursive, directory = entry.type == EntryType.DIRECTORY))
        failOn(result, path)
    }

    private fun failOn(result: DockerCli.Result, path: String) {
        if (result.ok) return
        val reason = result.stderr
        throw when {
            "No such container" in reason || "is not running" in reason ->
                RegolithError.Unavailable("The session ended while `$path` was being accessed")
            // a process of the sandbox could not be started at all: its process limit is full, most often.
            PAUSED in reason -> RegolithError.Unavailable("The session is being given its network; try again shortly")
            "OCI runtime exec failed" in reason || "unable to start container process" in reason ->
                RegolithError.Unavailable("Nothing more can be started in the session; stop the sandbox and try again")
            "No such file or directory" in reason -> RegolithError.NotFound("`$path` does not exist")
            "Permission denied" in reason -> RegolithError.Invalid("Permission denied: `$path`")
            // the root of a sandbox is read-only, and the shell's word for a parent it cannot make a file in.
            "Read-only file system" in reason || "Directory nonexistent" in reason ->
                RegolithError.Invalid("`$path` cannot be written: only the home and /tmp take files")
            // mkdir's words for a directory to unpack into that is a file.
            "Not a directory" in reason || "Is a directory" in reason || "File exists" in reason ->
                RegolithError.Invalid(reason.lineSequence().first())
            "File name too long" in reason || "Too many levels of symbolic links" in reason || "refusing to remove" in reason ->
                RegolithError.Invalid(reason.lineSequence().first())
            "Directory not empty" in reason -> RegolithError.Conflict("`$path` is not empty; delete it recursively")
            // gnu tar's words for a tree written under it: the snapshot is not one moment, so it is refused.
            "changed as we read it" in reason || "removed before we read it" in reason ->
                RegolithError.Conflict("`$path` changed while it was being copied; try again once nothing is writing to it")
            // an archive a caller sent that tar cannot read is the caller's to fix, not the server's failure.
            "does not look like a tar archive" in reason || "Unexpected EOF in archive" in reason || "Error is not recoverable" in reason ->
                RegolithError.Invalid("The archive could not be unpacked: ${reason.lineSequence().first()}")
            "cannot overwrite directory" in reason -> RegolithError.Invalid("`$path` is a directory")
            "No space left on device" in reason || "Disk quota exceeded" in reason ->
                RegolithError.InsufficientStorage("The disk that holds `$path` is full; delete files to make room")
            // gnu tar unpacks the rest of the archive and only then fails for the members it skipped.
            "Member name contains '..'" in reason ->
                RegolithError.Invalid("Members that climb out with `..` were not unpacked; the rest of the archive was")
            else -> IllegalStateException("File operation on $path failed (exit ${result.exitCode}): $reason")
        }
    }

    private fun statType(value: String): EntryType = when (value) {
        "regular file", "regular empty file" -> EntryType.FILE
        "directory" -> EntryType.DIRECTORY
        "symbolic link" -> EntryType.SYMLINK
        else -> EntryType.OTHER
    }

    private fun findType(value: String): EntryType = when (value) {
        "f" -> EntryType.FILE
        "d" -> EntryType.DIRECTORY
        "l" -> EntryType.SYMLINK
        else -> EntryType.OTHER
    }

    /**
     * Reads a helper stream that a killed process closes under the reader. Its failure must not
     * replace the reason the process was killed, which the caller is about to throw.
     */
    private fun quietly(read: () -> String): String = try {
        read()
    } catch (_: IOException) {
        ""
    }

    private class DockerProcess(private val process: Process, stdin: Boolean) : RunningProcess {
        override val stdout: InputStream = process.inputStream
        override val stderr: InputStream = process.errorStream
        override val stdin: OutputStream? = if (stdin) process.outputStream else null

        override suspend fun awaitExit(): Int = process.onExit().await().exitValue()

        override fun detach() {
            process.destroy()
            runCatching { stdout.close() }
            runCatching { stderr.close() }
            runCatching { stdin?.close() }
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}

        // a transfer blocks a thread for as long as it streams; on a view of their own, many slow ones never
        // take the threads that every docker call runs on. views of the io dispatcher grow past its own limit.
        val streams = Dispatchers.IO.limitedParallelism(MAX_STREAMS)
        const val MAX_STREAMS = 256

        // the drains a transfer waits on run apart from it: on the same view, transfers holding every thread
        // would wait forever on drains that never get one.
        val drains = Dispatchers.IO.limitedParallelism(MAX_STREAMS * 2)

        const val MIN_CPUS = 0.01
        const val REMOVAL_CHECKS = 10

        /** Docker's word for why it starts nothing in a container held still, and how many seconds to wait for its end. */
        const val PAUSED = "is paused"
        const val THAW_CHECKS = 90

        /** How long a transfer waits on a helper that neither takes nor gives a byte. */
        val TRANSFER_STALL = 1.minutes

        /** Reading a counter or sending a signal is instant, unless the session keeps it from being so. */
        val COUNTER_TIMEOUT = 15.seconds

        /** A pull runs in the background, so it may take as long as a large image needs. */
        val PULL_TIMEOUT = 20.minutes

        /** Starting holds the server's session capacity, so an image not on the host yet gets one try. */
        val START_TIMEOUT = 5.minutes
        const val MAX_STDERR = 16 * 1024
        const val COPY_CHUNK = 64 * 1024
        const val ENTRY_BYTES_ESTIMATE = 512
        const val TREE_BYTES_ESTIMATE = 512
    }
}
