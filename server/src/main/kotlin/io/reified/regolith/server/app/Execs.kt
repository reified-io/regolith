package io.reified.regolith.server.app

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.config.ServerConfig
import io.reified.regolith.server.domain.Exec
import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.ExecOutcome
import io.reified.regolith.server.domain.ExitCause
import io.reified.regolith.server.domain.Metadata
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SandboxLayout
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.domain.requireValid
import io.reified.regolith.server.output.Frame
import io.reified.regolith.server.output.FrameKind
import io.reified.regolith.server.output.OutputLog
import io.reified.regolith.server.output.OutputLogWriter
import io.reified.regolith.server.ports.ExecSpec
import io.reified.regolith.server.ports.LimitEvents
import io.reified.regolith.server.ports.RunningProcess
import io.reified.regolith.server.ports.SandboxRuntime
import io.reified.regolith.server.ports.Signal
import io.reified.regolith.server.ports.StateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract
import kotlin.io.path.createDirectories
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a caller asks to run; `null` takes the default. */
data class ExecRequest(
    val command: ExecCommand,
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val timeout: Duration? = null,
    val stdin: Boolean = false,
)

/** Output read from one exec: frames, the offset to continue from, and whether that is all there will be. */
data class OutputSlice(val exec: Exec, val frames: List<Frame>, val nextOffset: Long, val complete: Boolean)

/** Where a read of an exec's output starts: at an offset a frame ends at, or this many bytes before the end. */
sealed interface ReadFrom {
    data class Offset(val offset: Long) : ReadFrom

    data class Tail(val bytes: Long) : ReadFrom
}

/**
 * Commands and their recorded output.
 *
 * Each exec streams stdout and stderr into its output log while it runs and keeps a lease on its
 * session. It ends in exactly one outcome: its own exit, the timeout, a cancel, or the session ending
 * under it. A session records why it ends before its container goes, so a command that dies with it
 * reports that reason instead of the exit code its killed process leaves.
 */
