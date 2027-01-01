package io.reified.regolith.server.support

import io.reified.regolith.server.domain.EntryType
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.FileEntry
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Resources
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SnapshotId
import io.reified.regolith.server.ports.ByteRange
import io.reified.regolith.server.ports.ExecSpec
import io.reified.regolith.server.ports.HomeMount
import io.reified.regolith.server.ports.HomeStore
import io.reified.regolith.server.ports.HomeUsage
import io.reified.regolith.server.ports.LimitEvents
import io.reified.regolith.server.ports.PublishedSite
import io.reified.regolith.server.ports.SiteLimits
import io.reified.regolith.server.ports.SnapshotBounds
import io.reified.regolith.server.ports.SitePublisher
import io.reified.regolith.server.ports.TreeFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.time.Instant
import io.reified.regolith.server.ports.NetworkEnforcer
import io.reified.regolith.server.ports.RunningProcess
import io.reified.regolith.server.ports.SandboxNetwork
import io.reified.regolith.server.ports.SandboxRuntime
import io.reified.regolith.server.ports.SessionHandle
import io.reified.regolith.server.ports.Signal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.time.Clock
import kotlin.time.Duration

/**
 * A runtime without containers. A shell script is a `;`-separated list of fake commands:
 * `echo TEXT`, `err TEXT`, `exit N`, `sleep` (until signaled), `cat` (stdin to stdout) and
 * `bytes N` (N bytes of `x`).
 */
class FakeRuntime : SandboxRuntime {
    val sessions: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()
    val attached: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()
    val started = CopyOnWriteArrayList<SandboxId>()

    /** The image each session started on, and every image the server asked to have on the host. */
    val startedOn = ConcurrentHashMap<SandboxId, String>()

    /** The resources each sandbox's latest session started with. */
    val startedWith = ConcurrentHashMap<SandboxId, Resources>()
    val pulled = CopyOnWriteArrayList<String>()

    /** CPU microseconds each session reports; a test moves it by hand. */
    val cpu = ConcurrentHashMap<SandboxId, Long>()

    /** When set, every file write fails the way a full disk makes it. */
    @Volatile
    var diskFull = false

    /** Paths the sandbox user may not read, whatever put them there. */
    val unreadable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Paths that are neither files nor directories, such as a fifo a command left behind. */
    val specials: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Sessions whose container exited under them, the way `pkill sleep` inside one ends it. */
    val exited: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()

    /** Sessions in which nothing more can be started, the way leftovers filling the pids limit leave one. */
    val unreachable: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()

    private val processes = ConcurrentHashMap<ExecId, Pair<SandboxId, FakeProcess>>()
    private val files = ConcurrentHashMap<String, ByteArray>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What the host's sandbox network is; a test replaces it the way a pruned network comes back on a new bridge. */
    @Volatile
    var network = SandboxNetwork("test-sandboxes", "br-test", "172.30.0.0/16", "172.30.0.1")

    override suspend fun initialize() = network()

    override suspend fun network() = network

    override suspend fun pull(image: String) {
        pulled += image
    }

    /** When set, holds every session start at its beginning until the test opens it. */
    @Volatile
    var startGate: Gate? = null

    override suspend fun startSession(sandbox: Sandbox, home: HomeMount, image: String): SessionHandle {
        startGate?.pass()
        exited -= sandbox.id
        unreachable -= sandbox.id
        sessions += sandbox.id
        started += sandbox.id
        startedOn[sandbox.id] = image
        startedWith[sandbox.id] = sandbox.resources
        if (sandbox.network == NetworkPolicy.None) return SessionHandle(null)
        attached += sandbox.id

        return SessionHandle("172.30.0.${sessions.size + 1}")
    }

    /** Sessions held still, as while one is given a network. */
    val frozen: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()

    override suspend fun freeze(sandbox: SandboxId) {
        frozen += sandbox
    }

    override suspend fun thaw(sandbox: SandboxId) {
        frozen -= sandbox
    }

    override suspend fun attachNetwork(sandbox: SandboxId): String {
        attached += sandbox

        return "172.30.1.${attached.size}"
    }

    override suspend fun detachNetwork(sandbox: SandboxId) {
        attached -= sandbox
    }

