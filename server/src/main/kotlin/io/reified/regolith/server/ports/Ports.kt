package io.reified.regolith.server.ports

import io.reified.regolith.server.domain.Exec
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.FileEntry
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SnapshotId
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import kotlin.time.Instant

/*
 * the application talks to the outside world only through these interfaces. each has one
 * production adapter; tests use fakes. an adapter never calls back into the application.
 */

/** The bridge every session joins, as the runtime created it. */
data class SandboxNetwork(val name: String, val bridge: String, val subnet: String, val gateway: String)

/**
 * A home ready to mount: the volume the runtime attaches at the sandbox home, and the block device
 * behind it when there is one, so the runtime can throttle its I/O.
 */
data class HomeMount(val volume: String, val device: String? = null)

/**
 * A started session's address on [SandboxNetwork], or null while the session is detached from every
 * network, which is what the `none` policy means.
 */
data class SessionHandle(val address: String?)

data class ExecSpec(
    val id: ExecId,
    val command: ExecCommand,
    val cwd: String,
    val env: Map<String, String>,
    val stdin: Boolean,
)

/** The local end of a command running inside a session. */
interface RunningProcess {
    val stdout: InputStream
    val stderr: InputStream

    /** Null when the exec was started without stdin. */
    val stdin: OutputStream?

    suspend fun awaitExit(): Int

    /**
     * Lets go of the command: closes the streams and ends the local client. The command itself may
     * keep running — only a signal or the end of the session stops it.
     */
    fun detach()
}

enum class Signal { TERM, KILL }

/** How often a session's limits have bitten since it started: kernel OOM kills and refused forks. */
data class LimitEvents(val oomKills: Long, val forksRefused: Long)

/** Containers: sessions, the commands inside them, and their files. */
interface SandboxRuntime {
    /** Removes sessions left by a previous run of this namespace and makes sure the network exists. */
    suspend fun initialize(): SandboxNetwork

    /** Makes sure the sandbox network exists, creating it anew if it was removed, and describes it as it now is. */
    suspend fun network(): SandboxNetwork

    /** Makes sure [image] is on the host, pulling it if it is not; a session start would do it anyway. */
    suspend fun pull(image: String)

    /**
     * Starts the session on [image], attached to the sandbox network, or detached when its policy is
     * `none`. The image is the one the sandbox's choice resolved to, which is whatever the server
     * offers for it now. A start that fails may leave a container behind, which the caller removes with
     * [stopSession].
     */
    suspend fun startSession(sandbox: Sandbox, home: HomeMount, image: String): SessionHandle

    /** Suspends every process of a running session, until [thaw]. */
    suspend fun freeze(sandbox: SandboxId)

    suspend fun thaw(sandbox: SandboxId)

    /** Attaches a running session to the sandbox network and returns its new address. */
    suspend fun attachNetwork(sandbox: SandboxId): String

    /**
     * Detaches a running session from every network. With no interface left it reaches nothing,
     * Docker's embedded DNS resolver included — which host rules alone could not stop, because that
     * resolver forwards queries from the daemon's own namespace.
     */
    suspend fun detachNetwork(sandbox: SandboxId)

    /** Removes the session's container, which ends every process in it; a no-op for no session. */
    suspend fun stopSession(sandbox: SandboxId)

    suspend fun exec(sandbox: SandboxId, spec: ExecSpec): RunningProcess

    /**
     * Whether the session's container still runs, asked of the daemon. It needs nothing started inside the
     * session, so it still answers when the session itself cannot.
     */
    suspend fun isRunning(sandbox: SandboxId): Boolean

    /** CPU time the whole session has used since it started, in microseconds, from its cgroup. */
    suspend fun cpuMicros(sandbox: SandboxId): Long

    /** The session's limit counters, from its cgroup. */
    suspend fun limitEvents(sandbox: SandboxId): LimitEvents

    /** Signals every process started by one exec, detached descendants included. */
    suspend fun signal(sandbox: SandboxId, exec: ExecId, signal: Signal)

    /** Describes [path]; a symlink is described as itself unless [follow] asks for what it points at. */
    suspend fun stat(sandbox: SandboxId, path: String, follow: Boolean = false): FileEntry

    /** Whether the sandbox user can open [path] for reading, which its mode alone does not decide. */
    suspend fun readable(sandbox: SandboxId, path: String): Boolean