class Execs(
    private val store: StateStore,
    private val sandboxes: Sandboxes,
    private val runtime: SandboxRuntime,
    private val config: ServerConfig,
    private val clock: Clock,
    private val scope: CoroutineScope,
) {

    private data class Progress(val end: Long, val truncated: Boolean, val finished: Boolean)

    private class Running(
        val process: RunningProcess,
        val writer: OutputLogWriter,
        val lease: Sessions.Lease,
        initial: Exec,
        val limitsAtStart: Deferred<LimitEvents?>,
    ) {
        @Volatile
        var exec: Exec = initial

        @Volatile
        var canceled = false

        /** Set when this command's own cancel or timeout had to end the session: its outcome already says why. */
        @Volatile
        var endedItsSession = false

        @Volatile
        var stdinOpen = initial.stdin

        val session: Sessions.Session get() = lease.session

        @Volatile
        var pumps: List<Job> = emptyList()

        val progress = MutableStateFlow(Progress(0, truncated = false, finished = false))
        val done = CompletableDeferred<Exec>()
        val writeLock = Mutex()
        val stdinLock = Mutex()
    }

    private val running = ConcurrentHashMap<ExecId, Running>()

    // finished execs whose outcome could not be written: answered from here, so an exec never reads as running
    // on disk after it was reported finished, until [recordPending] gets them written.
    private val unrecorded = ConcurrentHashMap<ExecId, Exec>()

    // a pump blocks a thread for the whole life of its command, two per command; on a dispatcher of their own
    // they never take the threads every docker call and record write runs on. views of the io dispatcher grow
    // past its own limit.
    private val pumpThreads = Dispatchers.IO.limitedParallelism(config.maxSessions * config.limits.maxExecsPerSandbox * 2)

    // a write to stdin blocks for as long as the command does not read it, which may be its whole life.
    private val stdinThreads = Dispatchers.IO.limitedParallelism(config.maxSessions * config.limits.maxExecsPerSandbox)

    /**
     * Closes records a previous run left unfinished; their commands died with its sessions. One past the
     * output cap had its tail in memory only, which is why its record said so the moment it got there.
     */
    suspend fun recover(sandboxes: List<Sandbox>) {
        for (sandbox in sandboxes) {
            for (exec in store.execs(sandbox.id).filter { !it.finished }) {
                val file = store.outputFile(sandbox.id, exec.id)
                val end = withContext(Dispatchers.IO) { OutputLog.validEnd(file) }
                store.save(
                    exec.copy(
                        finishedAt = clock.now(),
                        outcome = ExecOutcome.Interrupted(StopReason.SERVER_RESTARTED),
                        outputEnd = end,
                    ),
                )
            }
        }
    }

    /**
     * Starts a command. It is registered before the sandbox's lock is let go, so a stop or a delete that
     * comes next finds it, and a sandbox being deleted starts nothing.
     */
    suspend fun start(id: SandboxId, request: ExecRequest, idempotencyKey: String?): Exec {
        val limits = config.limits
        idempotencyKey?.let { key -> requireValid(key.length in 1..MAX_KEY_CHARS) { "The idempotency key is 1-$MAX_KEY_CHARS characters" } }
        val timeout = request.timeout ?: config.defaults.execTimeout
        requireValid(timeout > Duration.ZERO && timeout <= limits.maxExecTimeout) {
            "timeoutSeconds is between 1 and ${limits.maxExecTimeout.inWholeSeconds}"
        }
        Metadata.requireEnv(request.env)
        val cwd = resolvePath(request.cwd ?: SandboxLayout.HOME)

        return sandboxes.withSandbox(id) {
            idempotencyKey?.let { key -> find(id, key)?.let { return@withSandbox it } }
            val active = running.values.count { it.exec.sandbox == id }
            if (active >= limits.maxExecsPerSandbox) throw RegolithError.Busy("Sandbox `$id` already runs $active commands")
            val exec = Exec(
                id = ExecId.random(),
                sandbox = id,
                command = request.command,
                cwd = cwd,
                env = request.env,
                timeout = timeout,
                stdin = request.stdin,
                idempotencyKey = idempotencyKey,
                startedAt = clock.now(),
            )
            prune(id)
            val lease = lease()

            try {
                // one step from the record to the follower: a command canceled out of in between would run on unseen.
                withContext(NonCancellable) { launch(exec, lease) }
            } catch (e: Exception) {
                lease.close()
                throw e
            }
        }
    }

    // the log is opened before the record is written and both go if the command does not start: a record left
    // behind would be an exec that never finishes, and a retry with its key would be handed it.
    private suspend fun launch(exec: Exec, lease: Sessions.Lease): Exec {
        val file = store.outputFile(exec.sandbox, exec.id)
        val out = withContext(Dispatchers.IO) {
            file.parent.createDirectories()
            BufferedOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
        }
        val writer = OutputLogWriter(out, config.limits.maxOutputBytes, TAIL_BYTES)
        val process = try {
            store.save(exec)
            // the sandbox's own variables are the command's alone: on the container they would reach the
            // server's helpers too, where one such as LD_PRELOAD decides what a helper does.
            runtime.exec(exec.sandbox, ExecSpec(exec.id, exec.command, exec.cwd, lease.session.env + exec.env, exec.stdin))
        } catch (e: Exception) {
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { out.close() }
                runCatching { store.deleteExec(exec.sandbox, exec.id) }
            }
            throw e
        }
        // read alongside the command rather than before it, so a start never waits on a counter.
        val limitsAtStart = scope.async { limitEventsOrNull(exec.sandbox) }
        val run = Running(process, writer, lease, exec, limitsAtStart)
        running[exec.id] = run
        scope.launch { supervise(run) { out.close() } }

        return exec
    }

    suspend fun get(sandbox: SandboxId, id: ExecId): Exec =
        running(sandbox, id)?.let(::view)
            ?: unrecorded[id]?.takeIf { it.sandbox == sandbox }
            ?: store.exec(sandbox, id)
            ?: throw RegolithError.NotFound("Exec `$id` does not exist in sandbox `$sandbox`")

    fun stdinOpen(id: ExecId): Boolean = running[id]?.stdinOpen ?: false

    /** Recent execs, newest first. */
    suspend fun list(sandbox: SandboxId): List<Exec> {
        val live = running.values.filter { it.exec.sandbox == sandbox }.associate { it.exec.id to view(it) } +
            unrecorded.values.filter { it.sandbox == sandbox }.associateBy { it.id }

        return (store.execs(sandbox).filter { it.id !in live } + live.values).sortedByDescending { it.startedAt }
    }

    /** Waits up to [wait] for the exec to finish and returns it either way. */
    suspend fun await(sandbox: SandboxId, id: ExecId, wait: Duration): Exec {
        val run = running(sandbox, id) ?: return get(sandbox, id)

        return withTimeoutOrNull(wait) { run.done.await() } ?: view(run)
    }

    /**
     * Reads frames from where [from] says. When nothing is available there yet and the exec still runs, waits
     * up to [wait] for more output or the end.
     */
    suspend fun read(sandbox: SandboxId, id: ExecId, from: ReadFrom, maxBytes: Int, wait: Duration): OutputSlice {
        val run = running(sandbox, id)
        val file = store.outputFile(sandbox, id)
        val offset = when (from) {
            is ReadFrom.Offset -> from.offset
            is ReadFrom.Tail -> tailOffset(run, sandbox, id, from.bytes)
        }
        val (exec, limit, finished) = if (run != null) {
            if (wait > Duration.ZERO) {
                withTimeoutOrNull(wait) { run.progress.first { it.end > offset || it.finished } }
            }
            val progress = run.progress.value
            Triple(view(run), progress.end, progress.finished)
        } else {
            val exec = get(sandbox, id)
            Triple(exec, exec.outputEnd, true)
        }
        val frames = try {
            withContext(Dispatchers.IO) { OutputLog.read(file, offset, limit, maxBytes) }
        } catch (_: FileNotFoundException) {
            // the sandbox was deleted, or the exec pruned, while this read waited.
            throw RegolithError.NotFound("Exec `$id` does not exist in sandbox `$sandbox`")
        }
        val next = frames.lastOrNull()?.end ?: offset
        val complete = finished && next == limit

        return OutputSlice(if (complete && run != null) run.done.await() else exec, frames, next, complete)
    }

    /**
     * Where a read starts that wants at most [bytes] of the log before its current end; see [OutputLog.tailStart].
     * The end is [run]'s, the one the read goes on to use: a command that finishes in between leaves the read a
     * limit no lower than this.
     */
    private suspend fun tailOffset(run: Running?, sandbox: SandboxId, id: ExecId, bytes: Long): Long {
        requireValid(bytes > 0) { "tailBytes must be positive" }
        val end = run?.progress?.value?.end ?: get(sandbox, id).outputEnd

        return withContext(Dispatchers.IO) { OutputLog.tailStart(store.outputFile(sandbox, id), end, bytes) }
    }

    suspend fun writeStdin(sandbox: SandboxId, id: ExecId, bytes: ByteArray, close: Boolean) {
        val run = running(sandbox, id)
        // one that never was is not found; one that ended has nothing to write to.
        if (run == null) get(sandbox, id)
        val stdin = run?.process?.stdin
        conflictUnless(run != null) { "Exec `$id` is not running" }
        conflictUnless(stdin != null) { "Exec `$id` was started without stdin" }
        run.stdinLock.withLock {
            conflictUnless(run.stdinOpen) { "The stdin of exec `$id` is already closed" }
            val written = withContext(stdinThreads) {
                try {
                    if (bytes.isNotEmpty()) {
                        stdin.write(bytes)
                        stdin.flush()
                    }
                    if (close) stdin.close()
                    true
                } catch (_: IOException) {
                    false
                }
            }
            conflictUnless(written) { "Exec `$id` no longer reads its stdin" }
            if (close) run.stdinOpen = false
        }
        run.lease.touch()
    }

    @OptIn(ExperimentalContracts::class)
    private inline fun conflictUnless(condition: Boolean, message: () -> String) {
        contract { returns() implies condition }
        if (!condition) throw RegolithError.Conflict(message())
    }

    /** Asks the exec to stop; returns at once, and canceling a finished exec changes nothing. */
    suspend fun cancel(sandbox: SandboxId, id: ExecId): Exec {
        val run = running(sandbox, id) ?: return get(sandbox, id)
        run.canceled = true
        scope.launch { terminate(run) }

        return view(run)
    }

    /**
     * Ends [session] if its container has exited under it — a process inside can end the idle entrypoint —
     * so the next use starts a fresh one instead of failing against a container that is gone.
     */
    suspend fun endIfExited(sandbox: SandboxId, session: Sessions.Session): Boolean {
        if (!exited(sandbox)) return false

        return endUnreachable(sandbox, session, StopReason.CONTAINER_EXITED)
    }

    private fun running(sandbox: SandboxId, id: ExecId): Running? = running[id]?.takeIf { it.exec.sandbox == sandbox }

    /**
     * Follows a command to its outcome and records it. Whatever goes wrong on the way, the command is let go
     * of, its log finished, and its lease closed: an exec that cannot be followed must not keep its session
     * busy forever.
     */
    private suspend fun supervise(run: Running, closeLog: () -> Unit) {
        var outcome: ExecOutcome? = null

        try {
            outcome = follow(run)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Following an exec failed: sandbox=[${run.exec.sandbox}] exec=[${run.exec.id}]" }
        } finally {
            val recorded = outcome ?: ExecOutcome.Interrupted(run.session.endReason ?: StopReason.UNRESPONSIVE)
            withContext(NonCancellable) { finish(run, recorded, closeLog) }
        }
    }

    private suspend fun follow(run: Running): ExecOutcome {
        val exec = run.exec
        val pumps = listOf(FrameKind.STDOUT to run.process.stdout, FrameKind.STDERR to run.process.stderr).map { (kind, stream) ->
            scope.launch(pumpThreads) { pump(run, kind, stream) }
        }
        run.pumps = pumps
        var timedOut = false
        val code = withTimeoutOrNull(exec.timeout) { run.process.awaitExit() } ?: run {
            timedOut = true
            terminate(run)
            withTimeoutOrNull(KILL_WAIT) { run.process.awaitExit() }
        }
        // both read when the command ends: a stop or a cancel that comes after it did not end it.
        var interruptedBy = run.session.endReason
        val canceled = run.canceled
        // a detached child inherits the pipes and can hold them open forever, so output gets a short
        // window to drain after the command itself has ended.
        withTimeoutOrNull(DRAIN) { pumps.joinAll() }
        run.process.detach()
        pumps.joinAll()

        // one that was canceled or timed out already says why, even when ending it took the container down.
        val failed = code != null && code != 0 && interruptedBy == null && !canceled && !timedOut
        val limitsAtEnd = if (failed) limitEventsOrNull(exec.sandbox) else null
        // whoever ended a session that failed — this command, a neighbor that saw it first, or the sweep — the
        // reason is the same; one stopped for another reason since took its container with it, not this command.
        if (failed) interruptedBy = endIfSessionFailed(run, checkNotNull(code), limitsAtEnd)?.takeIf { it in SESSION_FAILURES }
        if (run.endedItsSession) interruptedBy = null

        return when {
            interruptedBy != null -> ExecOutcome.Interrupted(interruptedBy)
            canceled -> ExecOutcome.Canceled
            timedOut || code == null -> ExecOutcome.TimedOut
            code == 0 -> ExecOutcome.Exited(0)
            else -> ExecOutcome.Exited(code, exitCause(run, limitsAtEnd))
        }
    }

    private suspend fun finish(run: Running, outcome: ExecOutcome, closeLog: () -> Unit) {
        val exec = run.exec
        var done = exec

        try {
            run.process.detach()
            // detached, the pipes are closed and the pumps end; the log is finished only after their last frame.
            withTimeoutOrNull(DRAIN) { run.pumps.joinAll() }
            val (end, truncated) = run.writeLock.withLock {
                try {
                    run.writer.finish()
                } catch (e: IOException) {
                    log.error(e) { "Finishing the output log failed: exec=[${exec.id}]" }
                }
                runCatching { closeLog() }
                run.writer.end to run.writer.truncated
            }
            done = exec.copy(finishedAt = clock.now(), outcome = outcome, outputEnd = end, outputTruncated = truncated)
            run.stdinOpen = false
            try {
                store.save(done)
            } catch (e: Exception) {
                unrecorded[exec.id] = done
                throw e
            }
        } catch (e: Exception) {
            log.error(e) { "Recording an exec's outcome failed; it is tried again: exec=[${exec.id}]" }
        } finally {
            // the lease goes first: whoever sees the exec finished must also find its session idle.
            running.remove(exec.id)
            run.lease.close()
            run.exec = done
            run.done.complete(done)
            run.progress.value = Progress(run.writer.end, run.writer.truncated, finished = true)
            log.info { "Exec finished: sandbox=[${exec.sandbox}] exec=[${exec.id}] outcome=[$outcome]" }
        }
    }

    /** Suspends until no command is running and every outcome there is has been recorded, or tried. */
    suspend fun awaitIdle() {
        for (run in running.values) run.done.await()
    }

    /**
     * Writes the outcomes that could not be written when their commands ended; the sweep calls it. One whose
     * sandbox is gone meanwhile has nowhere to go, and the store drops it.
     */
    suspend fun recordPending() {
        for (exec in unrecorded.values) {
            try {
                store.save(exec)
                unrecorded.remove(exec.id)
            } catch (e: IOException) {
                log.warn { "An exec's outcome still cannot be recorded: exec=[${exec.id}] ${e.message}" }
            }
        }
    }

    /**
     * A failed command may not have failed at all: its session may have. A container that is gone ended
     * the session, and one in which not even the limit counters could be read, before or after, with
     * nothing else of the caller's running, has leftovers holding its pids limit — no command will start
     * there until the session is ended. A busy session is left alone: what fills it may be a real build.
     * Returns why the session failed, when it did, whoever ends it.
     */
    private suspend fun endIfSessionFailed(run: Running, code: Int, limitsAtEnd: LimitEvents?): StopReason? {
        val sandbox = run.exec.sandbox
        val session = run.session
        val reason = when {
            exited(sandbox, patient = code > SIGNALED) -> StopReason.CONTAINER_EXITED
            limitsAtEnd == null && run.limitsAtStart.await() == null &&
                running.values.none { it !== run && it.session === session } -> StopReason.UNRESPONSIVE
            else -> return null
        }
        // decided without the lock: work that came in since, which holds a lease of its own, keeps the session.
        val stopped = endUnreachable(sandbox, session, reason) { reason == StopReason.CONTAINER_EXITED || it.leases.value <= 1 }

        return if (stopped) reason else session.endReason
    }

    /**
     * The limit that explains a failed command, if one bit while it ran. Concurrent commands in one session
     * share the counters, so each failure that overlapped the event reports it — for all of them the session
     * was out of memory or processes.
     */
    private suspend fun exitCause(run: Running, after: LimitEvents?): ExitCause? {
        val before = run.limitsAtStart.await() ?: return null
        after ?: return null

        return when {
            after.oomKills > before.oomKills -> ExitCause.OOM_KILLED
            after.forksRefused > before.forksRefused -> ExitCause.PIDS_LIMITED
            else -> null
        }
    }

    private suspend fun limitEventsOrNull(sandbox: SandboxId): LimitEvents? = try {
        runtime.limitEvents(sandbox)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(e) { "Reading limit events failed: sandbox=[$sandbox]" }
        null
    }

    /**
     * Copies one stream into the log. A log that cannot be written any more does not stop the reading: a
     * pipe nobody reads would stall the command, so the rest is drained and the log drops it.
     */
    private suspend fun pump(run: Running, kind: FrameKind, stream: InputStream) {
        val buffer = ByteArray(READ_CHUNK)

        try {
            while (true) {
                val count = runInterruptible { stream.read(buffer) }
                if (count < 0) break
                record(run, kind, buffer, count)
            }
        } catch (_: IOException) {
            // the stream was closed by detach; whatever arrived before that is already recorded.
        }
    }

    private suspend fun record(run: Running, kind: FrameKind, buffer: ByteArray, count: Int) = run.writeLock.withLock {
        val whole = !run.writer.truncated

        try {
            run.writer.append(kind, buffer, count)
        } catch (e: IOException) {
            log.error(e) { "Writing output failed, the rest is dropped: exec=[${run.exec.id}]" }
        }
        run.progress.value = Progress(run.writer.end, run.writer.truncated, finished = false)
        if (whole && run.writer.truncated) recordTruncated(run)
    }

    // from here the newest output is in memory only, so a server that dies leaves a log that ends early: the
    // record says so now, since nothing could tell afterward. under the log's lock, ahead of the final record.
    private suspend fun recordTruncated(run: Running) {
        try {
            store.save(run.exec.copy(outputTruncated = true))
        } catch (e: IOException) {
            log.warn { "Recording that output was cut failed: exec=[${run.exec.id}] ${e.message}" }
        }
    }

    /**
     * Signals the exec's processes, then kills them after the grace period. The signal is a script run inside
     * the session, so when even that cannot start — its pids limit full, or its container gone — the
     * processes are out of reach, and ending the session is the only way left to stop them.
     *
     * A command that ends within the grace period may leave descendants that did not, so the kill still comes,
     * after the exec is done: nothing waits for it. A command that survives the kill shed the marker it is
     * found by, and is let go of: the session's end is what stops it.
     */
    private suspend fun terminate(run: Running) {
        val exec = run.exec

        if (signal(exec, Signal.TERM)) {
            if (withTimeoutOrNull(GRACE) { run.process.awaitExit() } != null) {
                scope.launch {
                    delay(GRACE)
                    if (sandboxes.holds(exec.sandbox, run.session) && !signal(exec, Signal.KILL)) endOutOfReach(run)
                }
                return
            }
            if (signal(exec, Signal.KILL)) {
                if (withTimeoutOrNull(KILL_WAIT) { run.process.awaitExit() } == null) run.process.detach()
                return
            }
        }
        run.endedItsSession = true
        endOutOfReach(run)
    }

    private suspend fun endOutOfReach(run: Running) {
        val sandbox = run.exec.sandbox
        endUnreachable(sandbox, run.session, if (exited(sandbox)) StopReason.CONTAINER_EXITED else StopReason.UNRESPONSIVE)
    }

    private suspend fun signal(exec: Exec, signal: Signal): Boolean = try {
        runtime.signal(exec.sandbox, exec.id, signal)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(e) { "SIG$signal failed: exec=[${exec.id}]" }
        false
    }

    /** Stops a session the server can no longer reach; only that session, so one started since is untouched. */
    private suspend fun endUnreachable(
        sandbox: SandboxId,
        session: Sessions.Session,
        reason: StopReason,
        condition: (Sessions.Session) -> Boolean = { true },
    ): Boolean {
        val stopped = sandboxes.stopSession(sandbox, session, reason, condition)
        if (stopped) log.warn { "Session ended, unreachable: sandbox=[$sandbox] reason=[$reason]" }

        return stopped
    }

    /**
     * Whether the session's container is gone. [patient] asks a running one again for a moment: a command
     * killed by a signal can end just before the container it took down is seen to stop — one that ends
     * the idle process with `pkill` takes its own shell with it — and would pass for its own failure.
     */
    private suspend fun exited(sandbox: SandboxId, patient: Boolean = false): Boolean {
        repeat(if (patient) EXIT_CHECKS else 1) { check ->
            if (check > 0) delay(EXIT_CHECK_INTERVAL)
            if (stopped(sandbox)) return true
        }

        return false
    }

    /** A check that fails answers no: doubt never ends a session. */
    private suspend fun stopped(sandbox: SandboxId): Boolean = try {
        !runtime.isRunning(sandbox)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(e) { "Checking the session container failed: sandbox=[$sandbox]" }
        false
    }

    private suspend fun find(sandbox: SandboxId, key: String): Exec? =
        running.values.firstOrNull { it.exec.sandbox == sandbox && it.exec.idempotencyKey == key }?.let(::view)
            ?: unrecorded.values.firstOrNull { it.sandbox == sandbox && it.idempotencyKey == key }
            ?: store.execs(sandbox).firstOrNull { it.idempotencyKey == key }

    private suspend fun prune(sandbox: SandboxId) {
        val finished = store.execs(sandbox).filter { it.finished }.sortedByDescending { it.startedAt }
        for (old in finished.drop(config.limits.execsRetained)) store.deleteExec(sandbox, old.id)
    }

    private fun view(run: Running): Exec {
        val progress = run.progress.value

        return run.exec.copy(outputEnd = progress.end, outputTruncated = progress.truncated)
    }

    private companion object {
        val log = KotlinLogging.logger {}
        const val MAX_KEY_CHARS = 128
        const val READ_CHUNK = 16 * 1024
        const val TAIL_BYTES = 256 * 1024
        val GRACE = 5.seconds
        val KILL_WAIT = 5.seconds

        /** The ends of a session that are the session's own failure, which takes its commands with it. */
        val SESSION_FAILURES = setOf(StopReason.CONTAINER_EXITED, StopReason.UNRESPONSIVE)
        val DRAIN = 2.seconds

        // an exit status above this is 128 and the signal that killed the process.
        const val SIGNALED = 128

        // measured: the daemon reports such a container stopped within 200 ms of the command's end.
        const val EXIT_CHECKS = 11
        val EXIT_CHECK_INTERVAL = 100.milliseconds
    }
}

/** Resolves a sandbox path: relative paths start at the home, and a NUL can never reach a command. */
fun resolvePath(raw: String): String {
    requireValid(raw.isNotBlank()) { "The path is empty" }
    requireValid(raw.length <= MAX_PATH_CHARS) { "The path is longer than $MAX_PATH_CHARS characters" }
    requireValid('\u0000' !in raw) { "The path contains NUL" }
    val absolute = if (raw.startsWith('/')) raw else "${SandboxLayout.HOME}/$raw"

    val parts = absolute.split('/').filter { it.isNotEmpty() && it != "." }
    // a slash at the end asks for what a symlink leads to rather than for the link.
    val directory = parts.isNotEmpty() && (absolute.endsWith("/") || absolute.endsWith("/."))

    // `//` and `/.` name nothing of their own. `..` stays: after a symlink it is not where the text says, and
    // only the sandbox knows.
    return parts.joinToString("/", prefix = "/", postfix = if (directory) "/" else "")
}

private const val MAX_PATH_CHARS = 4096
