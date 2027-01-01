package io.reified.regolith.server.app

import io.reified.regolith.server.config.ServerConfig
import io.reified.regolith.server.domain.EntryType
import io.reified.regolith.server.domain.FileEntry
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.requireValid
import io.reified.regolith.server.ports.ByteRange
import io.reified.regolith.server.ports.HomeUsage
import io.reified.regolith.server.ports.SandboxRuntime
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream

/** A directory's entries, and whether there were more than a listing returns. */
data class Listing(val entries: List<FileEntry>, val truncated: Boolean)

/**
 * Files inside a sandbox. Every operation runs inside the session as the sandbox user, so it can
 * reach exactly what a command could and nothing more; the sandbox is the boundary, not the path.
 * Each one holds a lease on the session while it runs, and every transfer is bounded by the server's
 * file limit while it happens.
 */
class SandboxFiles(
    private val sandboxes: Sandboxes,
    private val runtime: SandboxRuntime,
    private val config: ServerConfig,
) {

    suspend fun stat(id: SandboxId, path: String): FileEntry = sandboxes.withLease(id) { runtime.stat(id, resolvePath(path)) }

    suspend fun list(id: SandboxId, path: String): Listing = sandboxes.withLease(id) {
        val entries = runtime.list(id, resolvePath(path), MAX_ENTRIES + 1)

        Listing(entries.take(MAX_ENTRIES), truncated = entries.size > MAX_ENTRIES)
    }

    /**
     * Checks that [path] is a readable regular file, or that a symlink leads to one, and that what [range]
     * asks of it fits within [maxBytes] and the server's own limit, before any byte is sent. Returns the
     * bound the read itself must keep to.
     */
    suspend fun openForRead(id: SandboxId, path: String, maxBytes: Long?, range: ByteRange?): Long = sandboxes.withLease(id) {
        val limit = minOf(maxBytes ?: Long.MAX_VALUE, config.limits.maxFileBytes)
        val resolved = resolvePath(path)
        range?.let { requireValid(it.offset >= 0 && (it.length == null || it.length > 0)) { "offset is not negative and length is positive" } }
        val entry = runtime.stat(id, resolved, follow = true)
        // anything else could block the read forever: a fifo never ends, and a device need not.
        if (entry.type != EntryType.FILE) throw RegolithError.Invalid("`${entry.path}` is not a regular file")
        val available = (entry.size - (range?.offset ?: 0)).coerceAtLeast(0)
        val wanted = range?.length?.let { minOf(it, available) } ?: available

        if (wanted > limit) {
            throw RegolithError.TooLarge("Reading `${entry.path}` would return more than $limit bytes; read a range of it")
        }

        // the status is committed before the first byte, so a read the sandbox user cannot do has to be
        // refused here: afterward the only way left to report it is breaking the body off.
        if (!runtime.readable(id, resolved)) throw RegolithError.Invalid("Permission denied: `${entry.path}`")

        limit
    }

    /** Streams the file, or the part [range] names, into [sink], stopping the read the moment it grows past [maxBytes]. */
    suspend fun read(id: SandboxId, path: String, sink: OutputStream, maxBytes: Long, range: ByteRange?) =
        sandboxes.withLease(id) { runtime.read(id, resolvePath(path), sink, maxBytes, range) }

    suspend fun write(id: SandboxId, path: String, source: InputStream, declaredBytes: Long?): FileEntry {
        val max = requireDeclared(declaredBytes)

        // no storage gate here: the body lands in the home, a disk of its own size, and takes no host space.
        return sandboxes.withLease(id) { runtime.write(id, resolvePath(path), whole(source, declaredBytes), max) }
    }

    suspend fun delete(id: SandboxId, path: String, recursive: Boolean) =
        sandboxes.withLease(id) { runtime.delete(id, resolvePath(path), recursive) }

    /** Checks that [path] is a directory before an archive of it is sent; the archive is bounded while it streams. */
    suspend fun openArchive(id: SandboxId, path: String) = sandboxes.withLease(id) {
        val entry = runtime.stat(id, resolvePath(path), follow = true)
        requireValid(entry.type == EntryType.DIRECTORY) { "`${entry.path}` is not a directory" }
    }

    /** Streams [path] as a tar archive into [sink]. */
    suspend fun readArchive(id: SandboxId, path: String, sink: OutputStream) =
        sandboxes.withLease(id) { runtime.readArchive(id, resolvePath(path), sink, config.limits.maxFileBytes) }

    /** Unpacks a tar archive into [path], creating it when it does not exist. */
    suspend fun writeArchive(id: SandboxId, path: String, source: InputStream, declaredBytes: Long?) {
        val max = requireDeclared(declaredBytes)

        sandboxes.withLease(id) { runtime.writeArchive(id, resolvePath(path), whole(source, declaredBytes), max) }
    }

    suspend fun homeUsage(id: SandboxId): HomeUsage = sandboxes.withLease(id) { runtime.homeUsage(id) }

    // a connection that breaks ends its body like one that was sent in full, and a fragment must never pass
    // for the file.
    private fun whole(source: InputStream, declaredBytes: Long?): InputStream = declaredBytes?.let { DeclaredBody(source, it) } ?: source

    private fun requireDeclared(declaredBytes: Long?): Long {
        val max = config.limits.maxFileBytes
        if (declaredBytes != null && declaredBytes > max) throw RegolithError.TooLarge("A transfer is limited to $max bytes")

        return max
    }

    private companion object {
        const val MAX_ENTRIES = 10_000
    }
}

/** A request body of [declared] bytes, whose end before the last of them is a failure rather than an end. */
private class DeclaredBody(source: InputStream, private val declared: Long) : FilterInputStream(source) {
    private var received = 0L

    override fun read(): Int = super.read().also { if (it < 0) ended() else received++ }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it < 0) ended() else received += it }

    private fun ended() {
        requireValid(received >= declared) { "The body ended after $received of the $declared bytes it was said to have" }
    }
}
