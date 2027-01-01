package io.reified.regolith.server.publish

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import io.reified.regolith.protocol.ErrorBody
import io.reified.regolith.protocol.ErrorCodes
import io.reified.regolith.protocol.RegolithJson
import io.reified.regolith.protocol.pages.PagesLimits
import io.reified.regolith.protocol.pages.ReleaseFile
import io.reified.regolith.protocol.pages.ReleaseRequest
import io.reified.regolith.protocol.pages.ReleaseStarted
import io.reified.regolith.protocol.pages.SiteInfo
import io.reified.regolith.protocol.pages.SiteList
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.ports.PublishedSite
import io.reified.regolith.server.ports.SiteLimits
import io.reified.regolith.server.ports.SitePublisher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.MessageDigest
import kotlin.io.path.isRegularFile
import kotlin.io.path.relativeTo
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The pages role, reached over HTTP. It is the one place that knows that API.
 *
 * A release is uploaded by content: the manifest goes first, the server answers with the blobs it does
 * not already hold, and only those are sent. Republishing a site that changed one page therefore costs
 * one file, and the release becomes visible only when it is activated.
 */
class PagesPublisher(
    baseUrl: String,
    private val token: String,
    private val client: HttpClient = HttpClient(CIO),
) : SitePublisher, AutoCloseable {

    private val http = client.config {
        followRedirects = false
        expectSuccess = false
        // the engine's own default is a few seconds for a whole request, a large file's upload included.
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT.inWholeMilliseconds
            requestTimeoutMillis = CALL_TIMEOUT.inWholeMilliseconds
            socketTimeoutMillis = CALL_TIMEOUT.inWholeMilliseconds
        }
    }

    private val base = baseUrl.trimEnd('/')

    @Volatile
    private var known: SiteLimits? = null

    override suspend fun limits(): SiteLimits {
        known?.let { return it }
        val limits = call(HttpMethod.Get, "/v1/limits", PagesLimits.serializer())

        return SiteLimits(limits.maxFiles, limits.maxFileBytes, limits.maxSiteBytes).also { known = it }
    }

    override suspend fun publish(site: String, snapshot: Path): PublishedSite {
        val files = withContext(Dispatchers.IO) {
            Files.walk(snapshot).use { paths ->
                paths.filter { it.isRegularFile() }.toList().map { file ->
                    ReleaseFile(file.relativeTo(snapshot).joinToString("/"), sha256(file), Files.size(file))
                }
            }
        }
        if (files.isEmpty()) throw RegolithError.Invalid("There is nothing to publish: the snapshot holds no files")

        val started = call(HttpMethod.Post, "/v1/sites/$site/releases", ReleaseStarted.serializer()) {
            contentType(ContentType.Application.Json)
            setBody(RegolithJson.strict.encodeToString(ReleaseRequest.serializer(), ReleaseRequest(files)))
        }
        val wanted = started.missing.toSet()

        for (file in files.distinctBy { it.hash }.filter { it.hash in wanted }) {
            send(HttpMethod.Put, "/v1/blobs/${file.hash}") {
                timeout { requestTimeoutMillis = uploadTimeout(file.size).inWholeMilliseconds }
                setBody(FileBody(snapshot.resolve(file.path), file.size))
            }
        }

        return call(HttpMethod.Post, "/v1/sites/$site/releases/${started.release}/activate", SiteInfo.serializer()).toDomain()
    }

    override suspend fun published(site: String): PublishedSite? = try {
        call(HttpMethod.Get, "/v1/sites/$site", SiteInfo.serializer()).toDomain()
    } catch (e: RegolithError.NotFound) {
        null
    }

    override suspend fun sites(): List<PublishedSite> =
        call(HttpMethod.Get, "/v1/sites", SiteList.serializer()).sites.map { it.toDomain() }

    override suspend fun unpublish(site: String) {
        send(HttpMethod.Delete, "/v1/sites/$site")
    }

    override fun close() {
        http.close()
        client.close()
    }

    private suspend fun <T> call(method: HttpMethod, path: String, serializer: KSerializer<T>, block: HttpRequestBuilder.() -> Unit = {}): T =
        RegolithJson.lenient.decodeFromString(serializer, send(method, path, block).bodyAsText())

    private suspend fun send(method: HttpMethod, path: String, block: HttpRequestBuilder.() -> Unit = {}): HttpResponse {
        val response = perform(method, path, block)
        if (response.status.isSuccess()) return response
        throw failure(response)
    }

    private suspend fun perform(method: HttpMethod, path: String, block: HttpRequestBuilder.() -> Unit): HttpResponse = try {
        http.request("$base$path") {
            this.method = method
            bearerAuth(token)
            block()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        unreachable(path, e, "The pages role does not answer")
    } catch (e: UnresolvedAddressException) {
        unreachable(path, e, "The pages role does not answer: its host name does not resolve")
    } catch (e: GeneralSecurityException) {
        // the client reports an untrusted or mismatched certificate as a security exception, not an io one.
        unreachable(path, e, "The pages role's certificate is not trusted")
    }

    // the client's own words name the address, which is the operator's to know and goes to the log.
    private fun unreachable(path: String, cause: Exception, detail: String): Nothing {
        log.warn { "The pages role could not be reached: path=[$path] ${cause.message ?: cause::class.simpleName}" }
        throw RegolithError.Unavailable(detail)
    }

    private fun uploadTimeout(bytes: Long): Duration = CALL_TIMEOUT + (bytes / SLOWEST_BYTES_PER_SECOND).seconds

    /** A file sent from the disk as it is read, never held whole. */
    private class FileBody(private val file: Path, override val contentLength: Long) : OutgoingContent.ReadChannelContent() {
        override val contentType = ContentType.Application.OctetStream

        override fun readFrom(): ByteReadChannel = Files.newInputStream(file).toByteReadChannel()
    }

    /** Its problems are this project's problems, so a caller sees the reason rather than a status code. */
    private suspend fun failure(response: HttpResponse): RegolithError {
        val text = response.bodyAsText()
        val body = try {
            RegolithJson.lenient.decodeFromString(ErrorBody.serializer(), text)
        } catch (_: SerializationException) {
            null
        }
        val detail = body?.detail ?: "The pages role answered ${response.status.value}"

        return when (body?.code) {
            ErrorCodes.NOT_FOUND -> RegolithError.NotFound(detail)
            ErrorCodes.INVALID_REQUEST -> RegolithError.Invalid(detail)
            ErrorCodes.PAYLOAD_TOO_LARGE -> RegolithError.TooLarge(detail)
            ErrorCodes.CONFLICT -> RegolithError.Conflict(detail)
            ErrorCodes.UNAUTHORIZED -> RegolithError.Unavailable("The pages role refused this server's token")
            else -> RegolithError.Unavailable(detail)
        }
    }

    private fun SiteInfo.toDomain() = PublishedSite(name, url, release, files, bytes, publishedAt, hasIndex)

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }

        return digest.digest().toHexString()
    }

    private companion object {
        val log = KotlinLogging.logger {}
        const val CHUNK = 64 * 1024
        val CONNECT_TIMEOUT = 10.seconds

        // an activation sweeps the whole store behind it.
        val CALL_TIMEOUT = 2.minutes

        // a link slower than this is as good as none: the largest file the role takes by default is 25 MB.
        const val SLOWEST_BYTES_PER_SECOND = 64 * 1024L
    }
}
