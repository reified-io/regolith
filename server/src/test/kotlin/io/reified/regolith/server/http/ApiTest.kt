package io.reified.regolith.server.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.reified.regolith.protocol.ErrorBody
import io.reified.regolith.protocol.PROBLEM_JSON
import io.reified.regolith.protocol.RegolithJson
import io.reified.regolith.protocol.CreateSandboxRequest
import io.reified.regolith.protocol.ErrorCodes
import io.reified.regolith.protocol.ExecRequest
import io.reified.regolith.protocol.ExecStatus
import io.reified.regolith.protocol.HealthStatus
import io.reified.regolith.protocol.ImageMode
import io.reified.regolith.protocol.ImagePolicy
import io.reified.regolith.protocol.NetworkAllow
import io.reified.regolith.protocol.NetworkMode
import io.reified.regolith.protocol.NetworkPolicy
import io.reified.regolith.protocol.OutcomeType
import io.reified.regolith.protocol.PROTOCOL_VERSION
import io.reified.regolith.protocol.Resources
import io.reified.regolith.protocol.ResourcesSpec
import io.reified.regolith.protocol.OutputKind
import io.reified.regolith.protocol.SandboxState
import io.reified.regolith.protocol.SnapshotSource
import io.reified.regolith.protocol.UpdateSandboxRequest
import io.reified.regolith.sdk.RegolithException
import io.reified.regolith.server.app.Health
import io.reified.regolith.server.domain.SandboxId
import io.reified.regolith.server.domain.SnapshotId
import io.reified.regolith.server.support.FakeHomes
import io.reified.regolith.server.support.TEST_TOKEN
import io.reified.regolith.server.support.apiTest
import kotlinx.coroutines.flow.toList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.reified.regolith.server.domain.NetworkPolicy as DomainPolicy
import kotlin.time.Duration.Companion.days

private const val FULL_REPOSITORY = "ghcr.io/example/sandbox-full"
private const val FULL_IMAGE = "$FULL_REPOSITORY:3.1"

class ApiTest {
    @Test
    fun `health is public while everything else needs the token`() = apiTest { _, client ->
        assertEquals(HealthStatus.OK, client.health().status)
        assertEquals(HttpStatusCode.Unauthorized, createClient {}.get("/v1/info").status)
        val wrong = createClient {}.get("/v1/info") { header(HttpHeaders.Authorization, "Bearer not-$TEST_TOKEN") }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertEquals(PROBLEM_JSON, wrong.contentType()?.withoutParameters()?.toString())
        val problem = RegolithJson.lenient.decodeFromString(ErrorBody.serializer(), wrong.bodyAsText())
        assertEquals(ErrorBody("urn:regolith:error:unauthorized", "Unauthorized", 401, "A valid bearer token is required", ErrorCodes.UNAUTHORIZED), problem)
        assertEquals(PROTOCOL_VERSION, client.info().protocol)
    }

    @Test
    fun `a directory is published and its address comes back`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("demo")
        server.runtime.place(SandboxId.parse(sandbox.id), "/home/sandbox/site/index.html", "<h1>hi</h1>")

        val published = sandbox.publish("site")
        val site = server.siteOf(SandboxId.parse(sandbox.id))
        assertEquals("https://$site.example.test", published.url)
        assertEquals(1, published.files)
        assertTrue(published.hasIndex)
        assertEquals("<h1>hi</h1>", server.publisher.published.getValue(site)["index.html"])

        assertEquals(true, client.info().publishing)
        assertEquals(server.clock.now() + client.info().defaults.siteDays.days, published.until)
        val until = server.clock.now() + 90.days
        assertEquals(until, sandbox.setSiteTerm(until).until)
        assertEquals(published.release, sandbox.siteOrNull()?.release)
        assertEquals(until, sandbox.siteOrNull()?.until)
        assertTrue(sandbox.unpublish())
        assertNull(sandbox.siteOrNull())
        assertFalse(sandbox.unpublish(), "taking down a site that is not there is not a failure")

