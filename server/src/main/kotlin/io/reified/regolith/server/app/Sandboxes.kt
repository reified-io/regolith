package io.reified.regolith.server.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.config.ServerConfig
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.domain.ImagePolicy
import io.reified.regolith.server.domain.Lifecycle
import io.reified.regolith.server.domain.Metadata
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Resources
import io.reified.regolith.server.domain.Alias
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.Site
import io.reified.regolith.server.domain.SiteLabel
import io.reified.regolith.server.domain.Snapshot
import io.reified.regolith.server.domain.SnapshotId
import io.reified.regolith.server.domain.SnapshotNote
import io.reified.regolith.server.domain.requireValid
import io.reified.regolith.server.ports.HomeStore
import io.reified.regolith.server.ports.SitePublisher
import io.reified.regolith.server.ports.StateStore
import io.reified.regolith.server.ports.UnfinishedCopy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What a caller asks for when creating a sandbox; `null` takes the server default. */
data class SandboxRequest(
    val imagePolicy: ImagePolicy? = null,
    val cpus: Double? = null,
    val memoryMb: Int? = null,
    val homeMb: Int? = null,
    val network: NetworkPolicy? = null,
    val lifecycle: LifecycleRequest = LifecycleRequest(),
    val env: Map<String, String> = emptyMap(),
    val labels: Map<String, String> = emptyMap(),
    val from: SnapshotRef? = null,
)

/** A snapshot of one sandbox, which a new sandbox's home can start as a copy of. */
data class SnapshotRef(val sandbox: SandboxId, val snapshot: SnapshotId)

data class LifecycleRequest(val idleStop: Duration? = null, val maxSession: Duration? = null, val retain: Duration? = null)

/** New resources for an existing sandbox; `null` keeps what it has. */
data class ResourcesRequest(val cpus: Double? = null, val memoryMb: Int? = null, val homeMb: Int? = null)

/** A change to an existing sandbox; only non-null fields apply. */
data class SandboxPatch(
    val alias: Alias? = null,
    val imagePolicy: ImagePolicy? = null,
    val network: NetworkPolicy? = null,
    val lifecycle: LifecycleRequest? = null,
    val env: Map<String, String>? = null,
    val labels: Map<String, String>? = null,
    val resources: ResourcesRequest? = null,
)

/**
 * The registry of sandboxes, and the owner of each one.
 *
 * Every sandbox has one lock, and everything that reads its record and then acts on it does both under
 * that lock: a session starts from the record as it is now, never from a copy taken before a change, and
 * a sandbox being deleted admits no new work. Long work — a command, a file transfer, a publish upload —
 * holds a lease on the session instead of the lock, so it never keeps the sandbox from being stopped.
 *
 * Locks are taken in one order: an alias, then a sandbox. A start that needs a slot taken by another
 * sandbox only ever tries that sandbox's lock, so two sandboxes never wait on each other.
 */
