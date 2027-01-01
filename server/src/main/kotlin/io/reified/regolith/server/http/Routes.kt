package io.reified.regolith.server.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.http.HttpHeaders
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.readBuffer
import io.reified.regolith.protocol.CreateSandboxRequest
import io.reified.regolith.protocol.CreateSnapshotRequest
import io.reified.regolith.protocol.DirectoryListing
import io.reified.regolith.protocol.ExecInfo
import io.reified.regolith.protocol.ExecPage
import io.reified.regolith.protocol.ExecRequest
import io.reified.regolith.protocol.IDEMPOTENCY_KEY_HEADER
import io.reified.regolith.protocol.OutputFrame
import io.reified.regolith.protocol.OutputPage
import io.reified.regolith.protocol.PublishRequest
import io.reified.regolith.protocol.RegolithJson
import io.reified.regolith.protocol.SandboxPage
import io.reified.regolith.protocol.SnapshotPage
import io.reified.regolith.protocol.UpdateSandboxRequest
import io.reified.regolith.protocol.UpdateSiteRequest
import io.reified.regolith.server.app.OutputSlice
import io.reified.regolith.server.app.ReadFrom
import io.reified.regolith.server.app.Services
import io.reified.regolith.server.domain.Alias
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SnapshotNote
import io.reified.regolith.server.domain.requireValid
import io.reified.regolith.server.ports.ByteRange
import kotlinx.io.readByteArray
import kotlin.time.Duration

internal fun Route.sandboxRoutes(services: Services) = route("/sandboxes") {
    fun info(sandbox: Sandbox) =
        sandbox.toInfo(services.sessions.get(sandbox.id), services.sessions.lastEnd(sandbox.id), services.config.images)

    get {
        val query = call.request.queryParameters
        query["alias"]?.let { raw ->
            val found = services.sandboxes.byAlias(Alias.parse(raw))

            return@get call.respond(SandboxPage(listOfNotNull(found?.let(::info))))
        }
        val labels = query.getAll("label").orEmpty().map { raw ->
            val key = raw.substringBefore('=')
            requireValid('=' in raw && key.isNotEmpty()) { "A label filter is written as key=value" }
            key to raw.substringAfter('=')
        }
        val limit = query["limit"]?.let { it.toIntOrNull() ?: throw RegolithError.Invalid("limit must be a whole number") } ?: DEFAULT_PAGE
        val (page, next) = services.sandboxes.list(labels, limit, query["cursor"])
        call.respond(SandboxPage(page.map(::info), next))
    }
    post {
        val request = call.jsonBody(CreateSandboxRequest.serializer(), empty = CreateSandboxRequest())
        val (sandbox, created) = services.sandboxes.create(request.alias?.let(Alias::parse), request.toDomain())
        call.respond(if (created) HttpStatusCode.Created else HttpStatusCode.OK, info(sandbox))
    }

    route("/{id}") {
        get {
            call.respond(info(services.sandboxes.require(call.sandboxId())))
        }
        patch {
            val request = call.jsonBody(UpdateSandboxRequest.serializer())
            call.respond(info(services.sandboxes.update(call.sandboxId(), request.toDomain())))
        }
        delete {
            services.sandboxes.delete(call.sandboxId())
            call.respond(HttpStatusCode.NoContent)
        }
        post("/start") {
            call.respond(info(services.sandboxes.start(call.sandboxId())))
        }
        post("/stop") {
            val id = call.sandboxId()
            services.sandboxes.stop(id)
            call.respond(info(services.sandboxes.require(id)))
        }
        post("/site") {
            val request = call.jsonBody(PublishRequest.serializer())
            call.respond(services.sites.publish(call.sandboxId(), request.path, request.until).toWire())
        }
        get("/site") {
            call.respond(services.sites.published(call.sandboxId()).toWire())
        }
        patch("/site") {
            val request = call.jsonBody(UpdateSiteRequest.serializer())
            val id = call.sandboxId()
            call.respond((request.until?.let { services.sites.term(id, it) } ?: services.sites.published(id)).toWire())
        }
        delete("/site") {
            services.sites.unpublish(call.sandboxId())
            call.respond(HttpStatusCode.NoContent)
        }

        route("/snapshots") {
            get {
                call.respond(SnapshotPage(services.sandboxes.require(call.sandboxId()).snapshots.map { it.toWire() }))
            }
            post {
                val request = call.jsonBody(CreateSnapshotRequest.serializer(), empty = CreateSnapshotRequest())
                val snapshot = services.sandboxes.snapshot(call.sandboxId(), request.note?.let(SnapshotNote::parse))
                call.respond(HttpStatusCode.Created, snapshot.toWire())
            }
            delete("/{snapshot}") {
                services.sandboxes.deleteSnapshot(call.sandboxId(), call.snapshotId())
                call.respond(HttpStatusCode.NoContent)
            }
            post("/{snapshot}/restore") {
                call.respond(info(services.sandboxes.restore(call.sandboxId(), call.snapshotId())))
            }
        }
    }
}