        // a site taken down is gone: publishing again is a new site, at an address of its own
        val again = sandbox.publish("site")
        assertNotEquals(published.url, again.url)
        assertFalse(sandbox.id in again.url || "demo" in again.url, "the address gives the sandbox away")
    }

    @Test
    fun `llms txt is served without a token and names every endpoint group`() = apiTest { _, _ ->
        val response = createClient {}.get("/llms.txt")
        val body = response.bodyAsText()

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(body.startsWith("# Regolith"))
        listOf("POST /v1/sandboxes", "POST /v1/sandboxes/{id}/execs", "/output?offset", "/files/content", "application/problem+json").forEach {
            assertTrue(it in body, "llms.txt does not mention $it")
        }
    }

    @Test
    fun `an alias creates a sandbox once and then finds it again`() = apiTest { _, client ->
        val created = client.getOrCreate("user-23", CreateSandboxRequest(labels = mapOf("team" to "research"))).get()
        val again = client.getOrCreate("user-23", CreateSandboxRequest(labels = mapOf("team" to "design"))).get()

        assertEquals(created.id, again.id)
        assertEquals(created.createdAt, again.createdAt)
        assertEquals("research", again.labels["team"])
        assertEquals(SandboxState.STOPPED, again.state)
        assertEquals("user-23", again.alias)
        assertEquals(created.id, client.byAlias("user-23")?.id)
        assertNull(client.byAlias("nobody"))
        assertEquals(listOf(created.id), client.sandboxes(labels = mapOf("team" to "research")).sandboxes.map { it.id })
    }

    @Test
    fun `an alias belongs to one sandbox at a time`() = apiTest { _, client ->
        val held = client.getOrCreate("shared-alias")
        val other = client.create()

        val taken = assertFailsWith<RegolithException> { other.update(UpdateSandboxRequest(alias = "shared-alias")) }

        assertEquals(ErrorCodes.INVALID_REQUEST, taken.code)
        assertEquals(held.id, client.byAlias("shared-alias")?.id)
        assertNull(other.get().alias)

        // moving one leaves the sandbox it came from with no alias to be found by
        held.update(UpdateSandboxRequest(alias = "moved"))
        other.update(UpdateSandboxRequest(alias = "shared-alias"))

        assertEquals(other.id, client.byAlias("shared-alias")?.id)
        assertEquals(held.id, client.byAlias("moved")?.id)
    }

    @Test
    fun `new resources apply from the next session, and a home only grows`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("growing")
        val id = SandboxId.parse(sandbox.id)
        sandbox.start()

        val raised = sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(cpus = 2.0, memoryMb = 2048, homeMb = 8192)))

        assertEquals(Resources(2.0, 2048, 8192), raised.resources)
        // the running session keeps what it started with
        assertEquals(Resources(1.0, 1024, 4096), server.runtime.startedWith.getValue(id).toWire())
        sandbox.stop()
        sandbox.start()
        assertEquals(Resources(2.0, 2048, 8192), server.runtime.startedWith.getValue(id).toWire())
        assertEquals(8192, server.homes.disks.getValue(id))

        // memory may go down again; the home may not, and a limit still holds
        assertEquals(1024, sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(memoryMb = 1024))).resources.memoryMb)
        val shrink = assertFailsWith<RegolithException> { sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(homeMb = 4096))) }
        assertEquals(ErrorCodes.INVALID_REQUEST, shrink.code)
        val tooBig = assertFailsWith<RegolithException> { sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(homeMb = 32768))) }
        assertEquals(ErrorCodes.INVALID_REQUEST, tooBig.code)

        // the floor is the home on disk, not the record: a size the next session has not grown it to yet may be taken back
        sandbox.stop()
        assertEquals(12288, sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(homeMb = 12288))).resources.homeMb)
        assertEquals(8192, sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(homeMb = 8192))).resources.homeMb)
        val below = assertFailsWith<RegolithException> { sandbox.update(UpdateSandboxRequest(resources = ResourcesSpec(homeMb = 4096))) }
        assertEquals(ErrorCodes.INVALID_REQUEST, below.code)
    }

    @Test
    fun `a sandbox follows the server image, or the one it pins`() = apiTest(
        mapOf("REGOLITH_ALLOWED_IMAGES" to FULL_IMAGE),
    ) { server, client ->
        val default = server.config.images.default
        val sandbox = client.getOrCreate("user-23")
        val created = sandbox.get()

        assertEquals(ImagePolicy(ImageMode.DEFAULT), created.imagePolicy)
        assertEquals(default, created.image)
        assertEquals(default, sandbox.start().session?.image)
        assertEquals(default, server.runtime.startedOn[SandboxId.parse(sandbox.id)])

        // a pin applies from the next session; the running one keeps the image it started on.
        val pinned = sandbox.update(UpdateSandboxRequest(imagePolicy = ImagePolicy(ImageMode.PIN, FULL_IMAGE)))
        assertEquals(FULL_IMAGE, pinned.image)
        assertEquals(default, pinned.session?.image)
        sandbox.stop()
        assertEquals(FULL_IMAGE, sandbox.start().session?.image)

        val tracking = client.getOrCreate("user-24", CreateSandboxRequest(imagePolicy = ImagePolicy(ImageMode.TRACK, FULL_REPOSITORY))).get()
        assertEquals(FULL_IMAGE, tracking.image)
    }

    @Test
    fun `an image this server does not offer is refused`() = apiTest { _, client ->
        val refused = listOf(ImagePolicy(ImageMode.PIN, FULL_IMAGE), ImagePolicy(ImageMode.TRACK, FULL_REPOSITORY), ImagePolicy(ImageMode.TRACK))

        refused.forEachIndexed { index, policy ->
            val failure = assertFailsWith<RegolithException> { client.getOrCreate("user-2$index", CreateSandboxRequest(imagePolicy = policy)) }
            assertEquals(ErrorCodes.INVALID_REQUEST, failure.code, "$policy was not refused")
        }
    }

    @Test
    fun `malformed ids and misspelled fields are refused`() = apiTest { _, client ->
        val badId = createClient {}.get("/v1/sandboxes/not-an-id") { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") }
        assertEquals(HttpStatusCode.BadRequest, badId.status)

        val typo = createClient {}.post("/v1/sandboxes") {
            header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN")
            contentType(ContentType.Application.Json)
            setBody("""{"imag":"x"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, typo.status)
        assertTrue(ErrorCodes.INVALID_REQUEST in typo.bodyAsText())

        val sandbox = client.getOrCreate("both")
        val both = assertFailsWith<RegolithException> { sandbox.run(ExecRequest(shell = "echo x", argv = listOf("echo"))) }
        assertEquals(ErrorCodes.INVALID_REQUEST, both.code)
    }

    @Test
    fun `run returns both streams and the exit code`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("runner")
        val result = sandbox.run("echo one; err two; echo three; exit 3")

        assertEquals(3, result.exitCode)
        assertEquals("one\nthree\n", result.stdout)
        assertEquals("two\n", result.stderr)
        // the two pipes are read independently, so only the order within each stream is promised.
        assertEquals(setOf("one", "two", "three"), result.combined.lines().filter { it.isNotEmpty() }.toSet())
    }

    @Test
    fun `a start that waits answers with the outcome and the output of a short command`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("one-trip")

        val page = sandbox.startExec(ExecRequest(shell = "echo done; exit 4"), waitSeconds = 10)

        assertTrue(page.complete)
        assertEquals(ExecStatus.FINISHED, page.exec.status)
        assertEquals(4, page.exec.outcome?.exitCode)
        assertEquals(listOf("done\n"), page.frames.map { it.text })
    }

    @Test
    fun `a start without a wait answers at once, with a page that is not complete`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("no-wait")

        val page = sandbox.startExec(ExecRequest(shell = "sleep"), waitSeconds = 0)

        assertFalse(page.complete)
        assertEquals(ExecStatus.RUNNING, page.exec.status)
        sandbox.exec(page.exec.id).cancel()
    }

    @Test
    fun `the tail of the output starts at a frame near the end`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("tail")
        val exec = sandbox.startExec(ExecRequest(shell = "echo first; bytes 40000; echo last"))
        exec.await()

        val tail = exec.readTail(bytes = 100)

        assertEquals(listOf("last\n"), tail.frames.map { it.text })
        assertTrue(tail.complete)
        assertFailsWith<IllegalArgumentException> { exec.readTail(bytes = 0) }
    }

    @Test
    fun `output resumes from the end of any frame`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("resume")
        val exec = sandbox.startExec(ExecRequest(shell = "echo a; echo b; echo c"))
        val all = exec.output().toList()
        val rest = exec.output(fromOffset = all.first().end).toList()

        assertEquals(listOf("a\n", "b\n", "c\n"), all.map { it.text })
        assertTrue(all.all { it.kind == OutputKind.STDOUT })
        assertEquals(all.drop(1), rest)
    }

    @Test
    fun `one page of output keeps to its bound and says where the next one starts`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("pages")
        val exec = sandbox.startExec(ExecRequest(shell = "bytes 40000"))
        exec.await()

        // however small the bound, a page carries a frame, or a reader could never move past a large one.
        val first = exec.readOutput(maxBytes = 1)
        val rest = exec.readOutput(offset = first.nextOffset)

        assertEquals(1, first.frames.size)
        assertFalse(first.complete)
        assertTrue(rest.complete)
        assertEquals(40000, (first.frames + rest.frames).sumOf { it.text.length })
    }

    // a client that follows a running command needed a second request for its status after every page
    @Test
    fun `every page of output carries the exec it came from`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("state-on-page")
        val exec = sandbox.startExec(ExecRequest(shell = "bytes 40000"))
        exec.await()

        val first = exec.readOutput(maxBytes = 1)
        val rest = exec.readOutput(offset = first.nextOffset)

        assertEquals(exec.id, first.exec.id)
        assertEquals(ExecStatus.FINISHED, rest.exec.status)
        assertEquals(0, rest.exec.outcome?.exitCode)
        assertEquals(rest.nextOffset, rest.exec.outputEnd)
    }

    // the whole of a read a caller works to a deadline for: output, where to resume, and how it ended
    @Test
    fun `a budgeted read stops at the end of the output and reports the exec with it`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("budgeted")
        val running = sandbox.startExec(ExecRequest(shell = "sleep"))

        val nothing = running.readWithin(budget = Duration.ZERO, maxChars = 1024)

        assertEquals("", nothing.text)
        assertFalse(nothing.complete)
        assertEquals(ExecStatus.RUNNING, nothing.exec.status)
        running.cancel()

        val done = sandbox.startExec(ExecRequest(shell = "bytes 40000"))
        // a page carries a whole frame whatever the bound, so this stops asking at 100 rather than cutting
        val bounded = done.readWithin(budget = 5.seconds, maxChars = 100)
        val onward = done.readWithin(offset = bounded.nextOffset, budget = 5.seconds, maxChars = 100_000)

        assertTrue(bounded.text.isNotEmpty() && bounded.text.length < 40_000)
        assertFalse(bounded.complete)
        assertEquals(40_000, bounded.text.length + onward.text.length)
        assertTrue(onward.complete)
        assertEquals(ExecStatus.FINISHED, onward.exec.status)
    }

    @Test
    fun `a read that does not wait answers with what is recorded now`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("pages")
        val exec = sandbox.startExec(ExecRequest(shell = "sleep"))

        val page = exec.readOutput()

        assertTrue(page.frames.isEmpty())
        assertFalse(page.complete)
        exec.cancel()
    }

    @Test
    fun `a timeout, a cancel and a stop each end a command with their own outcome`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("endings")

        assertEquals(OutcomeType.TIMED_OUT, sandbox.run(ExecRequest(shell = "sleep", timeoutSeconds = 1)).info.outcome?.type)

        val canceled = sandbox.startExec(ExecRequest(shell = "sleep"))
        canceled.cancel()
        assertEquals(OutcomeType.CANCELED, canceled.await().outcome?.type)

        val stopped = sandbox.startExec(ExecRequest(shell = "sleep"))
        sandbox.stop()
        val outcome = stopped.await().outcome
        assertEquals(OutcomeType.INTERRUPTED, outcome?.type)
        assertEquals("stopped", outcome?.reason)
        assertEquals("stopped", sandbox.get().lastSessionEnd?.reason)
    }

    @Test
    fun `a command killed for memory says so, a plain failure does not`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("limits")

        val oom = sandbox.run("oom").info.outcome
        assertEquals(137, oom?.exitCode)
        assertEquals("oom_killed", oom?.reason)
        val plain = sandbox.run("exit 3").info.outcome
        assertEquals(3, plain?.exitCode)
        assertEquals(null, plain?.reason)
    }

    @Test
    fun `an idempotency key returns the exec the first attempt started`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("retry")
        val first = sandbox.startExec(ExecRequest(shell = "echo once"), idempotencyKey = "attempt-1")
        val second = sandbox.startExec(ExecRequest(shell = "echo once"), idempotencyKey = "attempt-1")

        assertEquals(first.id, second.id)
        assertEquals(1, sandbox.execs().size)
    }

    @Test
    fun `stdin reaches the command`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("stdin")
        val exec = sandbox.startExec(ExecRequest(shell = "cat", stdin = true))
        exec.writeStdin("hello ".encodeToByteArray())
        exec.writeStdin("world".encodeToByteArray(), close = true)

        assertEquals("hello world", exec.output().toList().joinToString("") { it.text })
        assertEquals(0, exec.await().outcome?.exitCode)
    }

    @Test
    fun `files round trip through the session`() = apiTest { _, client ->
        val files = client.getOrCreate("files").files
        files.write("notes/today.txt", "remember the milk")

        assertEquals("remember the milk", files.readText("notes/today.txt"))
        assertEquals(listOf("today.txt"), files.list("notes").entries.map { it.name })
        assertEquals(17, files.stat("/home/sandbox/notes/today.txt").size)
        files.delete("notes/today.txt")
        assertEquals(ErrorCodes.NOT_FOUND, assertFailsWith<RegolithException> { files.stat("notes/today.txt") }.code)
    }

    @Test
    fun `a file read keeps to the reader's bound, refusing a larger file before sending any of it`() = apiTest { _, client ->
        val files = client.getOrCreate("files").files
        files.write("notes/today.txt", "remember the milk")

        assertEquals("remember the milk", files.readText("notes/today.txt", maxBytes = 17))
        val refused = assertFailsWith<RegolithException> { files.read("notes/today.txt", maxBytes = 16) }
        assertEquals(ErrorCodes.PAYLOAD_TOO_LARGE, refused.code)
        assertEquals(413, refused.status)

        for (bound in listOf("0", "lots")) {
            val response = createClient {}.get("/v1/sandboxes/files/files/content?path=notes/today.txt&maxBytes=$bound") {
                header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, "maxBytes=$bound was accepted")
        }
    }

    @Test
    fun `a file the sandbox user cannot read is refused before any of it is sent`() = apiTest { server, client ->
        val files = client.getOrCreate("files").files
        files.write("notes/today.txt", "remember the milk")
        server.runtime.unreadable += "/home/sandbox/notes/today.txt"

        val refused = assertFailsWith<RegolithException> { files.readText("notes/today.txt") }

        assertEquals(ErrorCodes.INVALID_REQUEST, refused.code)
        assertEquals(400, refused.status)
    }

    @Test
    fun `a part of a file is read from its offset`() = apiTest { _, client ->
        val files = client.getOrCreate("ranges").files
        files.write("notes/today.txt", "remember the milk")

        assertEquals("the", files.readRange("notes/today.txt", offset = 9, length = 3).decodeToString())
        assertEquals("milk", files.readRange("notes/today.txt", offset = 13).decodeToString())
        assertEquals("", files.readRange("notes/today.txt", offset = 99).decodeToString())
    }

    // a fifo never ends and a device need not: anything but a file could hold a read, and its lease, forever.
    @Test
    fun `only a regular file is read`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("special")
        sandbox.start()
        server.runtime.specials += "/home/sandbox/pipe"

        val refused = assertFailsWith<RegolithException> { sandbox.files.read("pipe") }

        assertEquals(ErrorCodes.INVALID_REQUEST, refused.code)
    }

    @Test
    fun `a directory goes out as an archive and comes back in as one`() = apiTest { _, client ->
        val source = client.getOrCreate("archive-source").files
        source.write("project/src/main.py", "print('hi')")
        source.write("project/README.md", "# notes")
        val target = client.getOrCreate("archive-target").files

        target.writeArchive("copy", source.readArchive("project"))

        assertEquals("print('hi')", target.readText("copy/src/main.py"))
        assertEquals("# notes", target.readText("copy/README.md"))
    }

    @Test
    fun `a listing says whether it holds everything, and the home says how full it is`() = apiTest { _, client ->
        val files = client.getOrCreate("usage").files
        files.write("notes/today.txt", "remember the milk")

        assertFalse(files.list("notes").truncated)
        val usage = files.usage()
        assertEquals(17, usage.usedBytes)
        assertEquals(usage.totalBytes - usage.usedBytes, usage.freeBytes)
    }

    @Test
    fun `an environment variable of the server's own is refused`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("reserved")

        val refused = assertFailsWith<RegolithException> {
            sandbox.startExec(ExecRequest(shell = "sleep", env = mapOf("REGOLITH_EXEC_ID" to "0".repeat(32))))
        }

        assertEquals(ErrorCodes.INVALID_REQUEST, refused.code)
    }

    @Test
    fun `a full disk refuses a write with a code of its own`() = apiTest { server, client ->
        val files = client.getOrCreate("files").files
        server.runtime.diskFull = true

        val refused = assertFailsWith<RegolithException> { files.write("notes/today.txt", "remember the milk") }

        assertEquals(ErrorCodes.INSUFFICIENT_STORAGE, refused.code)
        assertEquals(507, refused.status)
    }

    @Test
    fun `a network change reaches the running session and private space is refused`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("network")
        sandbox.start()
        sandbox.update(UpdateSandboxRequest(network = NetworkPolicy(NetworkMode.ALLOWLIST, listOf(NetworkAllow("140.82.112.7/20")))))

        val applied = server.enforcer.applied[SandboxId.parse(sandbox.id)] as DomainPolicy.Allowlist
        assertEquals("140.82.112.0/20", applied.cidrs.single().value)
        val refused = assertFailsWith<RegolithException> {
            sandbox.update(UpdateSandboxRequest(network = NetworkPolicy(NetworkMode.ALLOWLIST, listOf(NetworkAllow("10.1.0.0/16")))))
        }
        assertEquals(HttpStatusCode.BadRequest.value, refused.status)
    }

    @Test
    fun `domains travel beside networks and come back in their canonical form`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("domains")
        sandbox.start()
        val requested = listOf(NetworkAllow(domain = "*.Example.com."), NetworkAllow(cidr = "140.82.112.7/20"), NetworkAllow(domain = "files.example.org"))

        val info = sandbox.update(UpdateSandboxRequest(network = NetworkPolicy(NetworkMode.ALLOWLIST, requested)))

        assertEquals(
            listOf(NetworkAllow(cidr = "140.82.112.0/20"), NetworkAllow(domain = "*.example.com"), NetworkAllow(domain = "files.example.org")),
            info.network.allow,
        )
        val applied = server.enforcer.applied[SandboxId.parse(sandbox.id)] as DomainPolicy.Allowlist
        assertEquals(listOf("*.example.com", "files.example.org"), applied.domains.map { it.value })
        listOf(NetworkAllow(), NetworkAllow(cidr = "1.1.1.1", domain = "example.com"), NetworkAllow(domain = "*.com"), NetworkAllow(domain = "10.0.0.1")).forEach { allow ->
            val refused = assertFailsWith<RegolithException>(allow.toString()) {
                sandbox.update(UpdateSandboxRequest(network = NetworkPolicy(NetworkMode.ALLOWLIST, listOf(allow))))
            }
            assertEquals(ErrorCodes.INVALID_REQUEST, refused.code)
        }
    }

    @Test
    fun `a snapshot stops the session, and restoring it brings the home back as it was`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("snapshots")
        val name = SandboxId.parse(sandbox.id)
        val running = sandbox.startExec(ExecRequest(shell = "sleep"))

        val snapshot = sandbox.snapshot()

        assertEquals(OutcomeType.INTERRUPTED, running.await().outcome?.type)
        assertEquals(SandboxState.STOPPED, sandbox.get().state)
        assertEquals(listOf(snapshot), sandbox.snapshots())
        assertEquals(FakeHomes.SNAPSHOT_BYTES, snapshot.bytes)
        assertEquals(sandbox.get().resources.homeMb, snapshot.homeMb)
        assertEquals(5, client.info().limits.maxSnapshots)

        sandbox.start()
        val restored = sandbox.restore(snapshot.id)
        assertEquals(SandboxState.STOPPED, restored.state)
        assertEquals(listOf(name to SnapshotId.parse(snapshot.id)), server.homes.restored)

        sandbox.deleteSnapshot(snapshot.id)
        assertEquals(emptyList(), sandbox.snapshots())
        val gone = assertFailsWith<RegolithException> { sandbox.restore(snapshot.id) }
        assertEquals(ErrorCodes.NOT_FOUND, gone.code)
    }

    @Test
    fun `a sandbox keeps only as many snapshots as the server allows`() = apiTest(mapOf("REGOLITH_MAX_SNAPSHOTS" to "2")) { _, client ->
        val sandbox = client.getOrCreate("kept")
        repeat(2) { sandbox.snapshot() }

        val refused = assertFailsWith<RegolithException> { sandbox.snapshot() }

        assertEquals(ErrorCodes.CONFLICT, refused.code)
        sandbox.deleteSnapshot(sandbox.snapshots().first().id)
        sandbox.snapshot()
        assertEquals(2, sandbox.snapshots().size)
    }

    @Test
    fun `a snapshot keeps the note it was taken with, and a note is optional`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("noted")

        val noted = sandbox.snapshot("before the upgrade")
        val plain = sandbox.snapshot()

        assertEquals("before the upgrade", noted.note)
        assertNull(plain.note)
        assertEquals(listOf("before the upgrade", null), sandbox.snapshots().map { it.note })

        // a caller written before notes sends no body at all
        val bare = createClient {}.post("/v1/sandboxes/${sandbox.id}/snapshots") { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") }
        assertEquals(HttpStatusCode.Created, bare.status)

        val refused = assertFailsWith<RegolithException> { sandbox.snapshot("two\nlines") }
        assertEquals(ErrorCodes.INVALID_REQUEST, refused.code)
        assertEquals(3, sandbox.snapshots().size, "a refused note takes no snapshot")
    }

    @Test
    fun `a new sandbox starts from a snapshot of another, with a home at least that large`() = apiTest { server, client ->
        val origin = client.getOrCreate("origin", CreateSandboxRequest(resources = ResourcesSpec(homeMb = 8192)))
        origin.start()
        val snapshot = origin.snapshot()
        val from = SnapshotSource(origin.id, snapshot.id)

        val copy = client.create(CreateSandboxRequest(from = from))

        assertEquals(8192, copy.get().resources.homeMb)
        assertEquals(8192, server.homes.disks[SandboxId.parse(copy.id)])
        val small = assertFailsWith<RegolithException> { client.create(CreateSandboxRequest(from = from, resources = ResourcesSpec(homeMb = 4096))) }
        assertEquals(ErrorCodes.INVALID_REQUEST, small.code)
        val missing = assertFailsWith<RegolithException> { client.create(CreateSandboxRequest(from = SnapshotSource(origin.id, copy.id))) }
        assertEquals(ErrorCodes.NOT_FOUND, missing.code)

        origin.delete()
        assertTrue(server.homes.snapshots.isEmpty(), "snapshots go with their home")
    }

    @Test
    fun `none detaches a running session and any other mode attaches it again under its policy`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("switch")
        val name = SandboxId.parse(sandbox.id)
        sandbox.start()
        assertTrue(name in server.runtime.attached)

        sandbox.update(UpdateSandboxRequest(network = NetworkPolicy(NetworkMode.NONE)))
        assertTrue(name !in server.runtime.attached)
        assertTrue(!server.enforcer.applied.containsKey(name), "a detached session keeps no rules")

        sandbox.update(UpdateSandboxRequest(network = NetworkPolicy(NetworkMode.ALLOWLIST, listOf(NetworkAllow("1.1.1.1")))))
        assertTrue(name in server.runtime.attached)
        assertTrue(server.enforcer.applied[name] is DomainPolicy.Allowlist)
    }

    @Test
    fun `a sandbox created with none starts detached`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("offline", CreateSandboxRequest(network = NetworkPolicy(NetworkMode.NONE)))
        sandbox.run("echo alone")

        assertTrue(SandboxId.parse(sandbox.id) !in server.runtime.attached)
        assertTrue(!server.enforcer.applied.containsKey(SandboxId.parse(sandbox.id)))
    }

    @Test
    fun `capacity reclaims an idle session and refuses when every session is busy`() = apiTest(mapOf("REGOLITH_MAX_SESSIONS" to "1")) { server, client ->
        val a = client.getOrCreate("a")
        val b = client.getOrCreate("b")
        a.start()
        b.startExec(ExecRequest(shell = "sleep"))
        assertEquals(setOf(SandboxId.parse(b.id)), server.runtime.sessions)

        val refused = assertFailsWith<RegolithException> { a.start() }
        assertEquals(ErrorCodes.CAPACITY_EXHAUSTED, refused.code)
    }

    @Test
    fun `the event stream carries frames and ends with the finished exec`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("events")
        val exec = sandbox.startExec(ExecRequest(shell = "echo streamed"))
        exec.await()

        val body = createClient {}.get("/v1/sandboxes/${sandbox.id}/execs/${exec.id}/output") {
            header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN")
            header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
        }.bodyAsText()

        assertTrue("event: stdout" in body, body)
        assertTrue("streamed" in body, body)
        assertTrue("event: end" in body, body)
    }

    // once the first event is out an error can only end the stream, and a client would read an
    // empty one as a command that printed nothing
    @Test
    fun `an event stream that cannot start is a problem document, not an empty stream`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("refused-events")
        val exec = sandbox.startExec(ExecRequest(shell = "echo streamed"))
        exec.await()

        suspend fun stream(path: String, lastEventId: String? = null) = createClient {}.get(path) {
            header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN")
            header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
            lastEventId?.let { header("Last-Event-ID", it) }
        }

        val missing = stream("/v1/sandboxes/${sandbox.id}/execs/${"0".repeat(32)}/output")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(ErrorCodes.NOT_FOUND in missing.bodyAsText())
        val midFrame = stream("/v1/sandboxes/${sandbox.id}/execs/${exec.id}/output", lastEventId = "3")
        assertEquals(HttpStatusCode.BadRequest, midFrame.status)
        assertTrue(ErrorCodes.INVALID_REQUEST in midFrame.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, stream("/v1/sandboxes/${sandbox.id}/execs/${exec.id}/output", lastEventId = "soon").status)
    }

    @Test
    fun `a failing network check refuses new sessions and shows in health`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("unhealthy")
        server.health.report(Health.NETWORK, ok = false, detail = "policy lost")

        assertEquals(ErrorCodes.UNAVAILABLE, assertFailsWith<RegolithException> { sandbox.start() }.code)
        assertEquals(HealthStatus.FAILING, client.health().status)
    }

    @Test
    fun `deleting a sandbox removes its home and record`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("gone")
        sandbox.run("echo bye")
        sandbox.delete()

        val missing = assertFailsWith<RegolithException> { sandbox.get() }
        assertEquals(ErrorCodes.NOT_FOUND, missing.code)
        assertTrue("does not exist" in missing.message.orEmpty(), "the error body must survive the status page: ${missing.message}")
        assertEquals(listOf(SandboxId.parse(sandbox.id)), server.homes.destroyed)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.raw(path: String, body: String, accept: String? = null) = createClient {}.post(path) {
        header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN")
        accept?.let { header(HttpHeaders.Accept, it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    @Test
    fun `what a caller got wrong is its own error, never the server's`() = apiTest { server, client ->
        val sandbox = client.getOrCreate("mistaken")
        val path = "/v1/sandboxes/${sandbox.id}"
        val exec = sandbox.startExec(ExecRequest(shell = "echo hi"))
        val end = exec.await().outputEnd

        for ((request, body) in listOf("$path/site" to """{"path":"dist","until":"tomorrow"}""", "$path/execs" to """{"shell":"echo \u0000"}""")) {
            val refused = raw(request, body)
            assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
        }
        assertEquals(ErrorCodes.INVALID_REQUEST, assertFailsWith<RegolithException> { exec.readOutput(end - 1) }.code)
        assertEquals(ErrorCodes.NOT_FOUND, assertFailsWith<RegolithException> { sandbox.exec("0".repeat(32)).closeStdin() }.code)
        assertEquals(ErrorCodes.INVALID_REQUEST, assertFailsWith<RegolithException> { client.create(CreateSandboxRequest(resources = ResourcesSpec(cpus = 0.001))) }.code)
        assertEquals(1, server.sandboxes.all().size)
    }

    // a command that was started has to be told of, or the caller starts it again.
    @Test
    fun `a start answers in json whatever the client says it accepts`() = apiTest { _, client ->
        val sandbox = client.getOrCreate("picky")

        val answer = raw("/v1/sandboxes/${sandbox.id}/execs", """{"shell":"echo hi"}""", accept = "text/event-stream")

        assertEquals(HttpStatusCode.Created, answer.status)
        assertTrue(sandbox.execs().single().id in answer.bodyAsText())
    }

    @Test
    fun `a label asked for twice with different values matches nothing`() = apiTest { _, client ->
        client.create(CreateSandboxRequest(labels = mapOf("team" to "b")))

        val page = createClient {}.get("/v1/sandboxes?label=team=a&label=team=b") { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") }.bodyAsText()

        assertTrue("\"sandboxes\":[]" in page, page)
    }
}
