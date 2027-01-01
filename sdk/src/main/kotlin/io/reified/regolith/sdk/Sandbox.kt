package io.reified.regolith.sdk

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.reified.regolith.protocol.CreateSandboxRequest
import io.reified.regolith.protocol.CreateSnapshotRequest
import io.reified.regolith.protocol.DirectoryListing
import io.reified.regolith.protocol.ErrorCodes
import io.reified.regolith.protocol.ExecInfo
import io.reified.regolith.protocol.ExecPage
import io.reified.regolith.protocol.ExecRequest
import io.reified.regolith.protocol.FileEntry
import io.reified.regolith.protocol.HomeUsage
import io.reified.regolith.protocol.IDEMPOTENCY_KEY_HEADER
import io.reified.regolith.protocol.Ids
import io.reified.regolith.protocol.OutputKind
import io.reified.regolith.protocol.OutputPage
import io.reified.regolith.protocol.PublishRequest
import io.reified.regolith.protocol.PublishedSite
import io.reified.regolith.protocol.SandboxInfo
import io.reified.regolith.protocol.SnapshotInfo
import io.reified.regolith.protocol.SnapshotPage
import io.reified.regolith.protocol.UpdateSandboxRequest
import io.reified.regolith.protocol.UpdateSiteRequest
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.time.Instant

/** One sandbox on the server, addressed by the id the server gave it. */
public class Sandbox internal constructor(private val client: RegolithClient, public val id: String) {
    private val path = "/v1/sandboxes/$id"

    /** File operations inside this sandbox. */
    public val files: SandboxFiles = SandboxFiles(client, path)

    public suspend fun get(): SandboxInfo = client.call(HttpMethod.Get, path, SandboxInfo.serializer())

    /** Changes configuration; a network policy applies to a running session at once. */
    public suspend fun update(request: UpdateSandboxRequest): SandboxInfo =
        client.call(HttpMethod.Patch, path, SandboxInfo.serializer()) { with(client) { jsonBody(UpdateSandboxRequest.serializer(), request) } }

    /** Deletes the sandbox with its home; there is no undo. */
    public suspend fun delete() {
        client.send(HttpMethod.Delete, path)
    }

    /** Starts a session ahead of the first command; any operation would start one anyway. */
    public suspend fun start(): SandboxInfo = client.call(HttpMethod.Post, "$path/start", SandboxInfo.serializer())

    /** Ends the session, interrupting its commands; the home and its files stay. */
    public suspend fun stop(): SandboxInfo = client.call(HttpMethod.Post, "$path/stop", SandboxInfo.serializer())

    /**
     * Starts a command and returns at once. Every start carries an idempotency key — [idempotencyKey], or one
     * made here — so a start whose answer was lost is sent again and returns the exec the first attempt
     * started instead of running the command twice. Pass your own key to keep that across processes. The
     * server keeps a key as long as the exec's record, so a retry long after many newer commands ran in the
     * sandbox may find it gone.
     */
    public suspend fun startExec(request: ExecRequest, idempotencyKey: String? = null): Exec =
        Exec(client, path, begin(request, idempotencyKey, waitSeconds = 0).exec.id)

    /**
     * Starts a command, waits up to [waitSeconds] for it to finish — the server holds no request longer than 30
     * seconds — and returns its first page of output: a short command is done in one round trip. Read on from [OutputPage.nextOffset] with [exec] unless
     * [OutputPage.complete] says there is nothing more.
     */
    public suspend fun startExec(request: ExecRequest, waitSeconds: Int, idempotencyKey: String? = null): OutputPage {
        require(waitSeconds >= 0) { "waitSeconds must not be negative" }

        return begin(request, idempotencyKey, waitSeconds)
    }

    private suspend fun begin(request: ExecRequest, idempotencyKey: String?, waitSeconds: Int): OutputPage {
        val key = idempotencyKey ?: UUID.randomUUID().toString()
        val timeout = waitSeconds * 1000L + RegolithClient.DEFAULT_TIMEOUT_MILLIS

        return client.call(HttpMethod.Post, "$path/execs", OutputPage.serializer(), timeout, idempotent = true) {
            with(client) { jsonBody(ExecRequest.serializer(), request) }
            header(IDEMPOTENCY_KEY_HEADER, key)
            if (waitSeconds > 0) url.parameters.append("waitSeconds", waitSeconds.toString())
        }
    }