    /** At most [maxEntries] entries of a directory. */
    suspend fun list(sandbox: SandboxId, path: String, maxEntries: Int): List<FileEntry>

    /** Streams a file, or the part of it [range] names, into [sink], stopping the read past [maxBytes]. */
    suspend fun read(sandbox: SandboxId, path: String, sink: OutputStream, maxBytes: Long, range: ByteRange? = null)

    /** Replaces [path] atomically, creating missing parent directories. */
    suspend fun write(sandbox: SandboxId, path: String, source: InputStream, maxBytes: Long): FileEntry

    /** Streams a directory as a tar archive written by the sandbox user, stopping past [maxBytes]. */
    suspend fun readArchive(sandbox: SandboxId, path: String, sink: OutputStream, maxBytes: Long)

    /**
     * Unpacks a tar archive into a directory as the sandbox user, creating the directory first. The archive
     * is bounded while it arrives; one that ends early or past [maxBytes] fails, and what it had unpacked
     * by then stays.
     */
    suspend fun writeArchive(sandbox: SandboxId, path: String, source: InputStream, maxBytes: Long)

    /** How full the sandbox's home is. */
    suspend fun homeUsage(sandbox: SandboxId): HomeUsage

    suspend fun delete(sandbox: SandboxId, path: String, recursive: Boolean)

    /** Every regular file under a directory, with its size; the pre-check before a publish copies it. */
    suspend fun tree(sandbox: SandboxId, path: String, maxFiles: Int): List<TreeFile>

    /**
     * Copies the regular files under a directory out of the session into [destination] on the server, as
     * a snapshot taken by the sandbox user. Symlinks and anything else that is not a plain file are left
     * behind. The copy is bounded while it happens: past any of [bounds] it stops and throws
     * [io.reified.regolith.server.domain.RegolithError.TooLarge], whatever the directory looked like
     * when it was listed.
     */
    suspend fun copyOut(sandbox: SandboxId, path: String, destination: Path, bounds: SnapshotBounds)
}

/** A part of a file: [length] bytes from [offset], or to its end when [length] is null. */
data class ByteRange(val offset: Long, val length: Long?)

/** The size of a home and how much of it is in use, in bytes, as its filesystem counts them. */
data class HomeUsage(val totalBytes: Long, val usedBytes: Long, val freeBytes: Long)

/** One file of a sandbox directory: where it is, relative to the directory, and how large. */
data class TreeFile(val path: String, val size: Long)

/** The most a snapshot may hold: files, bytes in one file, bytes in all of them. */
data class SnapshotBounds(val maxFiles: Int, val maxFileBytes: Long, val maxTotalBytes: Long)

/** What the pages role allows a site to hold; it owns these, the control plane only respects them. */
data class SiteLimits(val maxFiles: Int, val maxFileBytes: Long, val maxSiteBytes: Long) {
    /** The same caps, as the bound a snapshot is copied out under. */
    val bounds: SnapshotBounds get() = SnapshotBounds(maxFiles, maxFileBytes, maxSiteBytes)
}

/** A site as the pages role reports it; [hasIndex] is whether its top holds an `index.html`. */
data class PublishedSite(
    val site: String,
    val url: String,
    val release: String,
    val files: Int,
    val bytes: Long,
    val publishedAt: Instant,
    val hasIndex: Boolean,
)

/**
 * The public role, reached over HTTP. It is optional: without one configured the publish endpoints
 * answer `not_implemented`, and nothing else in the server changes.
 */
interface SitePublisher {
    /** The caps the pages role enforces, so a snapshot that cannot fit is refused before it is copied. */
    suspend fun limits(): SiteLimits

    /** Uploads the files under [snapshot] as one release and makes it the one visitors see. */
    suspend fun publish(site: String, snapshot: Path): PublishedSite

    suspend fun published(site: String): PublishedSite?

    /** Every site the pages role serves, whoever published it. */
    suspend fun sites(): List<PublishedSite>

    suspend fun unpublish(site: String)
}

/** Persistent homes, each a fixed-size filesystem of its own. */
interface HomeStore {
    /** Releases attachments a previous run left behind; called after the runtime removed its sessions. */
    suspend fun recover()

    /**
     * Creates the home on first use and grows an existing one to [sizeMb] before it is attached. A home
     * never shrinks: one already larger than [sizeMb] refuses to open.
     */
    suspend fun open(sandbox: SandboxId, sizeMb: Int): HomeMount

