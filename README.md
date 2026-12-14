<p align="center">
  <img src="https://reified.io/projects/regolith/lockup.svg" width="280" alt="Regolith">
</p>

<p align="center">
  <strong>A persistent Linux sandbox for every user of your AI agent, self-hosted.</strong>
</p>

<p align="center">
  <a href="https://github.com/reified-io/regolith/actions/workflows/build.yml"><img src="https://github.com/reified-io/regolith/actions/workflows/build.yml/badge.svg" alt="build"></a>
  <a href="https://github.com/reified-io/regolith/releases/latest"><img src="https://img.shields.io/github/v/release/reified-io/regolith?label=release" alt="Latest release"></a>
  <a href="https://central.sonatype.com/search?namespace=io.reified.regolith"><img src="https://img.shields.io/maven-central/v/io.reified.regolith/sdk?label=maven%20central" alt="Maven Central"></a>
</p>

Your agent stays in your own service, with its model and its keys. Everything it runs for a user —
commands, builds, the tools it installs, the files it makes — lands in that user's sandbox: a Linux
container with a home of its own, behind an HTTP API.

Name a sandbox `user-23`, and next week the same name brings back the same files. The container
starts with the first command and stops when idle; the home stays.

One Linux host with Docker Engine runs it all — no KVM, no cloud account — and the server refuses to
start where it cannot confine a sandbox. It is where an agent's tools run, not a box to put a coding
agent's CLI in.

## What it does

- **Homes that persist.** A fixed-size home per sandbox outlives every session and server restart.
- **Snapshots.** Copy a home before a risky step, then restore it or start a new sandbox from it.
- **Commands that outlive the connection.** Output stays on the server; a dropped client resumes.
- **One round trip for a short command.** Its output and how it ended come back with the start.
- **Files in and out.** A file, a part of a large one, or a whole tree as a tar archive.
- **A network floor.** No way to the host or to private networks in any mode, proven at startup.
- **Domain allowlists.** Allow `pypi.org` and `*.pythonhosted.org`, and no other name even resolves.
- **Hard limits.** Memory, CPU, processes and disk are capped for each sandbox.
- **Cleanup.** Idle sessions stop, and a sandbox nobody used for 30 days is deleted, by default.
- **Image upgrades.** A new server version reaches each sandbox at its next session, unless pinned.
- **Failures a model can act on.** `oom_killed` instead of a bare exit code 137.
- **Static sites, if you want them.** Publish a directory at a random public address.
- **For any language, and for agents.** Plain HTTP and JSON, a Kotlin SDK, `/llms.txt` and an
  [Agent Skill](skills/regolith/SKILL.md).

## Requirements

- A Linux host, x86-64, with Docker Engine running as root on cgroup v2, and loop devices. Docker
  Desktop, rootless Docker and Docker's nftables backend are refused: their network cannot be
  policed from the host.
- Disk for homes: each is allocated in full, 4 GB by default.
- Capacity for what runs at once, not for how many sandboxes exist: two sessions by default, each
  with 1 CPU and 1 GB of memory. [Configuration](docs/configuration.md) has every limit.

## Quick start

### 1. Run the server

```bash
mkdir regolith && cd regolith
curl -fsSLO https://raw.githubusercontent.com/reified-io/regolith/main/compose.yaml
curl -fsSL https://raw.githubusercontent.com/reified-io/regolith/main/.env.example -o .env
sed -i "s/^REGOLITH_TOKEN=.*/REGOLITH_TOKEN=$(openssl rand -hex 32)/" .env
```

`doctor` checks the host against everything the server needs and prints the fix for what fails:

```bash
docker compose run --rm regolith doctor
docker compose up -d
```

The API answers on `127.0.0.1:8080`, from this machine only. Health needs no token:

```bash
curl -fsS http://127.0.0.1:8080/v1/health
```

### 2. Use a sandbox

Over HTTP, from any language — this creates the sandbox for `user-23`, or hands back the one it
already has:

```bash
TOKEN=$(sed -n 's/^REGOLITH_TOKEN=//p' .env)
curl -fsS -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"alias":"user-23"}' http://127.0.0.1:8080/v1/sandboxes
```

[A first command](docs/api.md#a-first-command) goes on from there.

From Kotlin:

```kotlin
dependencies {
    implementation("io.reified.regolith:sdk:0.8.1")
}
```

```kotlin
import io.reified.regolith.protocol.ExecRequest
import io.reified.regolith.sdk.RegolithClient

suspend fun main() {
    RegolithClient("http://127.0.0.1:8080", System.getenv("REGOLITH_TOKEN")).use { client ->
        // the alias is your own name for whom the sandbox belongs to; it finds the sandbox again
        val sandbox = client.getOrCreate("user-23")

        // the home outlives its session: stop it, and the next command still finds the file
        sandbox.files.write("notes/today.txt", "remember the milk")
        sandbox.stop()

        println(sandbox.run("cat notes/today.txt").stdout) // remember the milk

        // a longer command: start it, then follow its output while it runs
        val install =
            sandbox.startExec(
                ExecRequest(shell = "python3 -m venv ~/venv && ~/venv/bin/pip install requests"),
            )

        install.output().collect { frame -> print(frame.text) }

        println(install.await().outcome)
    }
}
```

## Documentation

- [API](docs/api.md) — every endpoint, what it means, and the errors it returns.
- [Configuration](docs/configuration.md) — every setting and its default.
- [Security](docs/sandbox-security.md) — what confines a sandbox, and what does not.
- [Pages](docs/pages.md) — publishing a sandbox's files to the web.
- [Architecture](docs/architecture.md) — how it is built, for people changing it.
- For a model: [`llms.txt`](llms.txt), which the server serves at `/llms.txt`, and the
  [Agent Skill](skills/regolith/SKILL.md).

## Building from source

Gradle runs on JDK 21.

```bash
./gradlew build detekt
```

The server image and the two sandbox images — `base`, and `full` with
[media and document tools](docs/configuration.md#sandbox-images). The server refuses an image
without a tag or tagged `latest`, so local builds take one of their own:

```bash
docker build -f images/server/Dockerfile -t regolith:dev .
docker build --target base -t regolith-sandbox:dev images/sandbox
docker build --target full -t regolith-sandbox-full:dev images/sandbox
```

Two test suites run only when asked, against a real Docker daemon and against this machine's
firewall and loop devices; [`AGENTS.md`](AGENTS.md#commands) has the commands.