    /**
     * Runs a command to its end and collects its output, keeping at most [maxOutputChars] characters
     * of each stream; the rest is counted in [ExecResult.truncated] rather than held in memory.
     *
     * Canceling this call, a `withTimeout` around it included, stops the waiting and not the command, which runs
     * on to its own timeout. Give the command one in [request], or use [startExec] for a handle to cancel.
     */
    public suspend fun run(request: ExecRequest, idempotencyKey: String? = null, maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS): ExecResult {
        val stdout = BoundedText(maxOutputChars)
        val stderr = BoundedText(maxOutputChars)
        val combined = BoundedText(maxOutputChars)
        var serverTruncated = false
        val collect: (OutputPage) -> Unit = { page ->
            page.frames.forEach { frame ->
                when (frame.kind) {
                    OutputKind.STDOUT -> stdout.append(frame.text)
                    OutputKind.STDERR -> stderr.append(frame.text)
                    OutputKind.GAP -> serverTruncated = true
                }
                if (frame.kind != OutputKind.GAP) combined.append(frame.text)
            }
        }
        val first = startExec(request, RUN_WAIT_SECONDS, idempotencyKey)
        collect(first)
        // the page that completes the exec carries it, so there is nothing left to ask for afterward.
        val last = if (first.complete) first else exec(first.exec.id).pages(first.nextOffset) { collect(it) }

        return ExecResult(
            info = last.exec,
            stdout = stdout.toString(),
            stderr = stderr.toString(),
            combined = combined.toString(),
            truncated = serverTruncated || stdout.truncated || stderr.truncated || combined.truncated,
        )
    }

    /** Runs a shell script to its end; see [run]. */
    public suspend fun run(shell: String, timeoutSeconds: Int? = null): ExecResult =
        run(ExecRequest(shell = shell, timeoutSeconds = timeoutSeconds))

    /**
     * Publishes a directory of this sandbox to the server's pages role and returns its public address,
     * which the server chooses and keeps for this sandbox.
     *
     * What goes out is a snapshot taken now, not the home itself: the files keep changing afterward and
     * the site does not. Publishing again replaces it atomically, at the same address.
     *
     * The server takes the site down at [until]. Without it the site gets the server's default term
     * (`defaults.siteDays` in [RegolithClient.info]) counted from now, or keeps a longer term it already
     * has; a term beyond `limits.maxSiteDays` from now is refused. A site past its term is gone, so
     * publishing then is a new site at a new address.
     */
    public suspend fun publish(directory: String, until: Instant? = null): PublishedSite =
        client.call(HttpMethod.Post, "$path/site", PublishedSite.serializer(), RegolithClient.PUBLISH_TIMEOUT_MILLIS) {
            with(client) { jsonBody(PublishRequest.serializer(), PublishRequest(directory, until)) }
        }

    /** Moves the site's term to [until], earlier or later than it was; fails when nothing is published. */
    public suspend fun setSiteTerm(until: Instant): PublishedSite =
        client.call(HttpMethod.Patch, "$path/site", PublishedSite.serializer()) {
            with(client) { jsonBody(UpdateSiteRequest.serializer(), UpdateSiteRequest(until)) }
        }

    /** What this sandbox has published, or null when it has published nothing. */
    public suspend fun siteOrNull(): PublishedSite? =
        absentAsNull { client.call(HttpMethod.Get, "$path/site", PublishedSite.serializer()) }

    /**
     * Takes the site down and returns whether there was one; the sandbox and its files are untouched.
     * Its address goes with it, and the next publish gets a new one.
     */
    public suspend fun unpublish(): Boolean =
        absentAsNull { client.send(HttpMethod.Delete, "$path/site") } != null

