package io.reified.regolith.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.reified.regolith.server.app.CpuGuard
import io.reified.regolith.server.app.Execs
import io.reified.regolith.server.app.Health
import io.reified.regolith.server.app.NetworkGuard
import io.reified.regolith.server.app.OrphanHomes
import io.reified.regolith.server.app.OrphanSites
import io.reified.regolith.server.app.SandboxFiles
import io.reified.regolith.server.app.SitePublishing
import io.reified.regolith.server.app.Sandboxes
import io.reified.regolith.server.app.Services
import io.reified.regolith.server.app.Sessions
import io.reified.regolith.server.app.StorageGuard
import io.reified.regolith.server.app.Sweeper
import io.reified.regolith.server.app.every
import io.reified.regolith.server.config.ServerConfig
import io.reified.regolith.server.docker.ContainerSpec
import io.reified.regolith.server.docker.DockerCli
import io.reified.regolith.server.docker.DockerRuntime
import io.reified.regolith.server.docker.Helpers
import io.reified.regolith.server.docker.HomeDisks
import io.reified.regolith.server.docker.HostFirewall
import io.reified.regolith.egress.runEgress
import io.reified.regolith.pages.PagesConfig
import io.reified.regolith.pages.runPages
import io.reified.regolith.server.domain.StopReason
import io.reified.regolith.server.ports.SandboxRuntime
import io.reified.regolith.server.http.regolithApi
import io.reified.regolith.server.publish.PagesPublisher
import io.reified.regolith.server.ops.Doctor
import io.reified.regolith.server.store.FileStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger {}

/** How long a shutdown waits for the commands it ended to be recorded. */
private val SETTLE = 15.seconds

private const val USAGE = """usage: server [serve | pages | doctor | orphans [adopt | delete]]

  serve            run the control plane API (the default)
  pages            run the public role: serve published sites and take in releases
  doctor           check this host against every startup precondition, changing nothing
  orphans          list homes and sites no sandbox record claims, beside a running server or not
  orphans adopt    give each orphaned home a record again, keeping its files
  orphans delete   delete orphaned homes with their files, and take orphaned sites down
  orphans delete all
                   the same on a state directory that records no sandbox at all
  egress ...       the egress proxy behind domain rules, which the server runs itself

Adopting and deleting take the state lock, so they need the server stopped; the rest do not.

Each role reads its own REGOLITH_* variables; see docs/configuration.md."""

fun main(args: Array<String>) {
    // the proxy takes options of its own, so it is told apart by its first word alone.
    if (args.firstOrNull() == "egress") exitProcess(runEgress(args.drop(1)))

    when (args.toList()) {
        emptyList<String>(), listOf("serve") -> serve(serverConfig())
        listOf("pages") -> runPages(configured("pages") { PagesConfig.fromEnvironment() })
        listOf("doctor") -> exitProcess(doctor(serverConfig()))
        listOf("orphans") -> exitProcess(listOrphans(serverConfig()))
        listOf("orphans", "adopt") -> exitProcess(resolveOrphans(serverConfig(), adopt = true))
        listOf("orphans", "delete") -> exitProcess(resolveOrphans(serverConfig(), adopt = false))
        listOf("orphans", "delete", "all") -> exitProcess(resolveOrphans(serverConfig(), adopt = false, all = true))
        else -> {
            System.err.println(USAGE)
            exitProcess(2)
        }
    }
}

private fun serverConfig(): ServerConfig = configured("the server") { ServerConfig.fromEnvironment() }

/** Reads one role's configuration; an invalid value stops the process instead of starting half of it. */
private fun <T> configured(role: String, read: () -> T): T = try {
    read()
} catch (e: IllegalStateException) {
    log.error { "Invalid configuration for $role: ${e.message}" }
    exitProcess(2)
}

