package io.reified.regolith.pages

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.protocol.RegolithJson
import io.reified.regolith.protocol.pages.ReleaseFile
import io.reified.regolith.protocol.pages.ReleaseStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException

import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * Releases on disk, addressed by content:
 *
 * ```
 * blobs/<first two hex>/<sha-256>
 * sites/<site>/releases/<release>.json
 * sites/<site>/current
 * ```
 *
 * A release is immutable, so publishing the same file twice stores one blob and a rollback is a
 * pointer away. Activation writes `current` through a temporary file and an atomic rename: a visitor
 * sees the old release or the new one, never a mixture. Every file is synced before it takes its name, so
 * a power cut leaves no name on bytes that were not written. Nothing here ever maps a request path onto a
 * filesystem path — serving looks a manifest key up and reads the blob it names.
 */
class ReleaseStore(private val root: Path, private val limits: PagesConfig.Limits, private val clock: Clock = Clock.System) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val blobs = Mutex()

    // held while a site is counted and made live, so first activations side by side cannot pass the limit.
    private val capacity = Mutex()
    private val active = ReleaseCache(Runtime.getRuntime().maxMemory() / CACHE_SHARE)

    /** Records the files a release will serve and reports the blobs the server does not have yet. */
    suspend fun startRelease(site: SiteName, files: List<ReleaseFile>): ReleaseStarted = withSite(site) {
        requireValid(files.isNotEmpty()) { "A release holds at least one file" }
        requireValid(files.size <= limits.maxFiles) { "A site holds at most ${limits.maxFiles} files, asked for ${files.size}" }
        val entries = files.map { file ->
            requireValid(file.size >= 0) { "A file size is not negative" }
            if (file.size > limits.maxFileBytes) throw PagesError.TooLarge("`${file.path}` is larger than ${limits.maxFileBytes / MIB} MB")
            val path = SitePaths.clean(file.path)
            FileEntry(path, hash(file.hash), file.size, ContentTypes.of(path))
        }
        requireValid(entries.map { it.path }.toSet().size == entries.size) { "Two files of a release name the same path" }
        val total = entries.sumOf { it.size }
        if (total > limits.maxSiteBytes) throw PagesError.TooLarge("A site holds at most ${limits.maxSiteBytes / MIB} MB, asked for ${total / MIB} MB")

        if (loadCurrent(site) == null) requireRoom(site)
        val release = Release(ReleaseId.random().value, site.value, Manifest(entries), clock.now())
        // the manifest is written and the blobs looked up under the lock a sweep holds throughout: a blob
        // reported present is then named by a manifest the next sweep reads, so it is never swept from under it.
        blobs.withLock {
            io {
                releasesDir(site).createDirectories()
                write(releaseFile(site, release.id), Release.serializer(), release)
            }
            ReleaseStarted(release.id, io { missing(entries) })
        }
    }

    // by size too: a blob a full disk or an older version cut short is asked for again rather than served.
    private fun missing(files: List<FileEntry>): List<String> =
        files.distinctBy { it.hash }.filterNot { file -> blobPath(file.hash).let { it.exists() && Files.size(it) == file.size } }.map { it.hash }

    // without the site itself, whose damaged pointer still counts as one.
    private suspend fun requireRoom(site: SiteName) {
        val live = io { sitesOnDisk().count { it != site && currentFile(it).exists() } }
        if (live >= limits.maxSites) throw PagesError.Conflict("This server holds its limit of ${limits.maxSites} sites")
    }

    /**
     * Stores one blob, verifying its hash while it is written and refusing anything past the file cap.
     * The bytes are hashed as they arrive, so a caller cannot have a file stored under another's name. One
     * already stored is written again: it is sent only when what is there was found wanting.
     */
    suspend fun putBlob(hash: String, input: InputStream) {
        val target = blobPath(hash(hash))
        val temporary = io {
            target.parent.createDirectories()
            createTempFile(target.parent, INCOMING, ".part")
        }

        try {
            io { receive(hash, input, temporary) }
            // in place under the sweep's lock, so a sweep never reads the manifests before this blob arrives
            // and deletes it after.
            blobs.withLock { io { settle(temporary, target) } }
        } finally {
            io { temporary.deleteIfExists() }
        }
    }

    private fun receive(hash: String, input: InputStream, temporary: Path) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L

        Files.newOutputStream(temporary).use { out ->
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                size += read
                if (size > limits.maxFileBytes) throw PagesError.TooLarge("A file is at most ${limits.maxFileBytes / MIB} MB")
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
        }
        val written = digest.digest().toHexString()
        if (written != hash) throw PagesError.Invalid("The uploaded bytes hash to $written, not $hash")
    }

    /** Makes a release the one visitors see. Every blob must be stored first, or nothing changes. */
    suspend fun activate(site: SiteName, id: ReleaseId): Release = withSite(site) {
        val release = io { readRelease(site, id) } ?: throw PagesError.NotFound("No release $id for `$site`")
        val missing = io { missing(release.manifest.files) }
        if (missing.isNotEmpty()) throw PagesError.Conflict("${missing.size} of the release's files were never uploaded, or not at the size it names")
        val stored = io { release.manifest.files.sumOf { Files.size(blobPath(it.hash)) } }
        if (stored > limits.maxSiteBytes) throw PagesError.TooLarge("A site holds at most ${limits.maxSiteBytes / MIB} MB, the release is ${stored / MIB} MB")

        // stamped on every activation, so a rollback counts as the newest release the site had.
        val activated = release.copy(activatedAt = clock.now())
        capacity.withLock {
            if (loadCurrent(site) == null) requireRoom(site)
            // what is served from memory changes with the pointer, whatever becomes of the caller in between.
            withContext(NonCancellable) {
                io {
                    write(releaseFile(site, release.id), Release.serializer(), activated)
                    writeText(currentFile(site), release.id)
                }
                active[site.value] = activated
            }
        }
        log.info { "Release published: site=[$site] release=[${release.id}] files=[${release.manifest.files.size}] bytes=[$stored]" }
        tidying("after a publish") { prune(site, activated) }
        activated
    }

    // what visitors see has changed by now, and the caller is told so: cleaning up behind it is not its concern.
    private suspend fun tidying(what: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Cleaning up $what failed; the next publish tries again" }
        }
    }

    /** The release visitors are served, or null when the site was never published or was taken down. */
    suspend fun currentRelease(site: SiteName): Release? {
        active[site.value]?.let { return it }

        // anyone may ask for any name, so a site that was never published costs no lock: the map of locks
        // would otherwise grow with every name a visitor makes up.
        if (!io { currentFile(site).exists() }) return null

        // filled under the site's lock: one read beside a takedown could put back the site it just removed.
        return withSite(site) { loadCurrent(site) }
    }

    /** [currentRelease] for a caller that holds the site's lock already. */
    private suspend fun loadCurrent(site: SiteName): Release? {
        active[site.value]?.let { return it }
        val release = io {
            try {
                currentFile(site).takeIf { it.exists() }?.let { readRelease(site, ReleaseId.parse(it.readText().trim())) }
            } catch (e: PagesError.Invalid) {
                unreadable(site, e)
            } catch (e: SerializationException) {
                unreadable(site, e)
            }
        } ?: return null
        active[site.value] = release

        return release
    }

    // one damaged file is that site's loss, which its next publish makes good, and no other site's.
    private fun unreadable(site: SiteName, cause: Exception): Release? {
        log.error { "The release a site serves cannot be read, so it serves none: site=[$site] ${cause.message}" }

        return null
    }

    /**
     * Takes a site down and forgets every release of it; the blobs go with the next sweep. The pointer goes
     * first, and the site is down with it: a failure there is the caller's to hear of, one after it only
     * leaves releases for a later sweep.
     */
    suspend fun delete(site: SiteName): Boolean = withSite(site) {
        val dir = siteDir(site)
        if (!io { dir.exists() }) return@withSite false
        withContext(NonCancellable) {
            io { if (currentFile(site).deleteIfExists()) syncName(dir) }
            active.remove(site.value)
        }
        log.info { "Site taken down: site=[$site]" }
        tidying("after a takedown") {
            io { check(dir.toFile().deleteRecursively()) { "Releases of $site could not all be deleted" } }
            collect(held = site)
        }
        true
    }

    /** Every site that has something published. */
    suspend fun sites(): List<Pair<SiteName, Release>> = io { sitesOnDisk() }.mapNotNull { name ->
        currentRelease(name)?.let { name to it }
    }

    fun blobPath(hash: String): Path = root.resolve("blobs").resolve(hash.take(2)).resolve(hash)

    private fun sitesOnDisk(): List<SiteName> {
        val dir = root.resolve("sites")
        if (!dir.exists()) return emptyList()

        return dir.listDirectoryEntries().filter { it.isDirectory() }
            .mapNotNull { runCatching { SiteName.parse(it.name) }.getOrNull() }
            .sortedBy { it.value }
    }

    /**
     * Keeps the active release and the newest ones that were ever live, then sweeps abandoned releases and
     * unused blobs. Uploads still in progress are not counted and not touched: they are another publish's.
     */
    private suspend fun prune(site: SiteName, keep: Release) {
        io {
            // the dates alone are kept of each: a manifest can be large, and there are as many as were published.
            val live = entries(releasesDir(site), "*.json")
                .mapNotNull { file -> readOrDrop(file, keep)?.activatedAt?.let { file to it } }
                .sortedByDescending { it.second }
            for ((file, _) in live.drop(limits.releasesKept)) {
                if (file != releaseFile(site, keep.id)) file.deleteIfExists()
            }
        }
        collect(held = site)
    }

    // a damaged release of the site just published is history nothing can go back to, and would keep every
    // blob there is from the sweep.
    private fun readOrDrop(file: Path, keep: Release): Release? = try {
        read(file, Release.serializer())
    } catch (e: SerializationException) {
        log.warn { "A damaged release is dropped with the publish after it: file=[$file] ${e.message}" }
        if (file.name != "${keep.id}.json") file.deleteIfExists()
        null
    }

    /**
     * Drops releases that were started and never activated, across every site, then deletes blobs no
     * release names any more. A manifest that cannot be read names blobs nobody knows, so then no blob goes.
     *
     * An abandoned release is one older than [STALE_RELEASE] that was never made live, or whose site was taken
     * down; a release that was once live is otherwise the history a rollback picks from, and only [prune]
     * retires it. A site left with none goes too. Every
     * site is looked at, not only the one that was just published, because a site whose publisher gave
     * up is exactly the one that will not be published again. A site whose lock another call holds is
     * skipped: its releases are being changed there, and the next sweep gets it. [held] is the site the
     * caller has locked itself, and it is swept like a free one.
     *
     * An upload a killed process left half written is swept once it is as old as an abandoned release;
     * one still arriving is never that old.
     */
    private suspend fun collect(held: SiteName) = blobs.withLock {
        val cutoff = clock.now() - STALE_RELEASE
        io {
            val referenced = HashIndex()
            var unread = 0
            for (site in entries(root.resolve("sites")).filterNot { it.isRegularFile() }) {
                val lock = locks.computeIfAbsent(site.name) { Mutex() }
                val own = site.name == held.value
                val locked = !own && lock.tryLock()
                val sweeping = own || locked
                try {
                    val current = currentOf(site)
                    var left = 0
                    for (file in entries(site.resolve("releases"), "*.json")) {
                        left++
                        val release = try {
                            read(file, Release.serializer())
                        } catch (e: NoSuchFileException) {
                            // a site this sweep has no lock on is being taken down.
                            continue
                        } catch (e: Exception) {
                            log.error { "A release cannot be read, so no blob is deleted: file=[$file] ${e.message}" }
                            unread++
                            continue
                        }
                        val abandoned = (release.activatedAt == null || current == null) && release.id != current && release.createdAt < cutoff
                        if (sweeping && abandoned) {
                            file.deleteIfExists()
                            left--
                            continue
                        }
                        release.manifest.files.forEach { referenced += it.hash }
                    }
                    if (sweeping && current == null && left == 0) site.toFile().deleteRecursively()
                } finally {
                    if (locked) lock.unlock()
                }
            }
            val blobRoot = root.resolve("blobs")
            if (!blobRoot.exists() || unread > 0) return@io
            referenced.seal()
            var removed = 0
            for (bucket in blobRoot.listDirectoryEntries().filter { it.isDirectory() }) {
                for (blob in bucket.listDirectoryEntries()) {
                    val unused = if (blob.name.startsWith(INCOMING)) {
                        blob.getLastModifiedTime().toInstant().toKotlinInstant() < cutoff
                    } else {
                        HASH.matches(blob.name) && blob.name !in referenced
                    }
                    if (unused) {
                        blob.deleteIfExists()
                        removed++
                    }
                }
            }
            if (removed > 0) log.info { "Unused blobs removed: count=[$removed]" }
        }
    }

    /**
     * What [dir] holds, or nothing when it is not there. Anything else that keeps it from being listed is an
     * error: asking first whether it exists would take a disk that cannot answer for a directory with nothing in
     * it, and what it names for unused.
     */
    private fun entries(dir: Path, glob: String = "*"): List<Path> = try {
        dir.listDirectoryEntries(glob)
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    private fun currentOf(site: Path): String? = try {
        site.resolve("current").readText().trim()
    } catch (_: NoSuchFileException) {
        null
    }

    private fun siteDir(site: SiteName): Path = root.resolve("sites").resolve(site.value)

    private fun releasesDir(site: SiteName): Path = siteDir(site).resolve("releases")

    private fun releaseFile(site: SiteName, id: String): Path = releasesDir(site).resolve("$id.json")

    private fun currentFile(site: SiteName): Path = siteDir(site).resolve("current")

    private fun readRelease(site: SiteName, id: ReleaseId): Release? =
        releaseFile(site, id.value).takeIf { it.exists() }?.let { read(it, Release.serializer()) }

    private fun <T> read(file: Path, serializer: kotlinx.serialization.KSerializer<T>): T =
        RegolithJson.lenient.decodeFromString(serializer, file.readText())

    private fun <T> write(file: Path, serializer: kotlinx.serialization.KSerializer<T>, value: T) =
        writeText(file, RegolithJson.strict.encodeToString(serializer, value))

    private fun writeText(file: Path, text: String) {
        file.parent.createDirectories()
        val temporary = file.resolveSibling("${file.name}.tmp")
        temporary.writeText(text)
        settle(temporary, file)
    }

    /** Gives [temporary] its final name once its bytes are on the disk, and has the name there too. */
    private fun settle(temporary: Path, file: Path) {
        sync(temporary)
        temporary.moveTo(file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncName(file.parent)
    }

    // the name is there for anyone who looks by now; a failure only means a power cut could take it back.
    private fun syncName(dir: Path) {
        try {
            sync(dir)
        } catch (e: IOException) {
            log.warn { "A directory could not be synced after a change in it: dir=[$dir] ${e.message}" }
        }
    }

    private fun sync(path: Path) = FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }

    private fun hash(raw: String): String {
        requireValid(HASH.matches(raw)) { "A file hash is 64 hexadecimal characters" }

        return raw
    }

    private suspend fun <T> withSite(site: SiteName, action: suspend () -> T): T =
        locks.computeIfAbsent(site.value) { Mutex() }.withLock { action() }

    private suspend fun <T> io(action: () -> T): T = withContext(Dispatchers.IO) { action() }

    private companion object {
        val log = KotlinLogging.logger {}
        val HASH = Regex("[0-9a-f]{64}")
        val STALE_RELEASE = 6.hours
        const val INCOMING = "incoming-"

        /** What part of the heap the releases being served may take: one in this many. */
        const val CACHE_SHARE = 8
        const val CHUNK = 64 * 1024
        const val MIB = 1024L * 1024L
    }
}
