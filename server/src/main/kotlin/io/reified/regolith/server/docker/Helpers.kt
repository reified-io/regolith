package io.reified.regolith.server.docker

import java.io.IOException
import kotlin.io.path.Path
import kotlin.io.path.readLines

/**
 * Short-lived trusted containers that do what the server itself must not: change the host's firewall
 * and attach loop devices. Each runs one fixed script from [image] with only the capability that
 * script needs, no network unless the script works on the host's, and no mount but its own. None
 * runs the image's health check, which asks for a server that a helper is not.
 */
class Helpers(private val image: String, private val namespace: String) {
    private val label = "${ContainerSpec.LABEL_PREFIX}.namespace=$namespace"

    /**
     * The firewall helper. With [lock], the host's own xtables lock is shared with it: the legacy backend
     * replaces a whole table at a time, and two writers that do not take turns lose each other's rules.
     */
    fun firewall(vararg args: String, lock: Boolean = false): List<String> = listOf(
        "run", "--rm", "--interactive", "--pull=never", "--no-healthcheck",
        "--label", label,
        "--network=host",
        "--read-only",
        // bash keeps a large here-string in a file, and the legacy backend will not even list without a lock file.
        "--tmpfs", "/tmp:size=16m", "--tmpfs", "/run:size=1m",
        "--cap-drop=ALL", "--cap-add=NET_ADMIN", "--cap-add=NET_RAW",
        "--security-opt=no-new-privileges",
        "--pids-limit=64", "--memory=128m",
    ) + (if (lock) listOf("--mount", "type=bind,src=$XTABLES_LOCK,dst=$XTABLES_LOCK") else emptyList()) + listOf(
        "--entrypoint", "$SCRIPTS/firewall.sh",
        image,
    ) + args

    /** The home disk helper on [diskVolume]; a clone also sees [source], another home's backing volume, read-only. */
    fun homeDisk(diskVolume: String, vararg args: String, source: String? = null): List<String> = listOf(
        "run", "--rm", "--pull=never", "--no-healthcheck",
        "--label", label,
        "--network=none",
        "--read-only",
        "--tmpfs", "/tmp:size=16m",
        "--cap-drop=ALL", "--cap-add=SYS_ADMIN", "--cap-add=MKNOD",
        "--security-opt=no-new-privileges",
        "--pids-limit=32", "--memory=256m", "--memory-swap=256m",
        // loop devices are created on demand, so the helper needs the daemon's own /dev to see new nodes.
        "--device-cgroup-rule", "b 7:* rwm",
        "--device", "/dev/loop-control",
        "--mount", "type=bind,src=/dev,dst=/dev",
        "--mount", "type=volume,src=$diskVolume,dst=/storage",
    ) + listOfNotNull(source?.let { "--mount" }, source?.let { "type=volume,src=$it,dst=/source,readonly" }) + listOf(
        "--entrypoint", "$SCRIPTS/homedisk.sh",
        image,
    ) + args

    /** Asks the home disk helper for a free loop device, without any disk: a read-only check. */
    fun homeDiskProbe(): List<String> = listOf(
        "run", "--rm", "--pull=never", "--no-healthcheck",
        "--label", label,
        "--network=none",
        "--read-only",
        "--cap-drop=ALL", "--cap-add=SYS_ADMIN", "--cap-add=MKNOD",
        "--security-opt=no-new-privileges",
        "--pids-limit=16", "--memory=64m",
        "--device-cgroup-rule", "b 7:* rwm",
        "--device", "/dev/loop-control",
        "--mount", "type=bind,src=/dev,dst=/dev",
        "--entrypoint", "$SCRIPTS/homedisk.sh",
        image, "probe",
    )

    /**
     * The egress proxy: the server's own program in the host's network namespace, as its own uid with no
     * capability, listening on the sandbox gateway. It is attached to the server's stdin and outlives it
     * by nothing: when the server goes, its stdin ends and so does it.
     */
    fun egress(name: String, gateway: String): List<String> = listOf(
        "run", "--rm", "--interactive", "--pull=never", "--no-healthcheck",
        "--name", name,
        "--label", label,
        "--network=host",
        "--read-only",
        "--tmpfs", "/tmp:size=16m",
        "--user=${EgressListener.UID}:${EgressListener.UID}",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--pids-limit=256", "--memory=256m", "--memory-swap=256m",
        "--log-driver=none",
        "--env", "JAVA_OPTS=-Xmx96m -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -XX:-UsePerfData -XX:TieredStopAtLevel=1 -Dkotlin-logging.logStartupMessage=false",
        "--entrypoint", "/opt/regolith/bin/server",
        image, "egress",
        "--listen", gateway,
        "--http", EgressListener.HTTP_PORT.toString(),
        "--tls", EgressListener.TLS_PORT.toString(),
        "--dns", EgressListener.DNS_PORT.toString(),
        "--resolvers", PublicResolvers.addresses.joinToString(",") { "$it:53" },
    )