    /**
     * Copies the home into a new snapshot and returns it once the copy is done. A home is copied only while
     * nothing has it open, so a running session is stopped first, its commands ending `interrupted`; the next
     * command starts a new session on the same home. `limits.maxSnapshots` in [RegolithClient.info] says how
     * many a sandbox keeps.
     *
     * A [note] says what the snapshot keeps — `before the upgrade` — so whoever lists the snapshots later can
     * tell them apart by more than their time: up to 200 characters on one line, kept as given.
     */
    public suspend fun snapshot(note: String? = null): SnapshotInfo =
        client.call(HttpMethod.Post, "$path/snapshots", SnapshotInfo.serializer(), RegolithClient.COPY_TIMEOUT_MILLIS) {
            with(client) { jsonBody(CreateSnapshotRequest.serializer(), CreateSnapshotRequest(note)) }
        }

    /** This sandbox's snapshots, oldest first. */
    public suspend fun snapshots(): List<SnapshotInfo> = client.call(HttpMethod.Get, "$path/snapshots", SnapshotPage.serializer()).snapshots

    /**
     * Replaces the home with a copy of [snapshot], stopping a running session first. Everything written
     * since the snapshot was taken is gone; the snapshot itself stays, to be restored again.
     */
    public suspend fun restore(snapshot: String): SandboxInfo =
        client.call(HttpMethod.Post, "$path/snapshots/${snapshotId(snapshot)}/restore", SandboxInfo.serializer(), RegolithClient.COPY_TIMEOUT_MILLIS)

    /** Deletes [snapshot]; the home and the other snapshots are untouched. */
    public suspend fun deleteSnapshot(snapshot: String) {
        client.send(HttpMethod.Delete, "$path/snapshots/${snapshotId(snapshot)}")
    }

    /** A handle to an exec started earlier, for example by a previous process. */
    public fun exec(id: String): Exec {
        require(Ids.isId(id)) { "`$id` is not an exec id: ids are ${Ids.LENGTH} hex characters" }

        return Exec(client, path, id)
    }

    /** Recent execs, newest first. */
    public suspend fun execs(): List<ExecInfo> = client.call(HttpMethod.Get, "$path/execs", ExecPage.serializer()).execs

    private fun snapshotId(id: String): String {
        require(Ids.isId(id)) { "`$id` is not a snapshot id: ids are ${Ids.LENGTH} hex characters" }

        return id
    }

    public companion object {
        public const val DEFAULT_MAX_OUTPUT_CHARS: Int = 1_000_000

        // how long a run's start waits on the server: most commands an agent runs end well within it.
        private const val RUN_WAIT_SECONDS = 20
    }
}

/** Files inside one sandbox. A relative path resolves against the sandbox home. */
public class SandboxFiles internal constructor(private val client: RegolithClient, private val sandboxPath: String) {
    /** The file's bytes, as many as the server's `maxFileBytes` allows. */
    public suspend fun read(path: String): ByteArray = download(path, maxBytes = null)

    /**
     * The file's bytes, no more than [maxBytes] of them. The server refuses a larger file with
     * `payload_too_large` before sending any of it, and this client stops with the same failure the
     * moment a response runs past [maxBytes], so a server that ignores the bound cannot make it hold more.
     */
    public suspend fun read(path: String, maxBytes: Long): ByteArray {
        require(maxBytes > 0) { "maxBytes must be positive" }

        return download(path, maxBytes)
    }

    /**
     * [length] bytes of the file from [offset], or the rest of it without [length]; for reading a large file
     * in parts. The server refuses a part larger than its `maxFileBytes`.
     */
    public suspend fun readRange(path: String, offset: Long, length: Long? = null): ByteArray {
        require(offset >= 0) { "offset must not be negative" }
        require(length == null || length > 0) { "length must be positive" }

        return download(path, maxBytes = length) {
            url.parameters.append("offset", offset.toString())
            length?.let { url.parameters.append("length", it.toString()) }
        }
    }

    public suspend fun readText(path: String): String = read(path).decodeToString()

    /** The file as UTF-8 text, from no more than [maxBytes] of it; see [read]. */
    public suspend fun readText(path: String, maxBytes: Long): String = read(path, maxBytes).decodeToString()

    /** Replaces the file atomically, creating missing parent directories. */
    public suspend fun write(path: String, bytes: ByteArray): FileEntry =
        client.call(HttpMethod.Put, "$sandboxPath/files/content", FileEntry.serializer()) {
            url.parameters.append("path", path)
            setBody(ByteArrayContent(bytes, ContentType.Application.OctetStream))
        }