    /** Sessions whose container cannot be removed, the way a daemon that times out leaves one. */
    val unstoppable: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()

    override suspend fun stopSession(sandbox: SandboxId) {
        if (sandbox !in sessions) return
        check(sandbox !in unstoppable) { "Stopping session $sandbox failed (exit 1): timed out" }
        sessions -= sandbox
        attached -= sandbox
        processes.values.filter { it.first == sandbox }.forEach { it.second.kill(137) }
    }

    /** Ends a session's container from inside, as `pkill sleep` would: every command in it dies with it. */
    fun exitContainer(sandbox: SandboxId) {
        exited += sandbox
        processes.values.filter { it.first == sandbox }.forEach { it.second.kill(137) }
    }

    /**
     * Ends a session's container the way a command that takes the idle process down with its own shell
     * does: the commands die first, with [code], and the daemon reports the container stopped [lag] later.
     */
    fun exitContainerAfter(sandbox: SandboxId, code: Int, lag: Duration) {
        processes.values.filter { it.first == sandbox }.forEach { it.second.kill(code) }
        scope.launch {
            delay(lag)
            exited += sandbox
        }
    }

    /** Every command started, as it was asked of the runtime. */
    val ran = CopyOnWriteArrayList<ExecSpec>()

    override suspend fun exec(sandbox: SandboxId, spec: ExecSpec): RunningProcess {
        check(sandbox in sessions) { "No session for $sandbox" }
        ran += spec
        val process = FakeProcess(spec.stdin) { limits.merge(sandbox, LimitEvents(1, 0)) { a, b -> LimitEvents(a.oomKills + b.oomKills, a.forksRefused) } }
        processes[spec.id] = sandbox to process
        // like the docker client: the command line starts, and fails at once with the daemon's own words.
        val command = when (sandbox) {
            in exited -> ExecCommand.Shell("err Error response from daemon: container is not running; exit 1")
            in unreachable -> ExecCommand.Shell("err OCI runtime exec failed: unable to start container process; exit 126")
            else -> spec.command
        }
        scope.launch { process.run(command) }

        return process
    }

    override suspend fun isRunning(sandbox: SandboxId): Boolean = sandbox in sessions && sandbox !in exited

    /** Throws the way a `docker exec` into the session does when nothing can be started in it. */
    private fun requireReachable(sandbox: SandboxId) {
        check(sandbox !in exited && sandbox !in unreachable) { "Nothing can be started in session $sandbox" }
    }

    override suspend fun cpuMicros(sandbox: SandboxId): Long {
        requireReachable(sandbox)

        return cpu[sandbox] ?: 0
    }

    /** Limit counters each session reports; a fake command `oom` bumps them the way the kernel would. */
    val limits = ConcurrentHashMap<SandboxId, LimitEvents>()

    override suspend fun limitEvents(sandbox: SandboxId): LimitEvents {
        requireReachable(sandbox)

        return limits[sandbox] ?: LimitEvents(0, 0)
    }

    /** Every signal sent, in order. */
    val signals = CopyOnWriteArrayList<Pair<ExecId, Signal>>()

    /** Execs whose processes shed the marker a signal finds them by. */
    val unmarked: MutableSet<ExecId> = ConcurrentHashMap.newKeySet()

    override suspend fun signal(sandbox: SandboxId, exec: ExecId, signal: Signal) {
        requireReachable(sandbox)
        signals += exec to signal
        if (exec in unmarked) return
        processes[exec]?.second?.kill(if (signal == Signal.TERM) 143 else 137)
    }

    /** Puts a file in a session without going through the api, for a test that needs one to exist. */
    fun place(sandbox: SandboxId, path: String, text: String) {
        files["$sandbox:$path"] = text.toByteArray()
    }

    /** What a session holds at [path], or null. */
    fun content(sandbox: SandboxId, path: String): String? = files["$sandbox:$path"]?.decodeToString()

