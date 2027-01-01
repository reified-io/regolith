package io.reified.regolith.server.docker

import io.github.oshai.kotlinlogging.KotlinLogging
import io.reified.regolith.server.domain.RegolithError
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SnapshotId
import io.reified.regolith.server.ports.HomeMount
import io.reified.regolith.server.ports.HomeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * [HomeStore] as one preallocated ext4 image per sandbox.
 *
 * Two Docker volumes per home: `<ns>-<sandbox>-disk` holds the image and is only ever seen by the home disk
 * helper, which attaches it to a loop device; `<ns>-<sandbox>-home` is a local-driver volume of that device,
 * which the daemon itself mounts when a session starts. A full home stops at its own size, in the kernel,
 * whatever fills it. Snapshots are sparse copies of the image in the same disk volume, so deleting a home
 * deletes them with it.
 */
class HomeDisks(
    private val docker: DockerCli,
    private val helpers: Helpers,
    private val namespace: String,
    private val stateDir: Path,
    private val reserveMb: Long,
) : HomeStore {

    private val namespaceLabel = "${ContainerSpec.LABEL_PREFIX}.namespace=$namespace"

    // the helper checks for room and then takes it under a lock of one home's volume, so homes made, grown or
    // copied side by side would each see the same free space and together eat into the reserve. each therefore
    // keeps back, beside the reserve, what the others are taking right now: stricter while they run, never looser.
    private val allocating = AtomicLong()

    override suspend fun recover() {
        val mounts = volumes(ROLE_MOUNT)
        if (mounts.isNotEmpty()) docker.run(listOf("volume", "rm", "--force") + mounts)
        val disks = volumes(ROLE_DISK)
        for (disk in disks) helper(disk, "release")
        log.info { "Home attachments recovered: disks=[${disks.size}]" }
    }

    override suspend fun open(sandbox: SandboxId, sizeMb: Int): HomeMount {
        val disk = diskVolume(sandbox)
        val home = homeVolume(sandbox)
        // a mount volume only names a device, which may be stale after a restart; it is always recreated. one
        // that stays would be handed back by the create below, naming a device that is another home by now.
        docker.run(listOf("volume", "rm", "--force", home)).requireOk("Removing stale home mount volume $home")

        createDisk(sandbox)
        val device = allocating(sizeMb.toLong()) { reserve -> helper(disk, "prepare", sizeMb.toString(), reserve.toString()) }
        check(LOOP_DEVICE.matches(device)) { "The home disk helper returned `$device` instead of a loop device" }
        docker.run(
            listOf(
                "volume", "create",
                "--label", namespaceLabel, "--label", "$ROLE_LABEL=$ROLE_MOUNT",
                "--driver", "local",
                "--opt", "type=ext4",
                "--opt", "device=$device",
                "--opt", "o=rw,nosuid,nodev,nodiscard",
                home,
            ),
        ).requireOk("Creating home mount volume $home")
        // docker answers a create for a name that exists with the volume there is, whatever was asked for.
        val named = docker.run(listOf("volume", "inspect", "--format", "{{index .Options \"device\"}}", home)).requireOk("Inspecting $home").text.trim()
        check(named == device) { "Volume $home names `$named` instead of the home's device $device" }

        return HomeMount(home, device)
    }

    override suspend fun snapshot(sandbox: SandboxId, snapshot: SnapshotId): Long {
        val disk = diskVolume(sandbox)
        requireOwned(disk, ROLE_DISK)
        val bytes = allocating(sizeMb(sandbox)?.toLong() ?: 0) { reserve ->
            helper(disk, "snapshot", snapshot.value, reserve.toString(), timeout = COPY_TIMEOUT)
        }

        return checkNotNull(bytes.toLongOrNull()) { "The home disk helper returned `$bytes` instead of a size" }
    }

    // a copy is as large as the home the snapshot was taken of, not the home there is now: a restore shrinks it.
    override suspend fun restore(sandbox: SandboxId, snapshot: SnapshotId, sizeMb: Int) {
        val disk = diskVolume(sandbox)
        requireOwned(disk, ROLE_DISK)
        allocating(sizeMb.toLong()) { reserve -> helper(disk, "restore", snapshot.value, reserve.toString(), timeout = COPY_TIMEOUT) }
    }

    override suspend fun clone(source: SandboxId, snapshot: SnapshotId, target: SandboxId, sizeMb: Int) {
        val from = diskVolume(source)
        requireOwned(from, ROLE_DISK)
        createDisk(target)
        allocating(sizeMb.toLong()) { reserve ->
            helper(diskVolume(target), "clone", snapshot.value, reserve.toString(), source = from, timeout = COPY_TIMEOUT)
        }
    }

    override suspend fun deleteSnapshot(sandbox: SandboxId, snapshot: SnapshotId) {
        val disk = diskVolume(sandbox)
        if (!exists(disk)) return
        requireOwned(disk, ROLE_DISK)
        helper(disk, "drop", snapshot.value)
    }

    override suspend fun close(sandbox: SandboxId) {
        val disk = diskVolume(sandbox)
        docker.run(listOf("volume", "rm", "--force", homeVolume(sandbox)))
        if (exists(disk)) helper(disk, "release")
    }

    override suspend fun destroy(sandbox: SandboxId) {
        close(sandbox)
        val disk = diskVolume(sandbox)

        if (exists(disk)) {
            requireOwned(disk, ROLE_DISK)
            docker.run(listOf("volume", "rm", disk)).requireOk("Deleting home disk volume $disk")
        }
    }

    override suspend fun hostFreeBytes(): Long = withContext(Dispatchers.IO) { Files.getFileStore(stateDir).usableSpace }

    override suspend fun list(): List<SandboxId> = volumes(ROLE_DISK).mapNotNull(::sandboxOf)

    override suspend fun unrecognized(): List<String> = volumes(ROLE_DISK).filter { sandboxOf(it) == null }

    override suspend fun sizeMb(sandbox: SandboxId): Int? {
        val disk = diskVolume(sandbox)
        if (!exists(disk)) return null
        requireOwned(disk, ROLE_DISK)
        val bytes = helper(disk, "size").toLongOrNull() ?: return null

        return (bytes / (1024 * 1024)).toInt()
    }

    private suspend fun createDisk(sandbox: SandboxId) {
        val disk = diskVolume(sandbox)

        if (!exists(disk)) {
            docker.run(
                listOf(
                    "volume", "create",
                    "--label", namespaceLabel, "--label", "$ROLE_LABEL=$ROLE_DISK", "--label", "${ContainerSpec.LABEL_PREFIX}.sandbox=$sandbox",
                    disk,
                ),
            )
                .requireOk("Creating home disk volume $disk")
        }

        requireOwned(disk, ROLE_DISK)
    }

    private suspend fun helper(disk: String, vararg args: String, source: String? = null, timeout: Duration = HELPER_TIMEOUT): String {
        val result = docker.run(helpers.homeDisk(disk, *args, source = source), timeout = timeout)

        if (!result.ok && "not enough host space" in result.stderr) {
            val what = if (args.first() == "prepare") "this home" else "a copy of this home"
            throw RegolithError.Unavailable("The host has no room for $what")
        }
        if (!result.ok && "attached to a session" in result.stderr) {
            throw RegolithError.Busy("The home is in use by a session")
        }

        return result.requireOk("Home disk helper ${args.first()} on $disk").text.trim()
    }

    /** Runs a helper that takes up to [mb] of host space, with the reserve it must keep counting what others take now. */
    private suspend fun <T> allocating(mb: Long, block: suspend (reserveMb: Long) -> T): T {
        val others = allocating.getAndAdd(mb)

        try {
            return block(reserveMb + others)
        } finally {
            allocating.addAndGet(-mb)
        }
    }

    /** Only docker saying there is none means there is none: a home is never forgotten because a check failed. */
    private suspend fun exists(volume: String): Boolean {
        val result = docker.run(listOf("volume", "inspect", volume))
        if (!result.ok && "no such volume" in result.stderr.lowercase()) return false
        result.requireOk("Inspecting volume $volume")

        return true
    }

    /** Refuses to touch a volume this namespace did not create: a sandbox collision must never destroy a stranger's data. */
    private suspend fun requireOwned(volume: String, role: String) {
        val labels = docker.run(
            listOf("volume", "inspect", "--format", "{{index .Labels \"${ContainerSpec.LABEL_PREFIX}.namespace\"}} {{index .Labels \"$ROLE_LABEL\"}} {{.Driver}}", volume),
        ).requireOk("Inspecting volume $volume").text.trim()
        check(labels == "$namespace $role local") { "Volume $volume does not belong to this server: $labels" }
    }

    private suspend fun volumes(role: String): List<String> =
        docker.run(listOf("volume", "ls", "--quiet", "--filter", "label=$namespaceLabel", "--filter", "label=$ROLE_LABEL=$role"))
            .requireOk("Listing $role volumes").text.lines().filter { it.isNotBlank() }

    private fun sandboxOf(volume: String): SandboxId? =
        runCatching { SandboxId.parse(volume.removePrefix("$namespace-").removeSuffix("-disk")) }.getOrNull()

    private fun diskVolume(sandbox: SandboxId) = "$namespace-$sandbox-disk"

    private fun homeVolume(sandbox: SandboxId) = "$namespace-$sandbox-home"

    private companion object {
        val log = KotlinLogging.logger {}
        const val ROLE_LABEL = "${ContainerSpec.LABEL_PREFIX}.role"
        const val ROLE_DISK = "home-disk"
        const val ROLE_MOUNT = "home-mount"
        val LOOP_DEVICE = Regex("/dev/loop[0-9]+")
        val HELPER_TIMEOUT = 2.minutes

        // a copy runs at the speed of the disk, and a home can be as large as the server allows.
        val COPY_TIMEOUT = 30.minutes
    }
}