/** Everything the application is made of, built once, by hand, in dependency order. */
private class Application(val config: ServerConfig, val store: FileStateStore) {
    val version = ServerConfig::class.java.`package`?.implementationVersion ?: "dev"
    val clock = Clock.System
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val health = Health()
    val docker = DockerCli(config.docker)
    val runtime = DockerRuntime(docker, ContainerSpec(config.namespace, config.shell, config.homeReadBps, config.homeWriteBps))
    val helpers = Helpers(runBlocking { Helpers.resolveImage(docker, config.helperImage) }, config.namespace)
    val homes = HomeDisks(docker, helpers, config.namespace, config.stateDir, reserveMb = config.minFreeMb)
    val enforcer = HostFirewall(docker, helpers, config.namespace, config.blockedCidrs)
    val sessions = Sessions(runtime, homes, enforcer, health, clock, config.maxSessions, config.images)
    // optional: without a pages role configured, the publish endpoints answer `not_implemented`.
    val publisher = config.pagesUrl?.let { PagesPublisher(it, checkNotNull(config.pagesToken)) }
    val sandboxes = Sandboxes(store, sessions, homes, publisher, config, clock)
    val execs = Execs(store, sandboxes, runtime, config, clock, scope)
    val files = SandboxFiles(sandboxes, runtime, config)
    val orphans = OrphanHomes(sandboxes, homes, store)
    val orphanSites = OrphanSites(publisher)
    val sites = SitePublishing(sandboxes, runtime, config, publisher, health, clock)
}

/*
 * startup runs its preconditions before the api listens, and any failure among them exits instead of
 * serving sandboxes without a network floor, bounded homes, or records for every home.
 */
private fun serve(config: ServerConfig) {
    log.info { "Regolith starting: namespace=[${config.namespace}]" }
    val app = open(config)
    val networkGuard = NetworkGuard(app.runtime, app.enforcer, app.sandboxes, app.sessions, app.health)
    val storageGuard = StorageGuard(app.homes, app.health, config.minFreeMb * 1024 * 1024)
    val sweeper = Sweeper(app.sandboxes, app.sessions, app.execs, app.sites, app.clock)
    val cpuGuard = CpuGuard(app.sessions, app.runtime, app.clock, config.limits.unattendedCpu, app.sandboxes::stopIfIdle)

    startOrExit(app) {
        app.sandboxes.load()
        // ahead of anything that touches a container: a server started by mistake on an empty state directory
        // finds another's homes here, and must not have ended that one's sessions by then.
        app.orphans.requireNone()
        app.execs.recover(app.sandboxes.all())
        app.sites.recover()
        val network = app.runtime.initialize()
        app.homes.recover()
        app.orphans.dropUnfinished()
        networkGuard.install(network)
        storageGuard.tick()
    }

    app.scope.every(15.seconds, "lifecycle sweep") { sweeper.tick() }
    app.scope.every(10.seconds, "storage guard") { storageGuard.tick() }
    app.scope.every(5.minutes, "network guard") { networkGuard.tick() }
    app.scope.every(10.seconds, "egress watch") { networkGuard.watchProxy() }
    app.scope.every(30.seconds, "cpu guard") { cpuGuard.tick() }
    app.scope.launch { prefetch(app.runtime, config.images.allowed) }

    val services = Services(config, app.version, app.health, app.sandboxes, app.sessions, app.execs, app.files, app.sites)
    val server = embeddedServer(CIO, port = config.port, host = config.bind) { regolithApi(services) }
    Runtime.getRuntime().addShutdownHook(
        Thread {
            log.info { "Regolith stopping" }
            server.stop(gracePeriodMillis = 1_000, timeoutMillis = 5_000)
            runBlocking {
                app.sandboxes.stopAll(StopReason.SERVER_RESTARTED)
                // the commands that ended with their sessions write how before the state is let go of.
                withTimeoutOrNull(SETTLE) { app.execs.awaitIdle() }
                app.scope.coroutineContext.job.cancelAndJoin()
            }
            app.store.close()
        },
    )
    log.info { "Regolith serving: version=[${app.version}] port=[${config.port}]" }
    server.start(wait = true)
}

/**
 * Pulls what a session may start on, one image at a time, while the API already serves. A session
 * start would pull the image itself, but it holds the server's session capacity while it does, so an
 * upgrade that changed the images would make every sandbox wait for a download in turn.
 */
private suspend fun prefetch(runtime: SandboxRuntime, images: List<String>) {
    for (image in images) {
        try {
            runtime.pull(image)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn { "Image not pulled, the first session that needs it will pull it: image=[$image] ${e.message}" }
        }
    }
}

private fun doctor(config: ServerConfig): Int {
    val checks = runBlocking { Doctor(config, DockerCli(config.docker)).run() }
    println(Doctor.render(checks))

    return Doctor.exitCode(checks)
}