    override suspend fun stat(sandbox: SandboxId, path: String, follow: Boolean): FileEntry {
        if (path in specials) return entry(path, ByteArray(0)).copy(type = EntryType.OTHER, size = 0)
        val bytes = files["$sandbox:$path"]
        val isDirectory = files.keys.any { it.startsWith("$sandbox:${path.trimEnd('/')}/") }
        if (bytes == null && !isDirectory) throw RegolithError.NotFound("`$path` does not exist")

        return entry(path, bytes)
    }

    override suspend fun list(sandbox: SandboxId, path: String, maxEntries: Int): List<FileEntry> {
        val prefix = "$sandbox:${path.trimEnd('/')}/"

        return files.entries.filter { it.key.startsWith(prefix) && '/' !in it.key.removePrefix(prefix) }
            .map { entry(it.key.substringAfter(':'), it.value) }
            .sortedBy { it.name }
    }

    override suspend fun readable(sandbox: SandboxId, path: String): Boolean {
        stat(sandbox, path)

        return path !in unreadable
    }

    override suspend fun read(sandbox: SandboxId, path: String, sink: OutputStream, maxBytes: Long, range: ByteRange?) {
        val bytes = files["$sandbox:$path"] ?: throw RegolithError.NotFound("`$path` does not exist")
        val from = minOf(range?.offset ?: 0, bytes.size.toLong()).toInt()
        val to = range?.length?.let { minOf(from + it, bytes.size.toLong()).toInt() } ?: bytes.size
        sink.write(bytes, from, to - from)
    }

    /** An archive in a format of this fake's own: one line per file, its relative path and its bytes in base64. */
    override suspend fun readArchive(sandbox: SandboxId, path: String, sink: OutputStream, maxBytes: Long) {
        val lines = tree(sandbox, path, Int.MAX_VALUE).joinToString("") { file ->
            val bytes = files.getValue("$sandbox:${path.trimEnd('/')}/${file.path}")
            "${file.path}\t${Base64.getEncoder().encodeToString(bytes)}\n"
        }
        sink.write(lines.toByteArray())
    }

    override suspend fun writeArchive(sandbox: SandboxId, path: String, source: InputStream, maxBytes: Long) {
        val bytes = runInterruptible { source.readAllBytes() }
        if (bytes.size > maxBytes) throw RegolithError.TooLarge("A transfer is limited to $maxBytes bytes")
        for (line in bytes.decodeToString().lines().filter { it.isNotBlank() }) {
            val (relative, content) = line.split('\t')
            files["$sandbox:${path.trimEnd('/')}/$relative"] = Base64.getDecoder().decode(content)
        }
    }

    override suspend fun homeUsage(sandbox: SandboxId): HomeUsage {
        val used = files.filterKeys { it.startsWith("$sandbox:") }.values.sumOf { it.size.toLong() }

        return HomeUsage(HOME_BYTES, used, HOME_BYTES - used)
    }

    /** Uploads that ended, well or badly. */
    val uploads = AtomicInteger()

    override suspend fun write(sandbox: SandboxId, path: String, source: InputStream, maxBytes: Long): FileEntry {
        val bytes = try {
            runInterruptible { source.readAllBytes() }
        } finally {
            uploads.incrementAndGet()
        }
        if (bytes.size > maxBytes) throw RegolithError.TooLarge("Files are limited to $maxBytes bytes")
        if (diskFull) throw RegolithError.InsufficientStorage("The disk that holds `$path` is full; delete files to make room")
        files["$sandbox:$path"] = bytes

        return entry(path, bytes)
    }

    override suspend fun delete(sandbox: SandboxId, path: String, recursive: Boolean) {
        files.remove("$sandbox:$path") ?: throw RegolithError.NotFound("`$path` does not exist")
    }

    override suspend fun tree(sandbox: SandboxId, path: String, maxFiles: Int): List<TreeFile> =
        files.filterKeys { it.startsWith("$sandbox:${path.trimEnd('/')}/") }
            .map { (key, bytes) -> TreeFile(key.substringAfter("$sandbox:${path.trimEnd('/')}/"), bytes.size.toLong()) }