    /** Detaches a home after its session ended, keeping every file. */
    suspend fun close(sandbox: SandboxId)

    suspend fun destroy(sandbox: SandboxId)

    /** Free bytes left for homes on the host, for the storage guard. */
    suspend fun hostFreeBytes(): Long

    /** Every sandbox this namespace holds a home for, whether or not a record still claims it. */
    suspend fun list(): List<SandboxId>

    /**
     * Homes of this namespace whose name holds no sandbox id — left by a server from before ids, or
     * made by hand. No record can claim one and nothing here can open, adopt or delete it.
     */
    suspend fun unrecognized(): List<String>

    /** Size of the sandbox's existing home in MB, or null when it has none. */
    suspend fun sizeMb(sandbox: SandboxId): Int?

    /**
     * Copies the sandbox's home, which no session has open, into [snapshot] beside it, and returns the
     * bytes the copy takes on the host: the blocks its filesystem uses, not its size.
     */
    suspend fun snapshot(sandbox: SandboxId, snapshot: SnapshotId): Long

    /**
     * Replaces the sandbox's home, which no session has open, with a copy of [snapshot], which was taken of
     * a home of [sizeMb]: the size the copy takes on the host.
     */
    suspend fun restore(sandbox: SandboxId, snapshot: SnapshotId, sizeMb: Int)

    /** Makes [target]'s home, which does not exist yet, a copy of [source]'s [snapshot] of a home of [sizeMb]. */
    suspend fun clone(source: SandboxId, snapshot: SnapshotId, target: SandboxId, sizeMb: Int)

    suspend fun deleteSnapshot(sandbox: SandboxId, snapshot: SnapshotId)
}

/** The host-level network policy under every session. */
interface NetworkEnforcer {
    /**
     * Installs the platform floor for [network] and proves it holds from a throwaway session,
     * with a live control on a refused address. Throws when either fails; the server then refuses
     * to start.
     */
    suspend fun install(network: SandboxNetwork)

    /**
     * Reads the installed rules back and restores any drift. Returns false only when the floor could
     * not be restored.
     */
    suspend fun verifyAndRepair(): Boolean

    /**
     * Starts the egress proxy again when it is gone while some session's policy needs it. Until then those
     * sessions reach nothing by name, which is safe but not what they were given; the floor is untouched.
     */
    suspend fun reviveProxy()

    /**
     * Applies one sandbox's policy to the traffic of [address], on top of the floor, replacing what was
     * applied before. An address with no policy applied reaches nothing, so a session is confined from
     * the moment it has an address. [policy] is never `none`: that session has no address.
     */
    suspend fun apply(sandbox: SandboxId, address: String, policy: NetworkPolicy.Attached)

    /**
     * Replaces the policy of a sandbox on the address it has. Throws when that address is not its own any more:
     * its container has exited, and another session was given the address since.
     */
    suspend fun change(sandbox: SandboxId, policy: NetworkPolicy.Attached)

    suspend fun release(sandbox: SandboxId)
}

/** Durable records of sandboxes and execs, and where exec output is written. */
interface StateStore {
    suspend fun sandboxes(): List<Sandbox>

    suspend fun save(sandbox: Sandbox)

    /** Deletes the sandbox record together with every exec record and output file. */
    suspend fun delete(sandbox: SandboxId)

    suspend fun execs(sandbox: SandboxId): List<Exec>

    /** One exec's record, or null when there is none. */
    suspend fun exec(sandbox: SandboxId, id: ExecId): Exec?

    /** Writes an exec record; one whose sandbox has no record any more is dropped. */
    suspend fun save(exec: Exec)

    suspend fun deleteExec(sandbox: SandboxId, id: ExecId)

    fun outputFile(sandbox: SandboxId, id: ExecId): Path

    /**
     * Notes that [copy] is being made, before any record names it, until [settled]. A server that dies in between
     * finds the note at its next start, and knows what is there for an unfinished copy rather than somebody's
     * files.
     */
    suspend fun making(copy: UnfinishedCopy)

    /** Takes the note back: a record names the copy, or the copy is gone again. */
    suspend fun settled(copy: UnfinishedCopy)

    suspend fun unfinished(): List<UnfinishedCopy>
}

/** A copy no record names yet: [snapshot] of the sandbox's home, or the home itself when there is none. */
data class UnfinishedCopy(val sandbox: SandboxId, val snapshot: SnapshotId? = null)
