package io.reified.regolith.server.docker

import io.reified.regolith.server.domain.DomainRule
import io.reified.regolith.server.domain.NetworkPolicy
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.ports.SandboxNetwork
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The firewall's failure paths, over a docker that is a script: it keeps the last ruleset applied, plays the
 * probes and the egress proxy, and fails or falls silent when a file tells it to.
 */
class HostFirewallTest {
    private val dir: Path = Files.createTempDirectory("regolith-firewall")
    private val rules = dir.resolve("rules")
    private val docker = dir.resolve("docker").also {
        it.writeText(
            """
            #!/bin/bash
            cd "$dir"
            case " $* " in
              *" egress --listen "*)
                echo started >> proxies; echo @ready
                while read -r line; do
                  [[ -e deaf ]] && continue
                  seq="${'$'}{line#*\"seq\":}"; echo "@ack ${'$'}{seq%%,*}"
                done ;;
              *" rm --force test-egress "*) echo removed >> proxies ;;
              *"/firewall.sh "*" backend "*) echo iptables-nft ;;
              *"/firewall.sh "*" addresses "*) echo 192.0.2.10 ;;
              *"/firewall.sh "*" gateways "*) ;;
              *"/firewall.sh "*" apply "*) [[ -e broken ]] && { echo "no helper" >&2; exit 1; }; cat > rules; cksum rules ;;
              *"/firewall.sh "*" check "*) cksum rules ;;
              *" inspect --format "*) echo 172.30.0.2 ;;
              *"/dev/tcp/1.1.1.1/"*) ;;
              *"control="*) echo egress ;;
              *"code="*) echo refused; echo allowed ;;
              *" --entrypoint nc "*" --user=60531"*|*" --user=60531"*" --entrypoint nc "*) exit 1 ;;
            esac
            """.trimIndent().replace("\$dir", dir.toString()),
        )
        it.toFile().setExecutable(true)
    }
    private val firewall = DockerCli(docker.toString()).let { HostFirewall(it, Helpers("image", "test"), "test", emptyList()) }
    private val network = SandboxNetwork("test-sandboxes", "br-test", "172.30.0.0/16", "172.30.0.1")
    private val domains = NetworkPolicy.Allowlist(emptyList(), listOf(DomainRule.parse("files.example.com")))

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun told(name: String) = dir.resolve(name).createFile()

    private fun allows(address: String) = "-s $address/32 -g" in rules.readText()

    // the policy was forgotten and its rules were not, so every later try found nothing to do.
    @Test
    fun `a release that failed is made good by the next one, and is drift until then`() = runBlocking {
        val id = SandboxId.random()
        firewall.install(network)
        firewall.apply(id, "172.30.0.5", NetworkPolicy.Public)
        assertTrue(allows("172.30.0.5"))

        val broken = told("broken")
        assertFailsWith<IllegalStateException> { firewall.release(id) }
        assertFalse(firewall.verifyAndRepair(), "the address is still allowed, and the check saw nothing wrong")
        broken.deleteIfExists()

        firewall.release(id)
        assertFalse(allows("172.30.0.5"))
        assertTrue(firewall.verifyAndRepair())
    }

    // docker gives an address again at once, and the session that had it may not be known to be over.
    @Test
    fun `an address given again keeps nothing of the sandbox that had it`() = runBlocking {
        val (dead, next) = SandboxId.random() to SandboxId.random()
        firewall.install(network)
        firewall.apply(dead, "172.30.0.8", NetworkPolicy.Public)
        firewall.apply(next, "172.30.0.8", domains)
        // the one that had it has died, and may be asked for a change before anyone knows.
        assertFailsWith<IllegalStateException> { firewall.change(dead, NetworkPolicy.Public) }
        firewall.change(next, domains)
        assertTrue("-g" in rules.readText() && allows("172.30.0.8"))

        firewall.release(next)

        assertFalse(allows("172.30.0.8"), "the policy of the sandbox before came back")
    }

    @Test
    fun `a proxy that stopped reading cannot hold a change forever`() = runBlocking<Unit> {
        val proxy = EgressProcess(ProcessBuilder("bash", "-c", "echo @ready; exec sleep 120").start())
        proxy.awaitReady()
        // more than the pipe between them holds.
        val refused = List(20_000) { "10.0.0.0/8" }

        val blocked = withTimeout(30.seconds) { runCatching { proxy.push(refused, emptyMap()) } }

        assertTrue(blocked.isFailure)
        assertFalse(proxy.alive)
    }

    @Test
    fun `a proxy that takes no table is replaced, and keeps no sandbox without domains from starting`() = runBlocking {
        firewall.install(network)
        val deaf = told("deaf")

        firewall.apply(SandboxId.random(), "172.30.0.6", NetworkPolicy.Public)
        assertTrue(allows("172.30.0.6"))
        assertEquals("removed", dir.resolve("proxies").readText().trim().lines().last(), "the deaf proxy went on by the table it had")

        deaf.deleteIfExists()
        firewall.apply(SandboxId.random(), "172.30.0.7", domains)
        assertEquals("started", dir.resolve("proxies").readText().trim().lines().last())
        assertTrue(dir.resolve("rules").exists() && allows("172.30.0.7"))
    }
}
