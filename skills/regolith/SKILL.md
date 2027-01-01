---
name: regolith
description: Run commands and keep files in Regolith sandboxes — persistent, named Linux homes on a self-hosted server — over its HTTP API or the Kotlin SDK. Use when an agent needs somewhere safe to execute code, install tools, build projects or keep a workspace between conversations on a Regolith server.
---

# Regolith

A Regolith server gives whatever you name — a user, a project, a task — its own Linux sandbox with a
persistent home. You create it once, run commands in it, move files in and out, and find it unchanged
next time. The server runs on the user's own
machine; ask the user for its URL and token, conventionally `REGOLITH_URL` and `REGOLITH_TOKEN`.

`GET $REGOLITH_URL/llms.txt` returns the complete endpoint reference in plain text, without a token. Read
it when you need a detail this file leaves out.

## Rules that save you a failed attempt

- **File the sandbox under what it belongs to** — a user, a project, a task: `user-23`,
  `ci-build-17`. That is the sandbox's `alias`, any text you like; the server answers with the `id`
  that addresses it everywhere else, and `GET /v1/sandboxes?alias=user-23` finds it again.
- **Always create first.** `POST /v1/sandboxes` with `{"alias":"user-23"}` creates the sandbox or
  returns the existing one unchanged, so it is safe at the start of every conversation. The rest of the
  body only counts on creation: change `imagePolicy`, `network`, `lifecycle`, `env`, `labels` or
  `resources` later with `PATCH`. A network change applies at once, the rest from the next session,
  and a home only ever grows.
- **Keep what matters in `/home/sandbox`.** It is the only thing that survives a session. `/tmp` and
  running processes are gone when the session stops (idle for 15 minutes by default).
- **There is no root.** Commands run as uid 1000. Install tools into the home: a virtual environment
  for Python (`python3 -m venv ~/venv`; there is no system `pip`, the venv has one), `npm install -g`
  (the default image points it at the home), or binaries unpacked into `~/.local/bin`, which is on the
  `PATH`. The image can move to a newer version between sessions unless the sandbox pinned one, so if
  such a tool stops working after a break, rebuild it rather than assuming the home is broken.
- **A tool you cannot install may be in another image.** `GET /v1/info` lists what the server offers
  under `limits.images`. If one of them carries what the task needs (FFmpeg, Chromium, Pandoc), send
  `PATCH {"imagePolicy":{"mode":"track","image":"<that image without its tag>"}}` and then `stop` the
  sandbox: the next session starts on it, and the home is untouched.
- **Nothing runs unattended for long.** A process left in the background after its command ends stops
  with the session once it is idle, or sooner if it keeps using CPU. Keep long work inside a command.
- **Commands get no stdin** unless you start them with `"stdin": true`. An interactive prompt ends instead
  of hanging, so pass flags like `-y`.
- **Read limits from `GET /v1/info`** (timeouts, file size, memory) instead of guessing. Inside a
  sandbox, `free` and `nproc` report the host: its own share is in `REGOLITH_MEMORY_MB`,
  `REGOLITH_CPUS` and `REGOLITH_HOME_MB`.
- **The network may be closed.** Private addresses and the host are never reachable; with mode
  `none` nothing is, DNS included. A download failing with a name-resolution error in a `none`
  sandbox is the policy, not a bug, and so is one in an allowlist with domains when the name is not
  on the list: add the name, do not work around it.
- **Output is kept on the server.** If a connection drops, read the output again from the last `end`
  offset you saw; nothing is lost.
- **A page of output says how the command is doing.** Its `exec` is the exec as of that page, so
  following a command needs no second request for its status between pages.

## Run a command