    public suspend fun write(path: String, text: String): FileEntry = write(path, text.encodeToByteArray())

    /** The entries of a directory; [DirectoryListing.truncated] says it holds more than were returned. */
    public suspend fun list(path: String): DirectoryListing =
        client.call(HttpMethod.Get, "$sandboxPath/files/entries", DirectoryListing.serializer()) { url.parameters.append("path", path) }

    /** How full the home is. */
    public suspend fun usage(): HomeUsage = client.call(HttpMethod.Get, "$sandboxPath/files/usage", HomeUsage.serializer())

    /**
     * A directory as a tar archive, written by the sandbox user, of at most the server's `maxFileBytes`. How
     * large one is shows only while it streams, so one larger breaks off and ends in a
     * [RegolithConnectionException].
     */
    public suspend fun readArchive(path: String): ByteArray = client.stream(
        HttpMethod.Get,
        "$sandboxPath/files/archive",
        configure = { url.parameters.append("path", path) },
    ) { response -> response.bodyAsChannel().readAtMost(path, maxBytes = null) }

    /**
     * Unpacks a tar archive into a directory, creating it when it is missing; files already there with the
     * same names are replaced. An archive that fails part of the way leaves what it had unpacked.
     */
    public suspend fun writeArchive(path: String, tar: ByteArray) {
        client.send(HttpMethod.Put, "$sandboxPath/files/archive") {
            url.parameters.append("path", path)
            setBody(ByteArrayContent(tar, TAR))
        }
    }

    public suspend fun stat(path: String): FileEntry =
        client.call(HttpMethod.Get, "$sandboxPath/files/stat", FileEntry.serializer()) { url.parameters.append("path", path) }

    public suspend fun delete(path: String, recursive: Boolean = false) {
        client.send(HttpMethod.Delete, "$sandboxPath/files") {
            url.parameters.append("path", path)
            if (recursive) url.parameters.append("recursive", "true")
        }
    }

    private suspend fun download(path: String, maxBytes: Long?, configure: HttpRequestBuilder.() -> Unit = {}): ByteArray = client.stream(
        HttpMethod.Get,
        "$sandboxPath/files/content",
        configure = {
            url.parameters.append("path", path)
            maxBytes?.let { url.parameters.append("maxBytes", it.toString()) }
            configure()
        },
    ) { response -> response.bodyAsChannel().readAtMost(path, maxBytes) }

    /** Reads the whole channel, failing as soon as it holds more than [maxBytes]; null reads it all. */
    private suspend fun ByteReadChannel.readAtMost(path: String, maxBytes: Long?): ByteArray {
        val kept = ByteArrayOutputStream()
        val chunk = ByteArray(CHUNK_BYTES)

        while (true) {
            val count = readAvailable(chunk)
            if (count < 0) break
            if (maxBytes != null && kept.size() + count > maxBytes) {
                cancel()
                throw RegolithException(HttpStatusCode.PayloadTooLarge.value, ErrorCodes.PAYLOAD_TOO_LARGE, "`$path` is larger than $maxBytes bytes")
            }
            kept.write(chunk, 0, count)
        }

        return kept.toByteArray()
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
        val TAR = ContentType("application", "x-tar")
    }
}

/**
 * A `not_found` from a call that asks about one thing means that thing is absent. Nothing is
 * published is an answer about a sandbox, not a failure of the call, and every caller would
 * otherwise write this out to tell the two apart.
 */
private inline fun <T : Any> absentAsNull(block: () -> T): T? =
    try {
        block()
    } catch (e: RegolithException) {
        if (e.code == ErrorCodes.NOT_FOUND) null else throw e
    }

internal class BoundedText(private val max: Int) {
    private val builder = StringBuilder()

    var truncated: Boolean = false
        private set

    fun append(text: String) {
        val room = max - builder.length
        if (text.length > room) truncated = true
        if (room > 0) builder.append(text, 0, minOf(room, text.length))
    }

    override fun toString(): String = builder.toString()
}
