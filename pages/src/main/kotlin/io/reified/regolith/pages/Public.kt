package io.reified.regolith.pages

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.host
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files

private val log = KotlinLogging.logger {}

/**
 * What visitors reach. It reads, and that is all it does: there is no route that changes anything, no
 * cookie is ever set, and a request that names no published site gets the same short answer as one
 * that names a file no release holds.
 */
fun Application.publicSites(config: PagesConfig, store: ReleaseStore) {
    install(AutoHeadResponse)
    install(PartialContent)
    install(StatusPages) {
        // an address that is not valid escaping, which the router refuses before any route: it names nothing,
        // and anyone can send one, so it costs the log nothing.
        exception<BadRequestException> { call, _ ->
            call.absent(config, "Not found.")
        }
        exception<Throwable> { call, cause ->
            log.error(cause) { "Serving failed: host=[${call.request.host()}] path=[${call.request.path()}]" }
            call.harden(config)
            call.respondText("This page is unavailable.", ContentType.Text.Plain, HttpStatusCode.InternalServerError)
        }
    }

    routing {
        get("{...}") {
            val site = call.site(config)
            val release = site?.let { store.currentRelease(it) }
            if (release == null) {
                call.absent(config, "There is no site at this address.")
                return@get
            }
            call.serve(config, store, release)
        }
    }
}

/** The site a request is for: the label in front of the server's domain, and nothing else. */
private fun ApplicationCall.site(config: PagesConfig): SiteName? {
    val host = request.host().substringBefore(':').lowercase()
    val label = host.removeSuffix(".${config.domain}").takeIf { it != host } ?: return null

    return runCatching { config.siteName(label) }.getOrNull()
}

private suspend fun ApplicationCall.serve(config: PagesConfig, store: ReleaseStore, release: Release) {
    val wanted = SitePaths.requested(decodedPath() ?: return notFound(config, store, release))
    val entry = release.manifest.find(wanted)
        ?: release.manifest.find(SitePaths.directoryIndex(wanted))
        ?: return notFound(config, store, release)

    val tag = "\"${entry.hash}\""
    harden(config)
    response.header(HttpHeaders.ETag, tag)
    response.header(HttpHeaders.CacheControl, "public, max-age=$CACHE_SECONDS")

    if (request.headers[HttpHeaders.IfNoneMatch]?.split(',')?.any { it.trim().removePrefix("W/") == tag } == true) {
        return respond(HttpStatusCode.NotModified)
    }

    respond(LocalFileContent(store.blobPath(entry.hash).toFile(), ContentType.parse(entry.contentType)))
}

/**
 * The request path as a manifest spells it: a browser escapes a space or a letter outside ASCII, a
 * manifest never does. A path that is not valid escaping names nothing. Decoding can only change which
 * key is looked up, never reach past the manifest.
 */
private fun ApplicationCall.decodedPath(): String? = try {
    request.path().decodeURLPart()
} catch (_: URLDecodeException) {
    null
}

private suspend fun ApplicationCall.absent(config: PagesConfig, text: String) {
    harden(config)
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(text, ContentType.Text.Plain, HttpStatusCode.NotFound)
}

/** A site's own `404.html` when it has one, so a published app can answer for its unknown paths. */
private suspend fun ApplicationCall.notFound(config: PagesConfig, store: ReleaseStore, release: Release) {
    val page = release.manifest.find(SitePaths.NOT_FOUND_PAGE) ?: return absent(config, "Not found.")
    harden(config)
    response.header(HttpHeaders.CacheControl, "no-store")
    // as a stream and not as a file, of which a request for a range would get a part, and a 206 with it.
    respondOutputStream(ContentType.parse(page.contentType), HttpStatusCode.NotFound, page.size) {
        Files.copy(store.blobPath(page.hash), this)
    }
}

/**
 * Headers every answer carries. A published site is somebody else's code: it may not be framed, its
 * forms may not post to another origin, and its content type is taken at its word by no browser.
 */
private fun ApplicationCall.harden(config: PagesConfig) {
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("Content-Security-Policy", config.csp)
}

private const val CACHE_SECONDS = 60