```bash
set -euo pipefail   # a refused request stops here instead of being read as an answer

BOX=$(curl -sS --fail-with-body -X POST -H "Authorization: Bearer $REGOLITH_TOKEN" -H 'Content-Type: application/json' \
  -d '{"alias":"user-23"}' "$REGOLITH_URL/v1/sandboxes" | jq -r .id)

# waitSeconds holds the answer until the command ends: a short one comes back complete, with its outcome
PAGE=$(curl -sS --fail-with-body -X POST -H "Authorization: Bearer $REGOLITH_TOKEN" -H 'Content-Type: application/json' \
  -d '{"shell":"python3 -c \"import platform; print(platform.system())\"","timeoutSeconds":120}' \
  "$REGOLITH_URL/v1/sandboxes/$BOX/execs?waitSeconds=30")
EXEC=$(jq -r .exec.id <<<"$PAGE")

# not complete yet: read on from nextOffset until it is; the last page carries the finished exec
until [ "$(jq -r .complete <<<"$PAGE")" = true ]; do
  PAGE=$(curl -sS --fail-with-body -H "Authorization: Bearer $REGOLITH_TOKEN" \
    "$REGOLITH_URL/v1/sandboxes/$BOX/execs/$EXEC/output?offset=$(jq -r .nextOffset <<<"$PAGE")&waitSeconds=20")
done
jq .exec.outcome <<<"$PAGE"
```

A build that failed after pages of output explains itself at the end: `output?tailBytes=4096` reads only
that.

Reading an outcome:

| `outcome` | What to do |
|---|---|
| `exited`, `exitCode` 0 | Done |
| `exited` with `reason: oom_killed` | Out of memory: process less at once, or `PATCH {"resources":{"memoryMb":2048}}` (up to `limits.maxMemoryMb` in `GET /v1/info`) and `stop`, so the next session has it |
| `exited` with `reason: pids_limited` | Too many processes: lower parallelism (`make -j2`, fewer workers) |
| `exited`, other codes | Read the output; it is the command's own failure |
| `timed_out` | Raise `timeoutSeconds`, up to `maxExecTimeoutSeconds` in `GET /v1/info`, or split the work |
| `canceled` | Someone called `cancel`; run it again only if that was not deliberate |
| `interrupted` | The session ended under it — `reason` says why; run it again |
| `interrupted` with `reason: container_exited` | A command killed the session's own idle process (`pkill sleep`, `kill -9 -1`); the retry gets a fresh session with the home intact. Kill processes by what you started, not by name |
| `interrupted` with `reason: unresponsive` | Processes left behind filled the process limit; the retry starts clean. Wait for background jobs instead of leaving hundreds running |

For long work — a build, a server — start the exec and poll it rather than holding one request open.

## Files

```bash
curl -s -X PUT -H "Authorization: Bearer $REGOLITH_TOKEN" --data-binary @report.csv \
  "$REGOLITH_URL/v1/sandboxes/$BOX/files/content?path=data/report.csv"
curl -s -H "Authorization: Bearer $REGOLITH_TOKEN" \
  "$REGOLITH_URL/v1/sandboxes/$BOX/files/content?path=out/result.png" -o result.png
```

Relative paths start at `/home/sandbox`. Writes replace the file atomically and create parent
directories. A large file is read in parts with `offset=` and `length=`; a whole project moves in or out
as a tar archive through `files/archive?path=`, and `files/usage` says how much room the home has left.

## Publishing a page to the web

If `GET /v1/info` reports `"publishing": true`, one call puts a finished directory on the public
internet:

```bash
curl -s -X POST -H "Authorization: Bearer $REGOLITH_TOKEN" -H 'Content-Type: application/json' \
  -d '{"path":"dist"}' "$REGOLITH_URL/v1/sandboxes/$BOX/site"
# {"url":"https://k7m2q9xwtp.sites.example.com","release":"...","files":12,...,"hasIndex":true}
```

- It publishes a **snapshot**: build first, then publish; the site does not change when the sandbox does.
- `"hasIndex": false` means the directory has no `index.html` at its top, so the link opens nothing.
  Publish the directory that holds the page, not the one above it.