    /** Copies what the session holds now, bounded as the runtime is: a file placed after the listing still counts. */
    override suspend fun copyOut(sandbox: SandboxId, path: String, destination: Path, bounds: SnapshotBounds) {
        var total = 0L
        for ((index, file) in tree(sandbox, path, Int.MAX_VALUE).withIndex()) {
            total += file.size
            if (index >= bounds.maxFiles) throw RegolithError.TooLarge("The directory holds more than ${bounds.maxFiles} files")
            if (file.size > bounds.maxFileBytes) throw RegolithError.TooLarge("`${file.path}` is larger than ${bounds.maxFileBytes} bytes")
            if (total > bounds.maxTotalBytes) throw RegolithError.TooLarge("The directory holds more than ${bounds.maxTotalBytes} bytes")
            val target = destination.resolve(file.path)
            Files.createDirectories(target.parent)
            Files.write(target, files.getValue("$sandbox:${path.trimEnd('/')}/${file.path}"))
        }
    }

    companion object {
        const val HOME_BYTES = 1024L * 1024 * 1024
    }

    private fun entry(path: String, bytes: ByteArray?) = FileEntry(
        path = path,
        name = path.substringAfterLast('/'),
        type = if (bytes == null) EntryType.DIRECTORY else EntryType.FILE,
        size = bytes?.size?.toLong() ?: 0,
        modifiedAt = Instant.fromEpochSeconds(1_800_000_000),
        mode = 420,
    )
}

class FakeProcess(stdinEnabled: Boolean, private val onOom: () -> Unit = {}) : RunningProcess {
    private val out = Pipe()
    private val err = Pipe()
    private val input = Pipe()
    private val exit = CompletableDeferred<Int>()

    override val stdout: InputStream = out.reader
    override val stderr: InputStream = err.reader
    override val stdin: OutputStream? = if (stdinEnabled) input.writer else null

    override suspend fun awaitExit(): Int = exit.await()

    // letting go ends the local client, whatever the command itself goes on to do.
    override fun detach() = kill(143)

    fun kill(code: Int) {
        if (exit.complete(code)) {
            out.end()
            err.end()
            input.end()
        }
    }

    suspend fun run(command: ExecCommand) {
        val script = (command as? ExecCommand.Shell)?.script ?: (command as ExecCommand.Argv).args.joinToString(" ")
        var code = 0

        for (step in script.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
            if (exit.isCompleted) return
            val word = step.substringBefore(' ')
            val rest = step.substringAfter(' ', "")
            when (word) {
                "echo" -> out.write("$rest\n".encodeToByteArray())
                "err" -> err.write("$rest\n".encodeToByteArray())
                "bytes" -> out.write(ByteArray(rest.toInt()) { 'x'.code.toByte() })
                "exit" -> {
                    code = rest.toInt()
                    break
                }
                "sleep" -> {
                    exit.await()
                    return
                }
                "oom" -> {
                    // like the kernel: the counter moves just before the process dies.
                    delay(100)
                    onOom()
                    code = 137
                    break
                }
                "cat" -> runInterruptible { input.reader.copyTo(OutputStreamTo(out)) }
                else -> error("Unknown fake command `$word`")
            }
        }

        kill(code)
    }

    private class OutputStreamTo(private val pipe: Pipe) : OutputStream() {
        override fun write(b: Int) = pipe.write(byteArrayOf(b.toByte()))

        override fun write(b: ByteArray, off: Int, len: Int) = pipe.write(b.copyOfRange(off, off + len))
    }
}

/** A blocking in-memory pipe; unlike the JDK's piped streams it has no thread affinity. */
class Pipe {
    private val queue = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var ended = false

    fun write(bytes: ByteArray) {
        if (!ended && bytes.isNotEmpty()) queue.put(bytes)
    }

    fun end() {
        if (!ended) {
            ended = true
            queue.put(EOF)
        }
    }

    val reader: InputStream = object : InputStream() {
        private var current: ByteArray = ByteArray(0)
        private var position = 0
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)

            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (position >= current.size) {
                if (finished) return -1
                val next = queue.take()
                if (next === EOF) {
                    finished = true
                    queue.put(EOF)
                    return -1
                }
                current = next
                position = 0
            }

            val count = minOf(len, current.size - position)
            current.copyInto(b, off, position, position + count)
            position += count