class Sandboxes(
    private val store: StateStore,
    private val sessions: Sessions,
    private val homes: HomeStore,
    private val sites: SitePublisher?,
    private val config: ServerConfig,
    private val clock: Clock,
) {

    private class Entry(record: Sandbox, val keptUntil: Instant = Instant.DISTANT_PAST) {
        val lock = Mutex()

        @Volatile
        var record: Sandbox = record

        /** Set while the sandbox is being deleted: from then on it admits no new work. */
        @Volatile
        var deleting = false

        /** The delete under way, which a second delete waits for instead of answering before it is done. */
        @Volatile
        var retiring: CompletableDeferred<Unit>? = null

        /** The last use written to disk; uses in between are kept in memory only. */
        var persistedUse: Instant = record.lastUsedAt

        /**
         * Snapshots being copied into another sandbox's home, once each per copy. Added under the lock; while
         * one is here, neither it nor the home it lives beside may go.
         */
        val copying = CopyOnWriteArrayList<SnapshotId>()
    }

    /** What work on one sandbox can do while it holds the sandbox's lock. */
    inner class InUse internal constructor(private val current: () -> Sandbox) {
        /** The sandbox as it is now. */
        val sandbox: Sandbox get() = current()

        /** Leases the sandbox's session, starting one when it has none. */
        suspend fun lease(): Sessions.Lease = sessions.lease(current(), ::reclaim)
    }

    private val entries = ConcurrentHashMap<SandboxId, Entry>()
    private val aliases = ConcurrentHashMap<Alias, SandboxId>()
    private val aliasLocks = KeyedLocks<Alias>()

    /**
     * Takes the recorded sandboxes in. A use is not always on disk — one less than a minute after the last is
     * in memory only, and so is the end of a command that ran for hours — so each sandbox keeps its home for
     * an idle window more, rather than lose to a restart what it was using a moment before.
     */
    suspend fun load() {
        val now = clock.now()

        for (sandbox in store.sandboxes().sortedBy { it.createdAt }) {
            // an alias is filed again while the sandbox that held it is being deleted, so a server that died in
            // between finds it on both, and it belongs to the newer one.
            sandbox.alias?.let { aliases[it] }?.let { older -> loseAlias(entries.getValue(older)) }
            remember(Entry(sandbox, keptUntil = now + sandbox.lifecycle.idleStop))
        }
        log.info { "Sandboxes loaded: count=[${entries.size}]" }
        // the records keep naming their sites, so a pages role configured later can still take them
        // down; until then nothing ends them, and an operator should know that rather than find out.
        if (sites == null) {
            val held = entries.values.count { it.record.site != null }
            if (held > 0) log.warn { "Sites are recorded but no pages role is configured, so none is taken down at its term: count=[$held]" }
        }
    }

    private suspend fun loseAlias(entry: Entry) {
        log.warn { "Two records hold one alias, which the newer sandbox keeps: alias=[${entry.record.alias}] older=[${entry.record.id}]" }
        save(entry, entry.record.copy(alias = null))
    }

    fun find(id: SandboxId): Sandbox? = entries[id]?.record

    fun require(id: SandboxId): Sandbox = find(id) ?: notFound(id)

    /** The sandbox a caller filed under [alias], which is how it finds one again without a table. */
    fun byAlias(alias: Alias): Sandbox? = aliases[alias]?.let { entries[it] }?.takeUnless { it.deleting }?.record

    fun all(): List<Sandbox> = entries.values.map { it.record }.sortedBy { it.id.value }

    /** Sandboxes carrying every label in [labels], ordered by id, starting after [cursor]. */
    fun list(labels: List<Pair<String, String>>, limit: Int, cursor: String?): Pair<List<Sandbox>, String?> {
        requireValid(limit in 1..MAX_PAGE) { "limit is between 1 and $MAX_PAGE" }
        val matching = all()
            .filter { sandbox -> labels.all { (key, value) -> sandbox.labels[key] == value } }
            .filter { cursor == null || it.id.value > cursor }
        val page = matching.take(limit)

        return page to page.lastOrNull()?.id?.value?.takeIf { matching.size > limit }
    }

    /**
     * The sandbox filed under [alias], created when there is none; without an alias, always a new one.
     * The flag is true when it was created.
     */
    suspend fun create(alias: Alias?, request: SandboxRequest): Pair<Sandbox, Boolean> {
        if (alias == null) return created(alias = null, request) to true

        return aliasLocks.withLock(alias) {
            byAlias(alias)?.let { return@withLock it to false }
            created(alias, request) to true
        }
    }

    private suspend fun created(alias: Alias?, request: SandboxRequest): Sandbox {
        val defaults = config.defaults
        val limits = config.limits
        val imagePolicy = request.imagePolicy ?: ImagePolicy.Default
        config.images.requireAllowed(imagePolicy)
        val origin = request.from?.let { snapshotOf(require(it.sandbox), it.snapshot) }
        // a home made from a snapshot starts at least as large as the home the snapshot was taken of.
        val base = origin?.let { defaults.resources.copy(homeMb = maxOf(defaults.resources.homeMb, it.homeMb)) } ?: defaults.resources
        val resources = resources(base, ResourcesRequest(request.cpus, request.memoryMb, request.homeMb))
        requireValid(origin == null || resources.homeMb >= origin.homeMb) {
            "homeMb is at least ${origin?.homeMb}, the size of the home the snapshot was taken of"
        }
        Metadata.requireEnv(request.env)
        Metadata.requireLabels(request.labels, limits.maxLabels)
        val lifecycle = lifecycle(defaults.lifecycle, request.lifecycle)
        val id = SandboxId.random()
        request.from?.let { from -> cloneHome(from, id) }
        // counted from after the copy: it can take longer than an ephemeral sandbox is kept unused.
        val now = clock.now()
        val sandbox = Sandbox(
            id = id,
            alias = alias,
            imagePolicy = imagePolicy,
            resources = resources,
            network = request.network ?: defaults.network,
            lifecycle = lifecycle,
            env = request.env,
            labels = request.labels,
            createdAt = now,
            lastUsedAt = now,
        )
        try {
            store.save(sandbox)
        } catch (e: Exception) {
            // a home with no record is an orphan, which keeps the server from starting again; a record that
            // was written before the failure goes with it.
            if (request.from != null) {
                withContext(NonCancellable) {
                    runCatching { store.delete(id) }
                    unmakeHome(id)
                }
            }
            throw e
        }
        remember(Entry(sandbox))
        // a note that stays is harmless: the next start finds the record beside it.
        if (request.from != null) settle(UnfinishedCopy(id))
        log.info { "Sandbox created: sandbox=[${sandbox.id}] alias=[$alias] from=[${request.from?.let { "${it.sandbox}/${it.snapshot}" }}]" }

        return sandbox
    }

    /**
     * The home of a sandbox not yet recorded, made a copy of [from]; nothing of it stays behind if that fails.
     * The source's lock is held only to pin the snapshot, not for the copy, which takes as long as the
     * snapshot is large: meanwhile the source's session can still be stopped by whoever must stop it.
     */
    private suspend fun cloneHome(from: SnapshotRef, target: SandboxId) {
        val (entry, snapshot) = locked(from.sandbox) { entry ->
            entry to snapshotOf(entry.record, from.snapshot).also { entry.copying += it.id }
        }

        try {
            store.making(UnfinishedCopy(target))
            homes.clone(from.sandbox, from.snapshot, target, snapshot.homeMb)
        } catch (e: Exception) {
            withContext(NonCancellable) { unmakeHome(target) }
            throw e
        } finally {
            entry.copying.remove(from.snapshot)
        }
    }

    /** Takes back a home no record claims. One that will not go yet stays noted, and the next start removes it. */
    private suspend fun unmakeHome(id: SandboxId) {
        try {
            homes.destroy(id)
            store.settled(UnfinishedCopy(id))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Unfinished home left behind until the next start: sandbox=[$id]" }
        }
    }

    private suspend fun settle(copy: UnfinishedCopy) {
        try {
            store.settled(copy)
        } catch (e: IOException) {
            log.warn(e) { "Note of a finished copy not removed: sandbox=[${copy.sandbox}] snapshot=[${copy.snapshot}]" }
        }
    }

    /**
     * Gives an orphaned home a record again: server defaults for everything but the home size, which is
     * the size the home already has, and an `adopted` label so an operator can find it.
     */
    suspend fun adopt(id: SandboxId, homeMb: Int): Sandbox {
        check(entries[id] == null) { "Sandbox `$id` already has a record" }
        val defaults = config.defaults
        val now = clock.now()
        val sandbox = Sandbox(
            id = id,
            alias = null,
            imagePolicy = ImagePolicy.Default,
            resources = defaults.resources.copy(homeMb = homeMb),
            network = defaults.network,
            lifecycle = defaults.lifecycle,
            env = emptyMap(),
            labels = mapOf(ADOPTED_LABEL to "true"),
            createdAt = now,
            lastUsedAt = now,
        )
        store.save(sandbox)
        remember(Entry(sandbox))
        log.info { "Sandbox adopted from an orphaned home: sandbox=[$id] homeMb=[$homeMb]" }

        return sandbox
    }

    /** An alias moves under its own lock, the one [create] holds, so two patches cannot both claim it. */
    suspend fun update(id: SandboxId, patch: SandboxPatch): Sandbox =
        patch.alias?.let { alias -> aliasLocks.withLock(alias) { patched(id, patch) } } ?: patched(id, patch)

    private suspend fun patched(id: SandboxId, patch: SandboxPatch): Sandbox = locked(id) { entry ->
        val current = entry.record
        patch.imagePolicy?.let(config.images::requireAllowed)
        patch.env?.let(Metadata::requireEnv)
        patch.labels?.let { Metadata.requireLabels(it, config.limits.maxLabels) }
        patch.alias?.let { alias ->
            val holder = aliases[alias]
            requireValid(holder == null || holder == id) { "Another sandbox is filed under that alias" }
        }
        val resources = patch.resources?.let { resources(current.resources, it) } ?: current.resources
        // the floor is the home the sandbox has, not the size its record promises: the record runs ahead of
        // the disk until the next session grows it, and a size the host turned out not to hold can be taken back.
        if (resources.homeMb < current.resources.homeMb) {
            val floor = homes.sizeMb(id)
            requireValid(floor == null || resources.homeMb >= floor) { "A home only grows: homeMb is at least $floor" }
        }
        val updated = current.copy(
            alias = patch.alias ?: current.alias,
            imagePolicy = patch.imagePolicy ?: current.imagePolicy,
            network = patch.network ?: current.network,
            lifecycle = patch.lifecycle?.let { lifecycle(current.lifecycle, it) } ?: current.lifecycle,
            env = patch.env ?: current.env,
            labels = patch.labels ?: current.labels,
            resources = resources,
        )
        // the record is the change: a cancel from here on must leave neither the alias nor the session behind it.
        withContext(NonCancellable) {
            save(entry, updated)
            if (resources != current.resources) {
                log.info { "Sandbox resources changed from its next session: sandbox=[$id] from=[${current.resources}] to=[$resources]" }
            }
            current.alias?.takeIf { it != updated.alias }?.let { aliases.remove(it, id) }
            updated.alias?.let { aliases[it] = id }
            if (updated.network != current.network) applyNetwork(entry)
        }
        entry.record
    }

    /**
     * Puts a changed policy on the running session. The record already holds the new policy, so a session
     * that cannot be given it is stopped rather than left running on the old one: the next session starts
     * on the new policy or does not start at all.
     */
    private suspend fun applyNetwork(entry: Entry) {
        try {
            sessions.applyNetwork(entry.record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Network policy could not be changed; stopping the session: sandbox=[${entry.record.id}]" }
            end(entry, StopReason.POLICY_FAILED)
        }
    }

    /**
     * Ends the sandbox's session, if it has one, and counts the sandbox as used until then: retention runs from
     * the end of the last work in it, and a command that ran for an hour was a use for all of that hour.
     */
    private suspend fun end(entry: Entry, reason: StopReason): Sessions.Session? {
        val ended = sessions.stop(entry.record.id, reason) ?: return null
        val used = if (ended.busy) clock.now() else ended.lastActiveAt
        if (used <= entry.record.lastUsedAt) return ended

        val record = entry.record.copy(lastUsedAt = used)
        try {
            save(entry, record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the session is over whether or not the disk takes the record.
            entry.record = record
            log.warn(e) { "Last use not recorded: sandbox=[${record.id}]" }
        }

        return ended
    }

    /**
     * Runs [block] under the sandbox's lock, with the sandbox as it is now, and records the use: retention
     * counts from the last one. Work that outlasts [block] takes a lease in it and closes the lease when done.
     */
    suspend fun <T> withSandbox(id: SandboxId, block: suspend InUse.() -> T): T = locked(id) { entry ->
        markUsed(entry)
        InUse { entry.record }.block()
    }

    /** Runs [action] in the sandbox's session, starting one when needed, holding a lease but not the lock. */
    suspend fun <T> withLease(id: SandboxId, action: suspend (Sessions.Session) -> T): T =
        withSandbox(id) { lease() }.use { action(it.session) }

    suspend fun start(id: SandboxId): Sandbox {
        withLease(id) {}

        return require(id)
    }

    suspend fun stop(id: SandboxId) {
        locked(id) { end(it, StopReason.STOPPED) }
    }

    /** Whether something holds the sandbox now, perhaps for as long as a copy of its home takes. */
    fun held(id: SandboxId): Boolean = entries[id]?.lock?.isLocked == true

    /** Whether [session] is still the sandbox's, and not ending. */
    fun holds(id: SandboxId, session: Sessions.Session): Boolean = sessions.get(id) === session && session.endReason == null

    /**
     * Stops the sandbox's session only while it is still [expected] and [condition] holds, both checked
     * under the sandbox's lock: whoever decided to stop it decided about that session, at that moment.
     */
    suspend fun stopSession(id: SandboxId, expected: Sessions.Session, reason: StopReason, condition: (Sessions.Session) -> Boolean = { true }): Boolean {
        val entry = entries[id] ?: return false
        // a session already gone needs no lock to say so, and a guard never waits behind a long copy for it.
        if (sessions.get(id) !== expected) return false

        return entry.lock.withLock {
            if (sessions.get(id) !== expected || !condition(expected)) return@withLock false
            end(entry, reason)
            true
        }
    }

    /** Stops [expected] only while it is still the sandbox's session and holds no lease. */
    suspend fun stopIfIdle(id: SandboxId, expected: Sessions.Session, reason: StopReason): Boolean =
        stopSession(id, expected, reason) { !it.busy }

    /**
     * Stops every session side by side, for the server's shutdown, which has only so long; one that would not
     * stop does not keep the rest running.
     */
    suspend fun stopAll(reason: StopReason) = coroutineScope {
        for ((id, session) in sessions.snapshot()) {
            launch {
                try {
                    stopSession(id, session, reason)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error(e) { "Session would not stop: sandbox=[$id]" }
                }
            }
        }
    }

    suspend fun delete(id: SandboxId) {
        retire(id) { true }
    }

    /**
     * Applies retention to one sandbox, deciding again under its lock: a use that came in since the sweep
     * looked keeps it. A sandbox whose site is up loses only its home, and keeps the record that knows the
     * site's label until the site's own term ends. One whose lock is held is in use, perhaps for as long as a
     * copy takes: the sweep has other sandboxes to see to, and comes again.
     */
    suspend fun applyRetention(id: SandboxId) {
        val entry = entries[id] ?: return
        if (held(id)) return
        val now = clock.now()
        fun due(sandbox: Sandbox) = sessions.get(id) == null && now >= maxOf(sandbox.deleteAfter, entry.keptUntil)

        if (entry.record.site == null) retire(id) { due(it) && it.site == null } else releaseHome(id, now) { due(it) }
    }

    /**
     * Deletes the sandbox when [due] holds for its record. It happens in two steps, so the commands its
     * session ran can record how they ended: first, under the lock, its session ends and the sandbox stops
     * admitting work; then, once those commands have let go of their leases, its home, records and site go.
     * Once begun it runs to its end whatever cancels the caller, and a delete that fails leaves the sandbox
     * usable again. A second delete meanwhile waits for the first and answers as it does.
     */
    private suspend fun retire(id: SandboxId, due: (Sandbox) -> Boolean) {
        val entry = entries[id] ?: notFound(id)
        // the session ends before the mark is set, both under the lock: a stop that fails leaves the sandbox
        // as it was, rather than marked for a delete that never comes.
        val (retiring, ended, ours) = entry.lock.withLock {
            entry.retiring?.let { return@withLock Triple(it, null, false) }
            if (!due(entry.record)) return
            if (entry.copying.isNotEmpty()) throw RegolithError.Conflict(COPYING)
            val session = sessions.stop(id, StopReason.SANDBOX_DELETED)
            entry.deleting = true
            Triple(CompletableDeferred<Unit>().also { entry.retiring = it }, session, true)
        }
        if (!ours) return retiring.await()

        withContext(NonCancellable) {
            try {
                finishRetiring(entry, ended)
                retiring.complete(Unit)
            } catch (e: Exception) {
                retiring.completeExceptionally(e)
                throw e
            }
        }
        log.info { "Sandbox deleted: sandbox=[$id]" }
    }

    private suspend fun finishRetiring(entry: Entry, ended: Sessions.Session?) {
        val id = entry.record.id
        if (ended != null && !ended.awaitReleased(SETTLE)) log.warn { "Commands still running after their session ended: sandbox=[$id]" }

        entry.lock.withLock {
            var homeGone = false
            try {
                homes.destroy(id)
                homeGone = true
                store.delete(id)
            } catch (e: Exception) {
                revive(entry, homeGone)
                throw e
            }
            entries.remove(id)
            entry.record.alias?.let { aliases.remove(it, id) }
            sessions.forget(id)
        }
        // last, once nothing can bring the sandbox back: a site that cannot be taken down is an orphan the
        // operator's `orphans` finds, never a site a living sandbox lost.
        takeDownSite(entry.record)
    }

    /**
     * A delete that failed gives the sandbox back. A home already destroyed reads as released, so the next
     * use starts an empty one; an alias another sandbox took meanwhile, or is taking, stays with that one.
     */
    private suspend fun revive(entry: Entry, homeGone: Boolean) {
        val id = entry.record.id
        var record = entry.record
        if (homeGone) record = record.copy(homeReleasedAt = clock.now(), snapshots = emptyList())
        record.alias?.let { alias ->
            // a create under way may be filing another sandbox under the alias, so it is claimed only while no
            // one holds its lock. that lock comes before a sandbox's, so under this one it is tried, never waited for.
            var kept = false
            aliasLocks.tryWithLock(alias) { kept = aliases.putIfAbsent(alias, id).let { it == null || it == id } }
            if (!kept) {
                aliases.remove(alias, id)
                record = record.copy(alias = null)
            }
        }
        if (record != entry.record) runCatching { save(entry, record) }.onFailure { log.warn(it) { "Reviving a sandbox whose delete failed: sandbox=[$id]" } }
        entry.deleting = false
        entry.retiring = null
    }

    // a site outlives the home unless it is taken down here: nothing else knows where it was served.
    private suspend fun takeDownSite(sandbox: Sandbox) {
        val site = sandbox.site ?: return

        try {
            sites?.unpublish(site.label.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "Site left behind by a deleted sandbox: sandbox=[${sandbox.id}] site=[${site.label}]" }
        }
    }

    /** Retention for a sandbox kept for its site: the home goes, the record and the site stay. */
    private suspend fun releaseHome(id: SandboxId, now: Instant, due: (Sandbox) -> Boolean) {
        val entry = entries[id] ?: return

        entry.lock.withLock {
            val sandbox = entry.record
            val kept = sandbox.site != null && sandbox.homeReleasedAt == null
            // a home a snapshot is being copied out of goes at the next sweep, once the copy is done.
            if (entry.copying.isNotEmpty()) return@withLock
            if (entry.deleting || !kept || !due(sandbox)) return@withLock
            homes.destroy(id)
            // the snapshots lived beside the home and went with it.
            save(entry, sandbox.copy(homeReleasedAt = now, snapshots = emptyList()))
            log.info { "Home past retention released, site kept: sandbox=[$id] site=[${sandbox.site.label}]" }
        }
    }

    /**
     * Copies the sandbox's home into a new snapshot, kept with the caller's [note]. A home is copied only while
     * nothing has it open, so the session is stopped first and the lock held until the copy is done; the next
     * command starts a new session on the same home. A sandbox that never ran gets the empty home it would have
     * started with, and its snapshot is of that.
     */
    suspend fun snapshot(id: SandboxId, note: SnapshotNote?): Snapshot = locked(id) { entry ->
        val max = config.limits.maxSnapshots
        if (entry.record.snapshots.size >= max) throw RegolithError.Conflict("A sandbox keeps at most $max snapshots; delete one first")
        markUsed(entry)
        end(entry, StopReason.STOPPED)
        val sandbox = entry.record
        val snapshotId = SnapshotId.random()
        val homeMb = homes.sizeMb(id) ?: homes.open(id, sandbox.resources.homeMb).let {
            homes.close(id)
            sandbox.resources.homeMb
        }
        val copy = UnfinishedCopy(id, snapshotId)
        val snapshot = try {
            store.making(copy)
            val bytes = homes.snapshot(id, snapshotId)
            val now = clock.now()
            Snapshot(snapshotId, now, bytes, homeMb, note).also {
                save(entry, sandbox.copy(snapshots = sandbox.snapshots + it, lastUsedAt = now, homeReleasedAt = null))
            }
        } catch (e: Exception) {
            withContext(NonCancellable) { unmakeSnapshot(copy) }
            throw e
        }
        settle(copy)
        log.info { "Snapshot taken: sandbox=[$id] snapshot=[$snapshotId] bytes=[${snapshot.bytes}] homeMb=[$homeMb]" }
        snapshot
    }

    /**
     * Takes back a copy no record names, which would hold its room for as long as the sandbox lives. A helper that
     * is still writing it keeps it from going: it stays noted then, and the next start removes it.
     */
    private suspend fun unmakeSnapshot(copy: UnfinishedCopy) {
        try {
            homes.deleteSnapshot(copy.sandbox, checkNotNull(copy.snapshot))
            store.settled(copy)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Unrecorded snapshot left behind until the next start: sandbox=[${copy.sandbox}] snapshot=[${copy.snapshot}]" }
        }
    }

    /**
     * Replaces the sandbox's home with a copy of one of its snapshots, stopping its session first. The home
     * takes the size it had then, and grows back to the sandbox's own at the next session. A snapshot of a
     * larger home than the sandbox has now makes the sandbox's own size that one, since a home never shrinks:
     * recorded ahead of the copy, so no failure in between leaves a home its sandbox cannot open.
     */
    suspend fun restore(id: SandboxId, snapshot: SnapshotId): Sandbox = locked(id) { entry ->
        val restored = snapshotOf(entry.record, snapshot)
        markUsed(entry)
        end(entry, StopReason.STOPPED)
        if (restored.homeMb > entry.record.resources.homeMb) {
            save(entry, entry.record.copy(resources = entry.record.resources.copy(homeMb = restored.homeMb)))
        }
        homes.restore(id, snapshot, restored.homeMb)
        log.info { "Home restored from a snapshot: sandbox=[$id] snapshot=[$snapshot]" }
        save(entry, entry.record.copy(lastUsedAt = clock.now()))
    }

    suspend fun deleteSnapshot(id: SandboxId, snapshot: SnapshotId) = locked(id) { entry ->
        snapshotOf(entry.record, snapshot)
        if (snapshot in entry.copying) throw RegolithError.Conflict(COPYING)
        homes.deleteSnapshot(id, snapshot)
        save(entry, entry.record.copy(snapshots = entry.record.snapshots.filterNot { it.id == snapshot }))
        log.info { "Snapshot deleted: sandbox=[$id] snapshot=[$snapshot]" }
    }

    /**
     * Records where this sandbox's files are served and until when, or `null` once they no longer are.
     * Throws [RegolithError.NotFound] for a sandbox that is gone or being deleted, which tells a publish
     * that finished meanwhile to take down what it just put up.
     */
    suspend fun recordSite(id: SandboxId, site: Site?): Sandbox = locked(id) { entry ->
        if (entry.record.site == site) entry.record else save(entry, entry.record.copy(site = site))
    }

    /** A label nothing else is served at; they are random, so a taken one is a coincidence. */
    fun unusedSiteLabel(): SiteLabel {
        repeat(LABEL_TRIES) {
            val label = SiteLabel.random()
            if (entries.values.none { it.record.site?.label == label }) return label
        }
        error("No unused site label after $LABEL_TRIES tries")
    }

    private fun snapshotOf(sandbox: Sandbox, snapshot: SnapshotId): Snapshot =
        sandbox.snapshots.firstOrNull { it.id == snapshot } ?: throw RegolithError.NotFound("Snapshot `$snapshot` of sandbox `${sandbox.id}` does not exist")

    /** Runs [block] under the lock of a sandbox that exists and is not being deleted. */
    private suspend fun <T> locked(id: SandboxId, block: suspend (Entry) -> T): T {
        val entry = entries[id] ?: notFound(id)

        return entry.lock.withLock {
            if (entry.deleting || entries[id] !== entry) notFound(id)
            block(entry)
        }
    }

    /**
     * Frees a slot for another sandbox's start by stopping the longest idle session of a sandbox whose lock
     * is free now. A lock that is held is skipped, never waited for: its holder may be waiting for a slot.
     */
    private suspend fun reclaim(except: SandboxId): Boolean {
        // one already ending holds its slot until its container goes, and stopping it again is the sweep's work.
        val candidates = sessions.snapshot()
            .filter { (id, session) -> id != except && !session.busy && session.endReason == null }
            .entries.sortedBy { it.value.lastActiveAt }

        for ((id, session) in candidates) {
            val entry = entries[id] ?: continue
            if (!entry.lock.tryLock()) continue

            try {
                if (sessions.get(id) === session && !session.busy) {
                    end(entry, StopReason.CAPACITY)
                    log.info { "Session reclaimed for capacity: sandbox=[$id] for=[$except]" }
                    return true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // another sandbox's failure is not this start's: that session stays, ending, and the next one is tried.
                log.warn(e) { "Session not reclaimed, its container would not go: sandbox=[$id]" }
            } finally {
                entry.lock.unlock()
            }
        }

        return false
    }

    /**
     * Records a use in memory every time and on disk at most once a minute, except the first use after a
     * released home, which the session about to start creates anew.
     */
    private suspend fun markUsed(entry: Entry) {
        val now = clock.now()
        val current = entry.record
        val used = current.copy(lastUsedAt = now, homeReleasedAt = null)

        if (now - entry.persistedUse >= USE_PERSIST_INTERVAL || current.homeReleasedAt != null) save(entry, used) else entry.record = used
    }

    // not to be canceled between the disk and the memory, which would then hold two different records.
    private suspend fun save(entry: Entry, sandbox: Sandbox): Sandbox = withContext(NonCancellable) {
        store.save(sandbox)
        entry.record = sandbox
        entry.persistedUse = sandbox.lastUsedAt
        sandbox
    }

    private fun remember(entry: Entry) {
        entries[entry.record.id] = entry
        entry.record.alias?.let { aliases[it] = entry.record.id }
    }

    private fun notFound(id: SandboxId): Nothing = throw RegolithError.NotFound("Sandbox `$id` does not exist")

    private fun resources(base: Resources, request: ResourcesRequest): Resources {
        val result = Resources(
            cpus = request.cpus ?: base.cpus,
            memoryMb = request.memoryMb ?: base.memoryMb,
            homeMb = request.homeMb ?: base.homeMb,
        )

        return result.also(config.limits::requireAllowed)
    }

    private fun lifecycle(base: Lifecycle, request: LifecycleRequest): Lifecycle {
        val result = Lifecycle(
            idleStop = request.idleStop ?: base.idleStop,
            maxSession = request.maxSession ?: base.maxSession,
            retain = request.retain ?: base.retain,
        )

        return result.also(config.limits::requireAllowed)
    }

    companion object {
        private val log = KotlinLogging.logger {}
        private const val MAX_PAGE = 500
        private const val LABEL_TRIES = 10
        const val ADOPTED_LABEL = "regolith.adopted"

        private val USE_PERSIST_INTERVAL = 1.minutes

        // how long a delete gives the commands of the session it ended to record how they ended.
        private val SETTLE = 30.seconds

        private const val COPYING = "A snapshot of this sandbox is being copied into a new sandbox; try again once it is"
    }
}
