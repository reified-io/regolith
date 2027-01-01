package io.reified.regolith.server.docker

import io.reified.regolith.server.domain.ExecCommand
import io.reified.regolith.server.domain.ExecId
import io.reified.regolith.server.domain.ImagePolicy
import io.reified.regolith.server.domain.Lifecycle
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.Resources
import io.reified.regolith.server.domain.Sandbox
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.ports.ExecSpec
import io.reified.regolith.server.ports.HomeMount
import io.reified.regolith.server.ports.Signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class ContainerSpecTest {
    private val spec = ContainerSpec("regolith", "/bin/bash", homeReadBps = "100mb", homeWriteBps = "50mb")
    private val name = SandboxId.random()
    private val sandbox = Sandbox(
        id = name,
        alias = null,
        imagePolicy = ImagePolicy.Default,
        resources = Resources(0.5, 768, 4096),
        network = NetworkPolicy.Public,
        lifecycle = Lifecycle(15.minutes, 1.days, 14.days),
        env = mapOf("GREETING" to "hello world"),
        labels = emptyMap(),
        createdAt = Instant.fromEpochSeconds(0),
        lastUsedAt = Instant.fromEpochSeconds(0),
    )

    private fun List<String>.valueAfter(flag: String): List<String> = indices.filter { this[it] == flag }.map { this[it + 1] }

    @Test
    fun `a session runs unprivileged, bounded and idle until its first exec`() {
        val args = spec.run(sandbox, HomeMount("regolith-$name-home"), "example/sandbox:1")

        assertEquals(listOf("1000:1000"), args.valueAfter("--user"))
        assertEquals(listOf("ALL"), args.valueAfter("--cap-drop"))
        assertEquals(listOf("no-new-privileges"), args.valueAfter("--security-opt"))
        assertTrue("--read-only" in args && "--init" in args)
        assertEquals(listOf("768m"), args.valueAfter("--memory"))
        assertEquals(listOf("768m"), args.valueAfter("--memory-swap"))
        assertEquals(listOf("0.50"), args.valueAfter("--cpus"))
        assertEquals(listOf("regolith-sandboxes"), args.valueAfter("--network"))
        assertEquals(listOf("type=volume,src=regolith-$name-home,dst=/home/sandbox"), args.valueAfter("--mount"))
        // the server's helpers run in this container too, and would take a variable such as LD_PRELOAD from it.
        assertTrue(args.valueAfter("--env").none { it.startsWith("GREETING") }, "the caller's environment belongs to its commands")
        assertEquals(listOf("example/sandbox:1", "infinity"), args.takeLast(2))
        assertTrue(args.none { "docker.sock" in it || it == "--privileged" || it == "--cap-add" })
        assertEquals(listOf("net.ipv6.conf.all.disable_ipv6=1", "net.ipv6.conf.default.disable_ipv6=1"), args.valueAfter("--sysctl"))
        assertEquals(listOf("1.1.1.1", "9.9.9.9"), args.valueAfter("--dns"))
        assertEquals(listOf("."), args.valueAfter("--dns-search"), "the host's search domain stays the host's")
    }

    // the daemon would read as root: a snapshot comes from a process the sandbox user runs, and no other way
    @Test
    fun `a snapshot leaves the session as a tar stream written by the sandbox user`() {
        val args = spec.archiveOut(name, "/home/sandbox/dist", "t1")

        assertEquals("exec", args.first())
        assertEquals(listOf("1000:1000"), args.valueAfter("--user"))
        assertEquals(listOf("tar", "-C", "/home/sandbox/dist", "-cf", "-", "."), args.takeLast(6))
        assertTrue(args.none { it == "cp" })
    }

    @Test
    fun `a session carries its own bounds, which free and nproc cannot show it`() {
        val args = spec.run(sandbox, HomeMount("regolith-$name-home"), "example/sandbox:1")
        val env = args.valueAfter("--env")

        assertTrue("REGOLITH_MEMORY_MB=768" in env, env.toString())
        assertTrue("REGOLITH_CPUS=0.50" in env, env.toString())
        assertTrue("REGOLITH_HOME_MB=4096" in env, env.toString())
        assertTrue(env.none { it.startsWith("REGOLITH_TOKEN") || it.startsWith("REGOLITH_URL") }, env.toString())
    }

    @Test
    fun `a none sandbox starts on the network it is detached from, so it can be attached later`() {
        val args = spec.run(sandbox.copy(network = NetworkPolicy.None), HomeMount("regolith-$name-home", "/dev/loop7"), "example/sandbox:1")

        // docker refuses to connect a container started in its own `none` mode to anything afterward.
        assertEquals(listOf("regolith-sandboxes"), args.valueAfter("--network"))
        assertEquals(listOf("1.1.1.1", "9.9.9.9"), args.valueAfter("--dns"))
        assertEquals(listOf("."), args.valueAfter("--dns-search"))
        assertEquals(listOf("/dev/loop7:100mb"), args.valueAfter("--device-read-bps"))
        assertEquals(listOf("/dev/loop7:50mb"), args.valueAfter("--device-write-bps"))
    }

    @Test
    fun `an exec carries its marker and never goes through a server-side shell`() {
        val id = ExecId.random()
        val script = "echo \"\$HOME\"; rm -rf /tmp/x"
        val args = spec.exec(name, ExecSpec(id, ExecCommand.Shell(script), "/home/sandbox/app", emptyMap(), stdin = false))

        assertEquals(listOf("regolith-$name", "/bin/bash", "-c", script), args.takeLast(4))
        assertTrue("REGOLITH_EXEC_ID=$id" in args.valueAfter("--env"))
        assertTrue("--interactive" !in args)
        assertEquals(listOf("/home/sandbox/app"), args.valueAfter("--workdir"))
    }

    @Test
    fun `a signal finds processes by marker, with the id passed as an argument`() {
        val id = ExecId.random()
        val args = spec.signal(name, id, Signal.KILL)

        assertEquals(listOf("REGOLITH_EXEC_ID=$id", "KILL"), args.takeLast(2))
    }

    // the sandbox images put a directory of the home first on the path, and a command can write there
    @Test
    fun `a helper runs the image's own tools, never ones a command left on the path`() {
        val helpers = listOf(
            spec.stat(name, "/home/sandbox/a"),
            spec.list(name, "/home/sandbox"),
            spec.read(name, "/home/sandbox/a", "t1"),
            spec.write(name, "/home/sandbox/a", ".tmp", "t1"),
            spec.move(name, "/home/sandbox/a", ".tmp"),
            spec.delete(name, "/home/sandbox/a", recursive = false, directory = false),
            spec.tree(name, "/home/sandbox/dist"),
            spec.archiveOut(name, "/home/sandbox/dist", "t1"),
            spec.archiveIn(name, "/home/sandbox/dist", "t1"),
            spec.killTransfer(name, "t1"),
            spec.cpuStat(name),
            spec.limitEvents(name),
            spec.signal(name, ExecId.random(), Signal.TERM),
        )

        for (args in helpers) {
            assertEquals(
                listOf("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"),
                args.valueAfter("--env").filterNot { it == "REGOLITH_TRANSFER_ID=t1" },
                args.toString(),
            )
        }
        val command = spec.exec(name, ExecSpec(ExecId.random(), ExecCommand.Shell("ls"), "/home/sandbox", emptyMap(), stdin = false))
        assertTrue(command.valueAfter("--env").none { it.startsWith("PATH=") }, "a caller's command keeps the sandbox's own path")
    }

    @Test
    fun `a path is always an argument, never part of a script`() {
        val path = "/home/sandbox/\$(reboot); ls"
        assertEquals(path, spec.write(name, path, ".tmp", "t1").takeLast(2).first())
        // dd takes the path inside one argument of its own, still never through a shell.
        val read = spec.read(name, path, "t1")
        assertTrue("if=$path" in read && "/bin/sh" !in read, read.toString())
        assertEquals(path, spec.delete(name, path, recursive = true, directory = true).last())
    }
}