            return count
        }

        override fun close() = end()
    }

    val writer: OutputStream = object : OutputStream() {
        override fun write(b: Int) = this@Pipe.write(byteArrayOf(b.toByte()))

        override fun write(b: ByteArray, off: Int, len: Int) = this@Pipe.write(b.copyOfRange(off, off + len))

        override fun close() = end()
    }

    private companion object {
        val EOF = ByteArray(0)
    }
}

/** A pages role that records what it was given, so a test can see the snapshot that left the sandbox. */
class FakePublisher(private val limits: SiteLimits = SiteLimits(100, 1024 * 1024, 4 * 1024 * 1024)) : SitePublisher {
    val published: MutableMap<String, Map<String, String>> = ConcurrentHashMap()
    val sites: MutableMap<String, PublishedSite> = ConcurrentHashMap()

    override suspend fun limits(): SiteLimits = limits

    /** When set, holds every publish at its beginning until the test opens it. */
    @Volatile
    var publishGate: Gate? = null

    override suspend fun publish(site: String, snapshot: Path): PublishedSite {
        publishGate?.pass()
        val files = Files.walk(snapshot).use { paths ->
            paths.filter { it.isRegularFile() }.toList()
                .associate { it.relativeTo(snapshot).joinToString("/") to it.readText() }
        }
        published[site] = files
        val info = PublishedSite(
            site,
            "https://$site.example.test",
            "r${published.size}",
            files.size,
            files.values.sumOf { it.length.toLong() },
            Instant.parse("2026-09-13T12:00:00Z"),
            hasIndex = "index.html" in files,
        )
        sites[site] = info
        if (answerLost) throw RegolithError.Unavailable("The pages role does not answer")

        return info
    }

    override suspend fun published(site: String): PublishedSite? = sites[site]

    /** When set, a publish goes live and its answer is lost on the way back. */
    @Volatile
    var answerLost = false

    override suspend fun sites(): List<PublishedSite> = sites.values.sortedBy { it.site }

    /** A site the pages role serves that this server never recorded, as a lost state directory leaves one. */
    fun stray(site: String) {
        sites[site] = PublishedSite(site, "https://$site.example.test", "r0", 1, 2, Instant.parse("2026-09-01T00:00:00Z"), hasIndex = true)
        published[site] = mapOf("index.html" to "hi")
    }

    override suspend fun unpublish(site: String) {
        sites.remove(site)
        published.remove(site)
    }
}

class FakeHomes(var freeBytes: Long = Long.MAX_VALUE) : HomeStore {
    /** Homes that exist on "disk", with their size; `open` adds one, `destroy` removes it. */
    val disks = ConcurrentHashMap<SandboxId, Int>()

    override suspend fun recover() = Unit

    /** Home volumes whose name holds no sandbox id, as a server from before ids left them. */
    val unrecognized = CopyOnWriteArrayList<String>()

    override suspend fun list(): List<SandboxId> = disks.keys.toList()

    override suspend fun unrecognized(): List<String> = unrecognized.toList()

    override suspend fun sizeMb(sandbox: SandboxId): Int? = disks[sandbox]

    val open: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()
    val destroyed = CopyOnWriteArrayList<SandboxId>()

    override suspend fun open(sandbox: SandboxId, sizeMb: Int): HomeMount {
        check((disks[sandbox] ?: 0) <= sizeMb) { "A home never shrinks" }
        open += sandbox
        disks[sandbox] = sizeMb

        return HomeMount("home-$sandbox")
    }

    override suspend fun close(sandbox: SandboxId) {
        open -= sandbox
    }

    /** Homes whose disk cannot be taken apart, as a volume the daemon still holds a mount of. */
    val stuck: MutableSet<SandboxId> = ConcurrentHashMap.newKeySet()

    /** When set, holds every home destroy at its beginning until the test opens it. */
    @Volatile
    var destroyGate: Gate? = null

    override suspend fun destroy(sandbox: SandboxId) {
        destroyGate?.pass()
        check(sandbox !in stuck) { "The home disk volume of $sandbox is still in use" }
        destroyed += sandbox
        disks.remove(sandbox)
        snapshots.keys.removeIf { it.first == sandbox }
    }

    override suspend fun hostFreeBytes(): Long = freeBytes