/**
 * Lists orphaned homes and sites the way `doctor` reads them — records off disk, no state lock — so an
 * operator can look while a server is serving rather than stopping one to find out whether it needs to.
 */
private fun listOrphans(config: ServerConfig): Int = try {
    runBlocking {
        val docker = DockerCli(config.docker)
        val helpers = Helpers(Helpers.resolveImage(docker, config.helperImage), config.namespace)
        val homes = HomeDisks(docker, helpers, config.namespace, config.stateDir, reserveMb = config.minFreeMb)
        val recorded = FileStateStore.recorded(config.stateDir)
        val known = (recorded.map { it.id } + FileStateStore.unfinished(config.stateDir).filter { it.snapshot == null }.map { it.sandbox }).toSet()
        val found = homes.list().filterNot { it in known }.sortedBy { it.value }
        val unrecognized = homes.unrecognized().sorted()
        val sites = config.pagesUrl?.let { url ->
            PagesPublisher(url, checkNotNull(config.pagesToken)).use { OrphanSites(it).find(recorded.mapNotNull { it.site?.label?.value }.toSet()) }
        }.orEmpty()

        if (found.isEmpty() && unrecognized.isEmpty() && sites.isEmpty()) println("no orphaned homes or sites")
        found.forEach { println("orphan   $it  ${homes.sizeMb(it) ?: "?"} MB") }
        // nothing here can adopt or delete these: only an operator knows what they held.
        unrecognized.forEach { println("unknown  $it  (no sandbox id; remove with docker volume rm)") }
        sites.forEach { println("site     $it  (served by the pages role, claimed by no sandbox)") }
    }
    0
} catch (e: Exception) {
    System.err.println(e.message)
    1
}

/**
 * Adopts or deletes orphaned homes and takes orphaned sites down, which writes records: it takes the lock the
 * server holds. That lock is the state directory's, though, and a wrong directory has one of its own, where
 * every home there is looks orphaned: so nothing is done while sessions of the namespace run, and deleting
 * everything has to be asked for by that name.
 */
private fun resolveOrphans(config: ServerConfig, adopt: Boolean, all: Boolean = false): Int {
    val app = open(config)

    return try {
        runBlocking {
            app.sandboxes.load()
            val running = app.runtime.leftovers()
            check(running == 0) {
                "$running sessions of namespace `${config.namespace}` are running: stop the server they belong to, or remove what a killed one left " +
                    "with `docker rm --force \$(docker ps --all --quiet --filter label=${ContainerSpec.LABEL_PREFIX}.namespace=${config.namespace})`"
            }
            if (adopt) {
                app.orphans.adopt().forEach { println("adopted  ${it.id}  ${it.resources.homeMb} MB") }
                return@runBlocking
            }
            val claimed = app.sandboxes.all().mapNotNull { it.site?.label?.value }.toSet()
            check(all || app.sandboxes.all().isNotEmpty() || (app.orphans.find().isEmpty() && app.orphanSites.find(claimed).isEmpty())) {
                "${config.stateDir} records no sandbox, so every home of this namespace would be deleted and every site taken down. If that is the " +
                    "right state directory and its records are gone for good, run `orphans delete all`; `orphans adopt` keeps the files instead"
            }
            app.orphans.delete().forEach { println("deleted  $it") }
            app.orphanSites.delete(claimed).forEach { println("taken down  $it") }
        }
        0
    } catch (e: Exception) {
        System.err.println(e.message)
        1
    } finally {
        app.scope.cancel()
        app.store.close()
    }
}

private fun open(config: ServerConfig): Application {
    val store = try {
        FileStateStore.open(config.stateDir, config.namespace)
    } catch (e: IllegalStateException) {
        log.error { "Cannot open the state directory: ${e.message}" }
        exitProcess(1)
    }

    return try {
        Application(config, store)
    } catch (e: Exception) {
        log.error(e) { "Regolith refuses to start" }
        store.close()
        exitProcess(1)
    }
}

private fun startOrExit(app: Application, preconditions: suspend () -> Unit) {
    try {
        runBlocking { preconditions() }
    } catch (e: Exception) {
        log.error(e) { "Regolith refuses to start" }
        app.store.close()
        exitProcess(1)
    }
}
