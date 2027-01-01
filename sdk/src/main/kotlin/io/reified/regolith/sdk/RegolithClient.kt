package io.reified.regolith.sdk

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import io.reified.regolith.protocol.ErrorBody
import io.reified.regolith.protocol.HealthInfo
import io.reified.regolith.protocol.Ids
import io.reified.regolith.protocol.RegolithJson
import io.reified.regolith.protocol.CreateSandboxRequest
import io.reified.regolith.protocol.SandboxInfo
import io.reified.regolith.protocol.SandboxPage
import io.reified.regolith.protocol.ServerInfo
import kotlinx.coroutines.delay
import kotlinx.serialization.KSerializer
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client for one Regolith server.
 *
 * Pass an [httpClient] to share connections or to test against an in-process server; the client
 * never relies on its plugins, and closing this client leaves a passed one open. Redirects are
 * never followed, so the bearer token cannot be relayed to another origin.
 *
 * Every operation fails in one of two ways: [RegolithException] when the server answered with a
 * refusal, or with something that is no answer of a Regolith server, and [RegolithConnectionException]
 * when no whole answer came, whichever engine [httpClient] runs.
 */
public class RegolithClient(
    baseUrl: String,
    private val token: String,
    httpClient: HttpClient? = null,
) : AutoCloseable {

    private val base = baseUrl.trimEnd('/')
    private val root = httpClient ?: HttpClient(CIO)
    private val ownsRoot = httpClient == null
    private val http = root.config {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout)
    }

    // two callers racing for the first read both fetch, which costs a request and settles on the same answer.
    @Volatile
    private var known: ServerInfo? = null

    init {
        require(token.isNotBlank()) { "A Regolith API token is required" }
    }

    /**
     * A handle to the sandbox [id]; nothing is sent until one of its operations is called. The id is
     * the server's, from a previous answer — an alias is not one, and neither is anything else that
     * would end up in a request path unchecked.
     */
    public fun sandbox(id: String): Sandbox {
        require(Ids.isId(id)) { "`$id` is not a sandbox id: ids are ${Ids.LENGTH} hex characters, and an alias is found with byAlias" }

        return Sandbox(this, id)
    }

    /**
     * The sandbox filed under [alias], created with [request] when the server has none yet. An alias is
     * the caller's own name for what the sandbox belongs to — a user, a project, a task — so this is
     * how a client finds its sandbox again without keeping a table of ids.
     */
    public suspend fun getOrCreate(alias: String, request: CreateSandboxRequest = CreateSandboxRequest()): Sandbox =
        create(request.copy(alias = alias))

    /**
     * Creates a sandbox and returns it; without an alias in [request], a caller keeps its [Sandbox.id].
     * With [CreateSandboxRequest.from], the call returns once the home has been copied from the snapshot.
     */
    public suspend fun create(request: CreateSandboxRequest = CreateSandboxRequest()): Sandbox {
        val timeout = if (request.from != null) COPY_TIMEOUT_MILLIS else DEFAULT_TIMEOUT_MILLIS
        val info = call(HttpMethod.Post, "/v1/sandboxes", SandboxInfo.serializer(), timeout) {
            with(this@RegolithClient) { jsonBody(CreateSandboxRequest.serializer(), request) }
        }

        return Sandbox(this, info.id)
    }

    /** The sandbox filed under [alias], or null when the server has none. */
    public suspend fun byAlias(alias: String): Sandbox? {
        val page = call(HttpMethod.Get, "/v1/sandboxes", SandboxPage.serializer()) { url.parameters.append("alias", alias) }

        return page.sandboxes.firstOrNull()?.let { Sandbox(this, it.id) }
    }

    /** Sandboxes carrying every label in [labels], one page at a time. */
    public suspend fun sandboxes(labels: Map<String, String> = emptyMap(), limit: Int? = null, cursor: String? = null): SandboxPage =
        call(HttpMethod.Get, "/v1/sandboxes", SandboxPage.serializer()) {
            labels.forEach { (key, value) -> url.parameters.append("label", "$key=$value") }
            limit?.let { url.parameters.append("limit", it.toString()) }
            cursor?.let { url.parameters.append("cursor", it) }
        }

    /**
     * Server version, defaults and limits, read once and kept: a running server does not change them,
     * and a client that trims what it asks for to a limit would otherwise fetch them before every call.
     * Call [refreshInfo] after a server has been upgraded under a long-lived client.
     */
    public suspend fun info(): ServerInfo = known ?: refreshInfo()

    /** Reads the server's answer again and replaces what [info] hands out. */
    public suspend fun refreshInfo(): ServerInfo =
        call(HttpMethod.Get, "/v1/info", ServerInfo.serializer()).also { known = it }

    /** Health, readable with a failing status too: a failing server answers 503 with the same body. */
    public suspend fun health(): HealthInfo = exchange {
        decoded(HealthInfo.serializer(), http.request("$base/v1/health") { method = HttpMethod.Get })
    }

    override fun close() {
        http.close()
        if (ownsRoot) root.close()
    }

    /**
     * One JSON call. A read, or a call the caller marks [idempotent], is sent again when no answer came,
     * a few times with a pause between: asking twice cannot do twice what asking once does.
     */
    internal suspend fun <T> call(
        method: HttpMethod,
        path: String,
        response: KSerializer<T>,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        idempotent: Boolean = method == HttpMethod.Get,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): T = retried(idempotent) {
        exchange {
            val result = answer(method, path, timeoutMillis) {
                accept(ContentType.Application.Json)
                configure()
            }
            decoded(response, result)
        }
    }

    /** The body of [response], or a [RegolithException] when it is not what this client was told to expect. */
    private suspend fun <T> decoded(serializer: KSerializer<T>, response: HttpResponse): T {
        val text = response.bodyAsText()

        return try {
            RegolithJson.lenient.decodeFromString(serializer, text)
        } catch (_: IllegalArgumentException) {
            throw RegolithException(
                response.status.value,
                "http_${response.status.value}",
                "Not an answer this client understands, from something in front of the server or a server of another version: ${text.take(MAX_ERROR_CHARS)}",
            )
        }
    }

    private suspend fun <T> retried(retry: Boolean, block: suspend () -> T): T {
        var attempt = 1

        while (true) {
            try {
                return block()
            } catch (e: RegolithConnectionException) {
                if (!retry || attempt >= ATTEMPTS) throw e
                delay(RETRY_PAUSE * attempt)
                attempt++
            }
        }
    }

    internal suspend fun send(
        method: HttpMethod,
        path: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = exchange { answer(method, path, timeoutMillis, configure) }

    /**
     * Like [send], but hands the response to [read] while its body is still arriving, so a body that is
     * large, or larger than its reader allows, is never held whole.
     */
    internal suspend fun <T> stream(
        method: HttpMethod,
        path: String,
        configure: HttpRequestBuilder.() -> Unit,
        read: suspend (HttpResponse) -> T,
    ): T = try {
        retried(method == HttpMethod.Get) {
            exchange {
                http.prepareRequest("$base$path") { authorized(method, DEFAULT_TIMEOUT_MILLIS, configure) }.execute { response ->
                    if (!response.status.isSuccess()) throw failure(response)
                    // once a body has begun, a break in it is the server ending it — a file past its bound, an
                    // archive that changed — and asking again would only fetch the same refusal again.
                    try {
                        read(response)
                    } catch (e: IOException) {
                        throw BodyBroken(e)
                    }
                }
            }
        }
    } catch (e: BodyBroken) {
        throw RegolithConnectionException("The answer broke off before its end: the server cut it short, as it does one past a size limit, or the connection was lost", checkNotNull(e.cause))
    }

    /** A body that broke off after its answer began; carried past the retry, which must not see it. */
    private class BodyBroken(cause: IOException) : RuntimeException(cause)

    private suspend fun answer(
        method: HttpMethod,
        path: String,
        timeoutMillis: Long,
        configure: HttpRequestBuilder.() -> Unit,
    ): HttpResponse {
        val response = http.request("$base$path") { authorized(method, timeoutMillis, configure) }
        if (!response.status.isSuccess()) throw failure(response)

        return response
    }

    /**
     * One exchange with the server. Every engine fails to connect, resolve or finish in time in its own
     * exception types, and names the address in them; a caller gets one type, and no address.
     */
    private inline fun <T> exchange(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw RegolithConnectionException(e)
    } catch (e: UnresolvedAddressException) {
        throw RegolithConnectionException(e)
    }

    private fun HttpRequestBuilder.authorized(method: HttpMethod, timeoutMillis: Long, configure: HttpRequestBuilder.() -> Unit) {
        this.method = method
        bearerAuth(token)
        // the wait between two packets too: an answer the server holds back is quiet for all of its wait, and
        // some engines give up on a quiet connection much sooner on their own.
        timeout {
            requestTimeoutMillis = timeoutMillis
            socketTimeoutMillis = timeoutMillis
        }
        // called through its name: a bare build() would resolve to the builder's own build method.
        configure()
    }

    internal fun <T> HttpRequestBuilder.jsonBody(serializer: KSerializer<T>, value: T) {
        setBody(TextContent(RegolithJson.lenient.encodeToString(serializer, value), ContentType.Application.Json))
    }

    private suspend fun failure(response: HttpResponse): RegolithException {
        val text = response.bodyAsText()
        val status = response.status
        // only the delay form: a server that names a date instead leaves the wait to the caller.
        val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.seconds
        val body = try {
            RegolithJson.lenient.decodeFromString(ErrorBody.serializer(), text)
        } catch (_: IllegalArgumentException) {
            null
        }

        return if (body != null) {
            RegolithException(status.value, body.code, body.detail, retryAfter)
        } else {
            RegolithException(status.value, "http_${status.value}", text.take(MAX_ERROR_CHARS).ifBlank { status.description }, retryAfter)
        }
    }

    internal companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 120_000L

        // a call that copies a home waits for the copy, which runs at the speed of the server's disk.
        const val COPY_TIMEOUT_MILLIS = 30 * 60_000L

        // a publish sends every new file of the site to the pages role before it answers.
        const val PUBLISH_TIMEOUT_MILLIS = 15 * 60_000L
        const val MAX_ERROR_CHARS = 500
        const val ATTEMPTS = 3
        val RETRY_PAUSE = 500.milliseconds
    }
}

/**
 * A request the server refused. [code] is one of the stable codes in
 * [io.reified.regolith.protocol.ErrorCodes], or `http_<status>` when the response came from
 * something other than Regolith, such as a proxy in front of it. [detail] explains this refusal to
 * people, and [retryAfter] is how long the server asked a client to wait before trying again, when it
 * asked.
 */
public class RegolithException(
    public val status: Int,
    public val code: String,
    public val detail: String,
    public val retryAfter: Duration? = null,
) : RuntimeException("$code: $detail")

/**
 * No whole answer came from the server: it could not be reached, it did not respond in time, or what it
 * was sending broke off. The message never names the server's address, so it can be shown as it is;
 * [cause] holds what the HTTP engine threw.
 */
public class RegolithConnectionException internal constructor(message: String, cause: Throwable) : IOException(message, cause) {
    public constructor(cause: Throwable) : this("No answer from the Regolith server: it could not be reached or did not respond in time", cause)
}