    /** Snapshots that exist on "disk", with the size of the home each was taken of. */
    val snapshots = ConcurrentHashMap<Pair<SandboxId, SnapshotId>, Int>()

    /** Every home that was restored, with the snapshot it was restored from, in order. */
    val restored = CopyOnWriteArrayList<Pair<SandboxId, SnapshotId>>()

    /** When set, holds every snapshot once its copy is on the disk until the test opens it. */
    @Volatile
    var snapshotGate: Gate? = null

    override suspend fun snapshot(sandbox: SandboxId, snapshot: SnapshotId): Long {
        check(sandbox !in open) { "The home of $sandbox is attached to a session" }
        snapshots[sandbox to snapshot] = checkNotNull(disks[sandbox]) { "$sandbox has no home" }
        snapshotGate?.pass()

        return SNAPSHOT_BYTES
    }

    override suspend fun restore(sandbox: SandboxId, snapshot: SnapshotId, sizeMb: Int) {
        check(sandbox !in open) { "The home of $sandbox is attached to a session" }
        disks[sandbox] = checkNotNull(snapshots[sandbox to snapshot]) { "No snapshot $snapshot of $sandbox" }
        restored += sandbox to snapshot
    }

    /** When set, holds every clone at its beginning until the test opens it. */
    @Volatile
    var cloneGate: Gate? = null

    /** Every home made as a copy of a snapshot, in order. */
    val cloned = CopyOnWriteArrayList<SandboxId>()

    override suspend fun clone(source: SandboxId, snapshot: SnapshotId, target: SandboxId, sizeMb: Int) {
        cloned += target
        cloneGate?.pass()
        check(!disks.containsKey(target)) { "$target already has a home" }
        disks[target] = checkNotNull(snapshots[source to snapshot]) { "No snapshot $snapshot of $source" }
    }

    override suspend fun deleteSnapshot(sandbox: SandboxId, snapshot: SnapshotId) {
        snapshots.remove(sandbox to snapshot)
    }

    companion object {
        const val SNAPSHOT_BYTES = 4096L
    }
}

class FakeEnforcer : NetworkEnforcer {
    val applied = ConcurrentHashMap<SandboxId, NetworkPolicy>()

    /** Every network the floor was installed on, in order. */
    val installed = CopyOnWriteArrayList<SandboxNetwork>()

    @Volatile
    var holds = true

    /** When set, installing the floor fails the way a host whose rules cannot be applied makes it. */
    @Volatile
    var installFails = false

    /** When set, holds every install of the floor at its beginning until the test opens it. */
    @Volatile
    var installGate: Gate? = null

    // a floor just installed holds, until a test takes it away again.
    override suspend fun install(network: SandboxNetwork) {
        installGate?.pass()
        check(!installFails) { "The network floor could not be installed" }
        installed += network
        holds = true
    }

    override suspend fun verifyAndRepair(): Boolean = holds

    override suspend fun reviveProxy() = Unit

    /** When set, changing the policy of a running session fails the way a helper that cannot run makes it. */
    @Volatile
    var applyFails = false

    /** When set, holds every policy change at its beginning until the test opens it. */
    @Volatile
    var applyGate: Gate? = null

    override suspend fun apply(sandbox: SandboxId, address: String, policy: NetworkPolicy.Attached) {
        applyGate?.pass()
        check(!applyFails) { "The firewall helper failed" }
        applied[sandbox] = policy
    }

    override suspend fun change(sandbox: SandboxId, policy: NetworkPolicy.Attached) = apply(sandbox, "", policy)

    override suspend fun release(sandbox: SandboxId) {
        applied.remove(sandbox)
    }
}

/** A point a fake stops at: [reached] says something got there, and nothing passes until [open]. */
class Gate {
    val reached = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()

    suspend fun pass() {
        reached.complete(Unit)
        opened.await()
    }

    fun open() {
        opened.complete(Unit)
    }
}

/** A clock a test moves by hand. */
class MutableClock(var current: Instant = Instant.parse("2026-09-13T12:00:00Z")) : Clock {
    override fun now(): Instant = current

    fun advance(by: Duration) {
        current += by
    }
}
