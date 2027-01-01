package io.reified.regolith.server.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.domain.ImageCatalog
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SessionEnd
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.ports.HomeStore
import io.reified.regolith.server.ports.NetworkEnforcer
import io.reified.regolith.server.ports.SandboxRuntime
import io.reified.regolith.server.ports.SessionHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Running sessions: at most one per sandbox, at most `maxSessions` in total.
 *
 * This is the pool, not the owner of a sandbox: every call that names a sandbox is made by [Sandboxes]
 * while it holds that sandbox's lock, which is what keeps a session from starting for a record that is
 * being changed or deleted. Sessions keeps no per-sandbox lock of its own.
 *
 * A session is published only after its network policy is in place, and nothing runs in it before
 * that: the container starts with an idle entrypoint, and commands arrive only through a [Lease].
 * Work holds a lease for as long as it runs; a session with a lease is never reclaimed or idle-stopped.
 *
 * Starts run side by side. A start first takes one of `maxSessions` slots, reclaiming an idle session
 * of another sandbox when none is free, and gives the slot back when its session ends.
 */
class Sessions(
    private val runtime: SandboxRuntime,
    private val homes: HomeStore,
    private val network: NetworkEnforcer,
    private val health: Health,
    private val clock: Clock,
    private val maxSessions: Int,
    private val images: ImageCatalog,
) {

    class Session internal constructor(
        handle: SessionHandle,
        val startedAt: Instant,
        val expiresAt: Instant,
        val image: String,
        /** The sandbox's environment as it was when the session started, which every command in it gets. */
        val env: Map<String, String>,
    ) {

        @Volatile
        var handle: SessionHandle = handle
            internal set

        @Volatile
        var lastActiveAt: Instant = startedAt
            internal set

        /**
         * Why the session is ending, set before its container goes. A command that dies with the session
         * reports this instead of the exit code its killed process leaves.
         */
        @Volatile
        var endReason: StopReason? = null
            internal set

        internal val leases = MutableStateFlow(0)

        val busy: Boolean get() = leases.value > 0

        /** Waits up to [timeout] for every lease to be closed; false when some is still open. */
        suspend fun awaitReleased(timeout: Duration): Boolean = withTimeoutOrNull(timeout) { leases.first { it == 0 } } != null
    }

    /** Keeps a session from being reclaimed or idle-stopped while work runs in it. */
    inner class Lease internal constructor(val sandbox: SandboxId, val session: Session) : AutoCloseable {
        private val released = AtomicBoolean()

        /** Marks activity that holds no lease of its own, such as a write to a running command's stdin. */
        fun touch() {
            session.lastActiveAt = clock.now()
        }

        override fun close() {
            if (released.compareAndSet(false, true)) {
                touch()
                session.leases.update { it - 1 }
            }
        }
    }

    private val live = ConcurrentHashMap<SandboxId, Session>()
    private val ends = ConcurrentHashMap<SandboxId, SessionEnd>()

    // slots taken by live sessions and by starts under way; changed only under the mutex.
    private val slots = Mutex()
    private var taken = 0

    // every start holds a permit while it runs, so putting the network floor back can hold them all.
    private val starts = Semaphore(maxSessions)

    fun get(sandbox: SandboxId): Session? = live[sandbox]

    /** How the sandbox's last session ended, while this server has been running. */
    fun lastEnd(sandbox: SandboxId): SessionEnd? = ends[sandbox]

    /** Drops what is remembered about a deleted sandbox. */
    fun forget(sandbox: SandboxId) {
        ends.remove(sandbox)
    }

    fun snapshot(): Map<SandboxId, Session> = live.toMap()

    /**
     * Leases [sandbox]'s session, starting one when it has none. A start that finds every slot taken asks
     * [reclaim] to free one; reclaim must never wait for another sandbox's lock. The caller holds the
     * sandbox's lock, and closes the lease when its work is done.
     */
    suspend fun lease(sandbox: Sandbox, reclaim: suspend (except: SandboxId) -> Boolean): Lease {
        val session = live[sandbox.id] ?: start(sandbox, reclaim)
        // one whose container could not be removed is still there, and still ending: nothing new runs in it.
        if (session.endReason != null) throw RegolithError.Unavailable("The sandbox's last session is still being stopped; try again shortly")
        session.leases.update { it + 1 }
        session.lastActiveAt = clock.now()

        return Lease(sandbox.id, session)
    }

    /**
     * Puts the sandbox's network policy on its running session; a stopped sandbox picks it up at its next
     * start. Every transition passes through a moment with no rules for the address, which the floor
     * rejects, so a change never opens more than either policy allows. Throws when the policy could not
     * be applied, and the caller must then end the session: what it is left with is not what was asked.
     */
    suspend fun applyNetwork(sandbox: Sandbox) {
        val session = live[sandbox.id] ?: return
        val attached = session.handle.address
        val policy = sandbox.network

        when {
            policy !is NetworkPolicy.Attached -> if (attached != null) {
                network.release(sandbox.id)
                runtime.detachNetwork(sandbox.id)
                session.handle = session.handle.copy(address = null)
            }
            attached == null -> attach(session, sandbox.id, policy)
            else -> network.change(sandbox.id, policy)
        }
    }

    /**
     * Gives a running session an address and its policy. The address may be one a session that has just died
     * gave back, with that session's rules in force until the sweep finds out, and here processes of the
     * caller's already run: they are held still until the rules for the address are this session's own. When
     * that fails they stay so, and the caller ends the session without their running again.
     */
    private suspend fun attach(session: Session, sandbox: SandboxId, policy: NetworkPolicy.Attached) {
        runtime.freeze(sandbox)
        val address = runtime.attachNetwork(sandbox)
        session.handle = SessionHandle(address)
        network.apply(sandbox, address, policy)
        runtime.thaw(sandbox)
    }

    /**
     * Ends the sandbox's session, if it has one, and returns it. Its [Session.endReason] is set before
     * anything else happens, so every command in it reports why it ended.
     *
     * The session leaves the pool, and gives its slot back, only once its container is gone. When the
     * container cannot be removed this throws, and the session stays: marked as ending, holding its slot,
     * leasing nothing, and in the sweep's view until a later stop removes it. A container the server
     * forgot would run on with nothing watching it.
     */
    suspend fun stop(sandbox: SandboxId, reason: StopReason): Session? {
        val session = live[sandbox] ?: return null
        // the reason is the session's from the moment it is decided, whether or not the container goes at once.
        if (session.endReason == null) {
            session.endReason = reason
            ends[sandbox] = SessionEnd(reason, clock.now())
        }

        withContext(NonCancellable) {
            try {
                network.release(sandbox)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn(e) { "Network release failed: sandbox=[$sandbox]" }
            }
            runtime.stopSession(sandbox)
            live.remove(sandbox)
            giveBack()
            try {
                homes.close(sandbox)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the container is gone; the next open of this home recreates what a close left behind.
                log.warn(e) { "Home not closed after its session: sandbox=[$sandbox]" }
            }
        }
        log.info { "Session stopped: sandbox=[$sandbox] reason=[${session.endReason}]" }

        return session
    }

    /**
     * Waits for every start under way to end, for putting the network floor back under the pool. Called
     * once the network check fails: a start reads it only while it holds a permit, so one that comes
     * after this refuses. The permits are given back at once, never held while their owner waits for a
     * sandbox's lock, which a start blocked on a permit may be holding.
     */
    suspend fun awaitStarts() {
        var held = 0

        try {
            repeat(maxSessions) {
                starts.acquire()
                held++
            }
        } finally {
            repeat(held) { starts.release() }
        }
    }

    private suspend fun start(sandbox: Sandbox, reclaim: suspend (SandboxId) -> Boolean): Session = starts.withPermit {
        health.require(Health.NETWORK)
        health.require(Health.STORAGE)
        // before anything is reclaimed for it: a session with no image to start on never begins.
        val image = images.resolve(sandbox.imagePolicy)
        take(sandbox.id, reclaim)

        try {
            launch(sandbox, image)
        } catch (e: Exception) {
            // a container that would not go stays in the pool as ending, and keeps the slot.
            if (live[sandbox.id] == null) withContext(NonCancellable) { giveBack() }
            throw e
        }
    }

    private suspend fun launch(sandbox: Sandbox, image: String): Session {
        // a container can outlive a start that failed or timed out, and holds the home it was made with: it
        // goes before that home is opened again, and a start that cannot remove it does not go on.
        runtime.stopSession(sandbox.id)
        val home = homes.open(sandbox.id, sandbox.resources.homeMb)
        val handle = try {
            runtime.startSession(sandbox, home, image)
        } catch (e: Exception) {
            discard(sandbox, SessionHandle(address = null), image, StopReason.UNRESPONSIVE)
            throw e
        }

        confine(sandbox, handle, image)
        val now = clock.now()
        val session = Session(handle, now, now + sandbox.lifecycle.maxSession, image, sandbox.env)
        live[sandbox.id] = session
        log.info { "Session started: sandbox=[${sandbox.id}] image=[$image]" }

        return session
    }

    /** Applies the sandbox's policy to a container not yet published, or removes the container. */
    private suspend fun confine(sandbox: Sandbox, handle: SessionHandle, image: String) {
        try {
            handle.address?.let { address ->
                val policy = checkNotNull(sandbox.network as? NetworkPolicy.Attached) { "A detached sandbox was given an address" }
                network.apply(sandbox.id, address, policy)
            }
        } catch (e: CancellationException) {
            discard(sandbox, handle, image, StopReason.POLICY_FAILED)
            throw e
        } catch (e: Exception) {
            discard(sandbox, handle, image, StopReason.POLICY_FAILED)
            log.error(e) { "Network policy could not be applied: sandbox=[${sandbox.id}]" }
            throw RegolithError.Unavailable("The sandbox network policy could not be applied")
        }
    }

    /** Takes a slot, reclaiming idle sessions of other sandboxes while none is free. */
    private suspend fun take(sandbox: SandboxId, reclaim: suspend (SandboxId) -> Boolean) {
        while (true) {
            val free = slots.withLock { (taken < maxSessions).also { if (it) taken++ } }
            if (free) return
            if (!reclaim(sandbox)) throw RegolithError.CapacityExhausted("All $maxSessions sessions are busy; try again shortly")
        }
    }

    private suspend fun giveBack() {
        slots.withLock { taken-- }
    }

    /**
     * Removes a container that was started but never published as a session. One that would not go joins
     * the pool as ending, holding its slot, and nothing runs in it: the sweep removes it later, as it does a
     * session whose stop failed, rather than leave a container no one knows of.
     */
    private suspend fun discard(sandbox: Sandbox, handle: SessionHandle, image: String, reason: StopReason) = withContext(NonCancellable) {
        val id = sandbox.id

        try {
            runtime.stopSession(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Container of a session never published would not go; kept as ending: sandbox=[$id]" }
            val now = clock.now()
            live[id] = Session(handle, now, now, image, sandbox.env).also { it.endReason = reason }
            ends[id] = SessionEnd(reason, now)
            return@withContext
        }
        try {
            homes.close(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "Home not closed after its session: sandbox=[$id]" }
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}
