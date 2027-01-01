package io.reified.regolith.server.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.ports.HomeStore
import io.reified.regolith.server.ports.NetworkEnforcer
import io.reified.regolith.server.ports.SandboxNetwork
import io.reified.regolith.server.ports.SandboxRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Applies lifecycles: ends sessions whose container has exited, stops sessions past their maximum
 * lifetime or idle window, takes down sites past their term, and deletes sandboxes past retention.
 *
 * Idle means no lease — no running exec and no file transfer. A background server started by a
 * finished command holds no lease, so it ends with the idle session; that is the price of not
 * letting one command keep a slot forever.
 *
 * Retention takes only the home of a sandbox whose site is up: the address was handed to people who
 * never use the sandbox, so its being unused says nothing about the site, which has a term of its own.
 * The record stays as long as the site, so a site never outlives what knows its label.
 */
class Sweeper(
    private val sandboxes: Sandboxes,
    private val sessions: Sessions,
    private val execs: Execs,
    private val sites: SitePublishing,
    private val clock: Clock,
) {

    suspend fun tick() {
        val now = clock.now()

        // each stop names the session it was decided about, and checks again under the sandbox's lock: one
        // started or used since is not the one that expired or idled.
        for ((id, session) in sessions.snapshot()) {
            // one whose container could not be removed is tried again, for the reason it was ending for.
            session.endReason?.let { reason ->
                stopAgain(id, session, reason)
                continue
            }
            // each bounded on its own: a daemon slow to say whether a container runs must not keep one that is past
            // its time from being stopped.
            if (withTimeoutOrNull(LOCK_WAIT) { execs.endIfExited(id, session) } == true) continue
            withTimeoutOrNull(LOCK_WAIT) { endIfDue(id, session, now) }
        }

        // without a pages role nothing can be taken down, and saying so every tick would say nothing new
        if (sites.available) {
            for (sandbox in sandboxes.all()) {
                val site = sandbox.site ?: continue
                if (now >= site.until) expire(sandbox)
            }
        }

        for (sandbox in sandboxes.all()) {
            if (sessions.get(sandbox.id) != null || now < sandbox.deleteAfter) continue
            if (sandbox.site == null || sandbox.homeReleasedAt == null) retain(sandbox)
        }

        execs.recordPending()
    }

    private suspend fun endIfDue(id: SandboxId, session: Sessions.Session, now: Instant) {
        if (now >= session.expiresAt) {
            if (sandboxes.stopSession(id, session, StopReason.SESSION_EXPIRED)) log.info { "Session reached its maximum lifetime: sandbox=[$id]" }
        } else if (!session.busy && idle(id, session, now)) {
            // the idle window is read again under the lock, where a change to it is already in the record.
            sandboxes.stopSession(id, session, StopReason.IDLE) { !it.busy && idle(id, it, clock.now()) }
        }
    }

    private fun idle(id: SandboxId, session: Sessions.Session, now: Instant): Boolean {
        val window = sandboxes.find(id)?.lifecycle?.idleStop ?: return false

        return now - session.lastActiveAt >= window
    }

    private suspend fun stopAgain(id: SandboxId, session: Sessions.Session, reason: StopReason) {
        try {
            if (withTimeoutOrNull(LOCK_WAIT) { sandboxes.stopSession(id, session, reason) } == true) log.info { "Session stopped on a later try: sandbox=[$id] reason=[$reason]" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "Session still cannot be stopped: sandbox=[$id]" }
        }
    }

    // a home that cannot be taken apart stays for the next tick; the sandboxes after it are still swept.
    private suspend fun retain(sandbox: Sandbox) {
        try {
            withTimeoutOrNull(LOCK_WAIT) { sandboxes.applyRetention(sandbox.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RegolithError.NotFound) {
            // deleted meanwhile.
        } catch (e: RegolithError.Conflict) {
            // a snapshot of it is being copied; the next tick sees it again.
        } catch (e: Exception) {
            log.warn(e) { "Sandbox past retention could not be swept: sandbox=[${sandbox.id}]" }
        }
    }

    // a pages role that cannot be reached leaves the site up and the record with it; the next tick
    // tries again, and the rest of the sweep goes on meanwhile.
    private suspend fun expire(sandbox: Sandbox) {
        try {
            withTimeoutOrNull(LOCK_WAIT) { sites.expire(sandbox.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "Site past its term could not be taken down: sandbox=[${sandbox.id}] site=[${sandbox.site?.label}]" }
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}

        // a sandbox can be held for as long as a copy of its home takes, and the others are not to wait for it.
        val LOCK_WAIT = 30.seconds
    }
}

/**
 * Keeps the network floor in place. Installing it is a startup precondition; afterward drift is
 * repaired in place. A floor that cannot be repaired stops every session, because the sessions behind
 * a missing floor would run unconfined, and is then installed again the way it was at startup: the
 * sandbox network itself may be gone — pruned as unused between sessions — and the runtime makes it
 * again. Only a floor that cannot be re-established either latches the service off.
 */
class NetworkGuard(
    private val runtime: SandboxRuntime,
    private val enforcer: NetworkEnforcer,
    private val sandboxes: Sandboxes,
    private val sessions: Sessions,
    private val health: Health,
) {

    @Volatile
    private var latched = false

    @Volatile
    private var network: SandboxNetwork? = null

    // from the moment the floor is found gone until it is installed again. a tick in between starts over
    // rather than take a repair for its return: only an install says the floor is whole and reports it.
    @Volatile
    private var restoring = false

    suspend fun install(network: SandboxNetwork) {
        enforcer.install(network)
        this.network = network
        health.report(Health.NETWORK, ok = true)
    }

    suspend fun tick() {
        if (latched || (!restoring && repaired())) return
        restoring = true
        // nothing may run behind a floor that is not in place, and nothing may start while it is put back.
        health.report(Health.NETWORK, ok = false, detail = "The network floor is being restored; sessions are refused")
        log.error { "Network policy lost; stopping every session" }
        // a session that would not stop: the next tick starts over rather than put the floor back under it.
        if (!stopAll()) return
        // a start already past the health check finishes first and is stopped here with the rest, before the
        // floor goes back; one after it finds the check failing, so none begins on a network without a floor.
        sessions.awaitStarts()
        if (!stopAll()) return
        if (reinstalled()) {
            restoring = false
            return
        }
        latched = true
        health.report(Health.NETWORK, ok = false, detail = "The network floor could not be restored; no sandbox runs until what the server's log names is fixed and the server restarted")
        log.error { "Network policy not restorable; sandboxes are stopped until the server is restarted" }
    }

    /**
     * False when a session is still live afterward: its policy would be rendered into the floor put back
     * under it, for an address another session may be given, so the next tick starts over instead.
     */
    private suspend fun stopAll(): Boolean {
        var stopped = true

        for ((id, session) in sessions.snapshot()) {
            try {
                sandboxes.stopSession(id, session, StopReason.POLICY_FAILED)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sessions.get(id) !== session) continue
                log.error(e) { "Session would not stop: sandbox=[$id]" }
                stopped = false
            }
        }

        return stopped
    }

    /** Brings the egress proxy back between full checks: the sessions that name domains reach nothing without it. */
    suspend fun watchProxy() {
        if (latched) return
        enforcer.reviveProxy()
    }

    private suspend fun repaired(): Boolean = try {
        enforcer.verifyAndRepair()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error(e) { "Network policy check failed" }
        false
    }

    // the bridge the floor hangs off belongs to the sandbox network, so a floor that cannot be put back
    // on it is installed on whatever bridge the network has once the runtime has made sure it exists.
    private suspend fun reinstalled(): Boolean = try {
        val fresh = runtime.network()
        if (fresh != network) log.warn { "Sandbox network made again: bridge=[${network?.bridge}] now=[${fresh.bridge}]" }
        install(fresh)
        log.info { "Network floor restored: bridge=[${fresh.bridge}]" }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error(e) { "Installing the network floor again failed" }
        false
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}

/** Refuses new sessions and uploads while the host is short of space for homes. */
class StorageGuard(
    private val homes: HomeStore,
    private val health: Health,
    private val minFreeBytes: Long,
) {

    suspend fun tick() {
        val free = homes.hostFreeBytes()
        val ok = free >= minFreeBytes
        health.report(Health.STORAGE, ok, if (ok) null else "The host has $free bytes free, below the $minFreeBytes reserve")
    }
}