internal fun Route.execRoutes(services: Services) = route("/sandboxes/{id}/execs") {
    val execs = services.execs

    // with waitSeconds the answer holds the command's first page of output once it has finished, or what it
    // printed by then: a short command is one round trip.
    post {
        val request = call.jsonBody(ExecRequest.serializer())
        val sandbox = call.sandboxId()
        val wait = call.waitParameter()
        val exec = execs.start(sandbox, request.toDomain(), call.request.headers[IDEMPOTENCY_KEY_HEADER])
        if (wait > Duration.ZERO) execs.await(sandbox, exec.id, wait)
        val slice = execs.read(sandbox, exec.id, ReadFrom.Offset(0), PAGE_BYTES, Duration.ZERO)
        call.respond(HttpStatusCode.Created, slice.toPage(execs.stdinOpen(exec.id)))
    }
    get {
        val sandbox = call.sandboxId()
        services.sandboxes.require(sandbox)
        call.respond(ExecPage(execs.list(sandbox).map { it.toInfo(execs.stdinOpen(it.id)) }))
    }

    route("/{exec}") {
        get {
            val exec = execs.await(call.sandboxId(), call.execId(), call.waitParameter())
            call.respond(exec.toInfo(execs.stdinOpen(exec.id)))
        }
        post("/cancel") {
            val exec = execs.cancel(call.sandboxId(), call.execId())
            call.respond(exec.toInfo(execs.stdinOpen(exec.id)))
        }
        post("/stdin") {
            val bytes = call.receiveChannel().readBuffer(MAX_STDIN_BYTES + 1L).readByteArray()
            if (bytes.size > MAX_STDIN_BYTES) throw RegolithError.TooLarge("One stdin write is limited to $MAX_STDIN_BYTES bytes")
            // a connection that broke ends its body early, and half an answer is not what the command was sent.
            call.request.contentLength()?.let { declared -> requireValid(bytes.size >= declared) { "The body ended after ${bytes.size} of $declared bytes" } }
            val close = call.request.queryParameters["close"] == "true"
            execs.writeStdin(call.sandboxId(), call.execId(), bytes, close)
            call.respond(HttpStatusCode.NoContent)
        }

        route("/output") {
            // the same resource as a live event stream, for browsers and clients without an sdk. only an
            // explicit text/event-stream selects it: a client sending */* keeps getting json pages.
            createChild(EventStreamRequested).apply {
                // a stream that cannot start is refused here, while the answer can still be a problem
                // document: once sse has sent its headers an error only ends the stream, and a client
                // reads an empty one as a command that printed nothing.
                install(BeforeStream) {
                    check = { call -> execs.read(call.sandboxId(), call.execId(), call.streamFrom(), maxBytes = 1, wait = Duration.ZERO) }
                }
                sse {
                    val sandbox = call.sandboxId()
                    val id = call.execId()
                    var from = call.streamFrom()
                    while (true) {
                        val slice = execs.read(sandbox, id, from, PAGE_BYTES, MAX_WAIT)
                        for (frame in slice.frames) {
                            val wire = frame.toWire()
                            send(ServerSentEvent(RegolithJson.strict.encodeToString(OutputFrame.serializer(), wire), wire.kind.name.lowercase(), frame.end.toString()))
                        }
                        val offset = slice.nextOffset
                        from = ReadFrom.Offset(offset)
                        if (slice.complete) {
                            val info = slice.exec.toInfo(stdinOpen = false)
                            send(ServerSentEvent(RegolithJson.strict.encodeToString(ExecInfo.serializer(), info), "end", offset.toString()))
                            break
                        }
                        if (slice.frames.isEmpty()) send(ServerSentEvent(comments = "waiting"))
                    }
                }
            }
            get {
                val from = call.readFrom(call.longParameter("offset"))
                val maxBytes = call.maxBytesParameter()?.coerceAtMost(PAGE_BYTES.toLong())?.toInt() ?: PAGE_BYTES
                val slice = execs.read(call.sandboxId(), call.execId(), from, maxBytes, call.waitParameter())
                call.respond(slice.toPage(execs.stdinOpen(slice.exec.id)))
            }
        }
    }
}