    /** Whether [address]:[port] answers from the host's own network namespace as the egress proxy's uid. */
    fun egressReach(address: String, port: Int): List<String> = listOf(
        "run", "--rm", "--pull=never", "--no-healthcheck",
        "--label", label,
        "--network=host",
        "--read-only",
        "--user=${EgressListener.UID}:${EgressListener.UID}",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--pids-limit=16", "--memory=64m",
        "--entrypoint", "nc",
        image, "-z", "-w", "2", address, port.toString(),
    )

    /** Whether [address]:[port] answers from the host's own network namespace; a connection only. */
    fun hostReach(address: String, port: Int): List<String> = listOf(
        "run", "--rm", "--pull=never", "--no-healthcheck",
        "--label", label,
        "--network=host",
        "--read-only",
        "--user=65534:65534",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--pids-limit=16", "--memory=64m",
        "--entrypoint", "nc",
        image, "-z", "-w", "2", address, port.toString(),
    )

    /** A listener on the host's side of the bridge, for the network probe to fail to reach. */
    fun controlListener(name: String, address: String, port: Int): List<String> = listOf(
        "run", "--detach", "--rm", "--pull=never", "--no-healthcheck",
        "--name", name,
        "--label", label,
        "--network=host",
        "--read-only",
        "--user=65534:65534",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--pids-limit=16", "--memory=64m",
        // bounded like the probe: a server killed in the middle of a proof cleans nothing up, and a
        // listener with no end would hold its port in the host's namespace until docker restarted.
        "--entrypoint", "timeout",
        image, LIFETIME_SECONDS.toString(), "nc", "-l", "-k", address, port.toString(),
    )

    /**
     * A throwaway sandbox-shaped container on the sandbox network, confined like a real session. It idles, or
     * listens on [listen] to be the neighbor another probe must not reach.
     */
    fun probe(name: String, network: String, listen: Int? = null): List<String> = listOf(
        "run", "--detach", "--rm", "--pull=never", "--no-healthcheck",
        "--name", name,
        "--label", label,
        "--network", network,
        "--dns", PublicResolvers.addresses[0], "--dns", PublicResolvers.addresses[1],
        "--sysctl", "net.ipv6.conf.all.disable_ipv6=1",
        "--sysctl", "net.ipv6.conf.default.disable_ipv6=1",
        "--read-only",
        "--user=1000:1000",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--pids-limit=64", "--memory=128m",
        "--entrypoint", "timeout",
        image, LIFETIME_SECONDS.toString(),
    ) + (listen?.let { listOf("nc", "-l", "-k", it.toString()) } ?: listOf("sleep", "infinity"))

    companion object {
        private val CONTAINER_ID = Regex("/containers/([0-9a-f]{64})/")

        const val SCRIPTS = "/opt/regolith/scripts"
        private const val XTABLES_LOCK = "/run/xtables.lock"
        const val LIFETIME_SECONDS = 600

        /**
         * The image helpers run: [configured] when set, otherwise the image of the container this server
         * runs in, read from its own mount table. Resolved to an image id, so a retagged image cannot change
         * what a helper runs.
         */
        suspend fun resolveImage(docker: DockerCli, configured: String?): String {
            val reference = configured ?: ownImage(docker)
                ?: error("REGOLITH_HELPER_IMAGE is required when the server does not run in a container it can inspect")

            return docker.run(listOf("image", "inspect", "--format", "{{.Id}}", reference))
                .requireOk("Resolving the helper image $reference").text.trim()
        }

        private suspend fun ownImage(docker: DockerCli): String? {
            val mounts = try {
                Path("/proc/self/mountinfo").readLines()
            } catch (_: IOException) {
                emptyList()
            }
            val container = mounts.firstNotNullOfOrNull { CONTAINER_ID.find(it)?.groupValues?.get(1) } ?: return null

            return docker.run(listOf("inspect", "--format", "{{.Image}}", container)).takeIf { it.ok }?.text?.trim()
        }
    }
}