- **Static files only.** Nothing runs there, so publish the output of a build, not a server.
- **No dotfiles.** A file or directory whose name starts with a dot (`.git`, `.env`, `.well-known`) fails
  the whole publish; remove it from the directory first. Symlinks are skipped.
- The address is the server's and it is random: it gives away neither the sandbox nor whoever it
  belongs to. Publishing again keeps it, so hand out the link as often as you like.
- The URL is **public to anyone with the link**. Say so before publishing anything personal.
- `DELETE /v1/sandboxes/{id}/site` takes it down, and the next publish gets a new address;
  `501 not_implemented` means this server publishes nothing.
- A site has a **term**: `until` in the answer. Publishing without one gives the site the server's
  default term from now, never shorter than it already had; publishing with `"until"` sets it, and
  `PATCH /v1/sandboxes/{id}/site` with `{"until":"..."}` moves it. The server takes the site down
  then, and past its term the site is gone: publishing again is a new address. While a site is up,
  retention may take the sandbox's home but keeps the site — `homeReleasedAt` on the sandbox says
  the files it was built from are gone.

## Network

`PATCH /v1/sandboxes/{id}` changes the network of a running sandbox at once:

- `{"network":{"mode":"none"}}` cuts it off — use it after installing dependencies and before running
  code you do not trust;
- `{"network":{"mode":"allowlist","allow":[{"domain":"pypi.org"},{"domain":"*.pythonhosted.org"}]}}`
  allows only those names over HTTP and HTTPS — `*.` covers the names below, not the name itself.
  Package managers fetch from more names than their index: a `pip install` needs both of these;
- `{"network":{"mode":"allowlist","allow":[{"cidr":"140.82.112.0/20"}]}}` allows only listed
  networks, on any port;
- `{"network":{"mode":"public"}}` restores the internet.

A refusal says what was refused: `curl` reports a TLS `unrecognized name` alert for HTTPS, an HTTP
request gets a 403 naming the host, and a name off the list does not resolve.

## Snapshots

Take one before a change you may want to undo — a dependency upgrade, a migration, a risky refactor:

- `POST /v1/sandboxes/{id}/snapshots` copies the home. It stops the running session first, so do not
  take one while a command you need is still running. Send `{"note":"before the upgrade"}` to say
  what it keeps: the list shows the note, and a time alone rarely tells you which one to restore.
- `POST /v1/sandboxes/{id}/snapshots/{snapshot}/restore` puts the home back as it was then;
  everything written since is gone. The snapshot stays, so you can try again from the same point.
- `POST /v1/sandboxes` with `"from":{"sandbox":"<id>","snapshot":"<id>"}` starts a separate sandbox
  from it, to try two approaches side by side.
- A sandbox keeps `limits.maxSnapshots` of them: delete old ones with
  `DELETE /v1/sandboxes/{id}/snapshots/{snapshot}`.

## Errors

Errors are RFC 9457 problem documents. Branch on `code`, show `detail` to people:

- `capacity_exhausted`, `unavailable` — retry after the `Retry-After` header.
- `busy` — too many commands already run in this sandbox; wait for one.
- `conflict` — the request contradicts the sandbox's state (too many snapshots, stdin already
  closed, a snapshot being copied, a tracked image the server no longer offers); `detail` says what
  to change.
- `payload_too_large` — a file, body or site beyond the limits; `detail` names it.
- `insufficient_storage` — the home is full: delete what is no longer needed, then write again.
- `invalid_request` — fix what `detail` says; do not retry unchanged.
- `not_found` — the sandbox, exec, file or site does not exist; `detail` says which. For a sandbox,
  create it again with `POST /v1/sandboxes` and the same alias.

## Kotlin

```kotlin
RegolithClient(System.getenv("REGOLITH_URL"), System.getenv("REGOLITH_TOKEN")).use { client ->
    val sandbox = client.getOrCreate("user-23")
    val result = sandbox.run("python3 -c 'import platform; print(platform.system())'")
    println("${result.exitCode}: ${result.stdout}")
}
```