internal fun Route.fileRoutes(services: Services) = route("/sandboxes/{id}/files") {
    val files = services.files

    fun ApplicationCall.pathParameter(): String =
        request.queryParameters["path"] ?: throw RegolithError.Invalid("The path query parameter is required")

    get("/content") {
        val sandbox = call.sandboxId()
        val path = call.pathParameter()
        val offset = call.longParameter("offset")
        val length = call.longParameter("length")
        val range = if (offset == null && length == null) null else ByteRange(offset ?: 0, length)
        val limit = files.openForRead(sandbox, path, call.maxBytesParameter(), range)
        call.respondOutputStream(ContentType.Application.OctetStream, HttpStatusCode.OK) { files.read(sandbox, path, this, limit, range) }
    }
    put("/content") {
        val entry = files.write(call.sandboxId(), call.pathParameter(), call.receiveStream(), call.request.contentLength())
        call.respond(entry.toWire())
    }
    get("/archive") {
        val sandbox = call.sandboxId()
        val path = call.pathParameter()
        files.openArchive(sandbox, path)
        call.respondOutputStream(TAR, HttpStatusCode.OK) { files.readArchive(sandbox, path, this) }
    }
    put("/archive") {
        files.writeArchive(call.sandboxId(), call.pathParameter(), call.receiveStream(), call.request.contentLength())
        call.respond(HttpStatusCode.NoContent)
    }
    get("/entries") {
        val path = call.pathParameter()
        val listing = files.list(call.sandboxId(), path)
        call.respond(DirectoryListing(path, listing.entries.map { it.toWire() }, listing.truncated))
    }
    get("/stat") {
        call.respond(files.stat(call.sandboxId(), call.pathParameter()).toWire())
    }
    get("/usage") {
        call.respond(files.homeUsage(call.sandboxId()).toWire())
    }
    delete {
        files.delete(call.sandboxId(), call.pathParameter(), recursive = call.request.queryParameters["recursive"] == "true")
        call.respond(HttpStatusCode.NoContent)
    }
}

private fun OutputSlice.toPage(stdinOpen: Boolean) =
    OutputPage(frames.map { it.toWire() }, nextOffset, complete, exec.toInfo(stdinOpen))

/** A whole-number query parameter, or null when the caller gave none. */
private fun ApplicationCall.longParameter(name: String): Long? =
    request.queryParameters[name]?.let { it.toLongOrNull() ?: throw RegolithError.Invalid("$name must be a whole number") }

/**
 * Where a stream starts: after `Last-Event-ID` when it resumes — a browser reconnects with the same URL, so
 * that header wins over `tailBytes` — else at `offset` or `tailBytes` from the end.
 */
private fun ApplicationCall.streamFrom(): ReadFrom {
    val resumed = request.headers["Last-Event-ID"]?.let { it.toLongOrNull() ?: throw RegolithError.Invalid("Last-Event-ID must be a whole number") }

    return resumed?.let(ReadFrom::Offset) ?: readFrom(longParameter("offset"))
}

private fun ApplicationCall.readFrom(offset: Long?): ReadFrom {
    val tail = longParameter("tailBytes")
    requireValid(offset == null || tail == null) { "Give offset or tailBytes, not both" }

    return tail?.let(ReadFrom::Tail) ?: ReadFrom.Offset(offset ?: 0)
}

private class BeforeStreamConfig {
    var check: suspend (ApplicationCall) -> Unit = {}
}

private val BeforeStream = createRouteScopedPlugin("BeforeStream", ::BeforeStreamConfig) {
    val check = pluginConfig.check
    // one already answered was refused for its token, and nothing is looked up for it.
    onCall { call -> if (!call.isHandled) check(call) }
}

private object EventStreamRequested : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation {
        val accept = context.call.request.headers.getAll(HttpHeaders.Accept).orEmpty()

        return if (accept.any { ContentType.Text.EventStream.toString() in it }) RouteSelectorEvaluation.Constant else RouteSelectorEvaluation.Failed
    }

    override fun toString(): String = "(accept text/event-stream)"
}

private val TAR = ContentType("application", "x-tar")
private const val DEFAULT_PAGE = 100
private const val PAGE_BYTES = 256 * 1024
private const val MAX_STDIN_BYTES = 1024 * 1024
