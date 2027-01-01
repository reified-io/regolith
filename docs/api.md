# API v1

This page is the contract of Regolith's HTTP API. The Kotlin types in
[`protocol/`](../protocol/src/main/kotlin/io/reified/regolith/protocol) implement it, and the SDK
wraps it.

## At a glance

| Method | Path | Does |
|---|---|---|
| **[Server](#server)** | | |
| `GET` | `/v1/health` | Whether the server can serve; no token |
| `GET` | `/v1/info` | Version, defaults and every limit |
| `GET` | `/llms.txt` | This API condensed for a model; no token |
| **[Sandboxes](#sandboxes)** | | |
| `POST` | `/v1/sandboxes` | Create a sandbox, or return the one an alias already has |
| `GET` | `/v1/sandboxes/{id}` | One sandbox |
| `GET` | `/v1/sandboxes` | The sandbox of one alias, or sandboxes filtered by label |
| `PATCH` | `/v1/sandboxes/{id}` | Change its alias, image policy, network, resources, lifecycle, environment or labels |
| `POST` | `/v1/sandboxes/{id}/start` | Start a session ahead of time |
| `POST` | `/v1/sandboxes/{id}/stop` | End the session; the home stays |
| `DELETE` | `/v1/sandboxes/{id}` | Delete the sandbox and its home |
| **[Snapshots](#snapshots)** | | |
| `POST` | `/v1/sandboxes/{id}/snapshots` | Copy the home into a snapshot |
| `GET` | `/v1/sandboxes/{id}/snapshots` | Its snapshots |
| `POST` | `/v1/sandboxes/{id}/snapshots/{snapshot}/restore` | Put a snapshot back in place of the home |
| `DELETE` | `/v1/sandboxes/{id}/snapshots/{snapshot}` | Delete a snapshot |
| **[Execs](#execs)** | | |
| `POST` | `/v1/sandboxes/{id}/execs` | Start a command, optionally waiting for its output |
| `GET` | `/v1/sandboxes/{id}/execs` | Recent commands |
| `GET` | `/v1/sandboxes/{id}/execs/{exec}` | One command, optionally waiting for it to finish |
| `GET` | `/v1/sandboxes/{id}/execs/{exec}/output` | Its output, from any offset or near the end |
| `POST` | `/v1/sandboxes/{id}/execs/{exec}/stdin` | Write to its stdin |
| `POST` | `/v1/sandboxes/{id}/execs/{exec}/cancel` | Stop it |
| **[Files](#files)** | | |
| `GET` | `/v1/sandboxes/{id}/files/content` | Read a file, or a part of one |
| `PUT` | `/v1/sandboxes/{id}/files/content` | Write a file atomically |
| `GET` | `/v1/sandboxes/{id}/files/archive` | A directory as a tar archive |
| `PUT` | `/v1/sandboxes/{id}/files/archive` | Unpack a tar archive into a directory |
| `GET` | `/v1/sandboxes/{id}/files/entries` | List a directory |
| `GET` | `/v1/sandboxes/{id}/files/stat` | Describe one path |
| `GET` | `/v1/sandboxes/{id}/files/usage` | How full the home is |
| `DELETE` | `/v1/sandboxes/{id}/files` | Delete a file or a directory |
| **[Publishing](#publishing)** | | |
| `POST` | `/v1/sandboxes/{id}/site` | Publish a directory to the web |
| `GET` | `/v1/sandboxes/{id}/site` | What is published |
| `PATCH` | `/v1/sandboxes/{id}/site` | Move its term |
| `DELETE` | `/v1/sandboxes/{id}/site` | Take it down |

## A first command

With the server's address in `$URL` and its token in `$TOKEN`:

```bash
# the sandbox for your own name for it, created or handed back
curl -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"alias": "user-23"}' "$URL/v1/sandboxes"

# everything else is addressed by the id that answer carries; a short command answers with its
# output and how it ended
curl -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"shell": "uname -a"}' "$URL/v1/sandboxes/<id>/execs?waitSeconds=30"

# a longer one is read on from the nextOffset that answer gave, waiting up to 30 seconds for more
curl -H "Authorization: Bearer $TOKEN" "$URL/v1/sandboxes/<id>/execs/<exec>/output?offset=<next>&waitSeconds=30"
```

A command outlives any wait for it. Its output stays on the server, so it can be read again, from
any point, by a client that was not even connected when it ran.

## Requests and responses

- Every endpoint but `/llms.txt` lives under `/v1`.
- Every request but `GET /v1/health` and `GET /llms.txt` needs `Authorization: Bearer <token>`.
- Bodies are JSON unless noted.
- Requests are decoded strictly: an unknown field is an error, so a misspelled option fails instead
  of silently taking a default.
- Responses may grow. Clients should ignore fields they do not know, and accept `reason` values they
  do not know.
- Timestamps are ISO 8601 in UTC. Durations are whole seconds or days, named in the field:
  `idleStopSeconds`, `retainDays`.

## Errors

Every error response is an [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem document,
served as `application/problem+json`:

```json
{
  "type": "urn:regolith:error:busy",
  "title": "Sandbox busy",
  "status": 409,
  "detail": "Sandbox `5f2b9c7d1e3a4f6b8c0d2e4f6a8b0c1d` already runs 8 commands",
  "code": "busy"
}
```

Branch on `code`: it is stable, and `type` is the same code as a URI. `title` names the kind of
problem; `detail` explains this occurrence, for people.

| Status | Code | Meaning |
|---|---|---|
| 400 | `invalid_request` | A malformed body, an invalid value, or a value outside a limit |
| 401 | `unauthorized` | Missing or wrong token |
| 404 | `not_found` | No such sandbox, exec, file, published site or endpoint |
| 405 | `invalid_request` | The endpoint has no such method |
| 409 | `conflict` | The request contradicts current state: stdin already closed, a directory not empty, a tracked image the server no longer offers |
| 409 | `busy` | The sandbox already runs as many commands as allowed |
| 413 | `payload_too_large` | A body, file or site beyond its limit |
| 507 | `insufficient_storage` | The disk a file is written to is full, usually the sandbox's home |
| 500 | `internal` | A server fault, logged on the server |
| 501 | `not_implemented` | A capability this server does not have |
| 503 | `capacity_exhausted` | Every session slot is busy; retry after `Retry-After` |
| 503 | `unavailable` | A health check is failing, the host has no room for a home, the pages role or Docker does not answer, a transfer stopped moving, or the session ended under the request |

## Server

### `GET /v1/health`

No token. Answers `200` when every check passes and `503` when one fails, with the state of each:

```json
{
  "status": "failing",
  "checks": {
    "network": {"status": "ok"},
    "storage": {"status": "failing", "detail": "The host has 1073741824 bytes free, below the 2147483648 reserve"}
  }
}
```

`network` is the host network floor; `storage` is free space for homes.

### `GET /v1/info`

What the server runs, what a new sandbox gets, and every limit an operator sets. Clients read limits
here instead of hard-coding them.

```json
{
  "version": "0.10.0",
  "protocol": 6,
  "defaults": {
    "image": "ghcr.io/reified-io/regolith-sandbox:0.10.0",
    "resources": {"cpus": 1.0, "memoryMb": 1024, "homeMb": 4096},
    "network": {"mode": "public", "allow": []},
    "lifecycle": {"idleStopSeconds": 900, "maxSessionSeconds": 86400, "retainDays": 30},
    "execTimeoutSeconds": 120,
    "siteDays": 30
  },
  "limits": {
    "images": ["ghcr.io/reified-io/regolith-sandbox:0.10.0"],
    "maxCpus": 2.0,
    "maxMemoryMb": 4096,
    "maxHomeMb": 16384,
    "maxSessionSeconds": 86400,
    "maxRetainDays": 90,
    "maxSiteDays": 365,
    "maxExecTimeoutSeconds": 3600,
    "maxFileBytes": 67108864,
    "maxOutputBytes": 8388608,
    "maxLabels": 32,
    "unattendedCpuSeconds": 600,
    "maxSnapshots": 5,
    "maxExecsPerSandbox": 8
  },
  "publishing": false
}
```

`defaults.image` is what a sandbox that follows the server runs, and `limits.images` is every image
this server offers: a sandbox [pins one of them or tracks one](#which-image-a-sandbox-runs) and can
run nothing else.

`publishing` says whether this server has a [pages role](pages.md). With `false`, `publish` answers
`not_implemented`, and a client can leave publishing out of what it offers instead of trying.
`defaults.siteDays` is the term a site gets, counted from a publish that names none, and
`limits.maxSiteDays` how far from now a term may reach — see [Publishing](#publishing).

Some bounds are the same on every server, and a value outside one is `invalid_request`:

| What | Bound |
|---|---|
| `cpus`, `memoryMb`, `homeMb` | At least 0.01, 128 and 256 |
| `idleStopSeconds`, `maxSessionSeconds` | At least 30 and 60, and the first no longer than the second |
| `env` | 128 variables, each value up to 4,096 characters |
| `labels` | Keys of up to 63 lowercase letters, digits and `._/-`; values up to 256 characters |
| `shell`, `argv` | 64,000 characters in all, and 128 KiB in one argument |
| A JSON body | 1 MiB; a larger one is `payload_too_large` |

### `GET /llms.txt`

No token. This API condensed for a model, as plain text: what to rely on, every endpoint with an
example body, and the errors worth handling. It ships inside the server, so it describes the build
that serves it.

[`skills/regolith`](../skills/regolith/SKILL.md) is the same for agents that load Agent Skills, with
the rules that save a failed attempt.

## Sandboxes

A **sandbox** is the durable part: an id, a configuration and a home. Its running container is a
**session**. A session starts on first use and ends when idle, at its maximum lifetime, on `stop`,
or when the server restarts. Files in the home survive every session; processes do not.

The **id** is the server's, 32 hex characters, and addresses the sandbox everywhere; an exec and a
release are named the same way. The **alias** is the caller's: the identity the sandbox stands for in
its own world — `user-23`, `ci-run-9913`, `telegram:123456789` — so an application finds its sandbox
again without keeping a table of ids. It is opaque text of up to 200 characters, with no control
characters and no space at either end, and no two sandboxes share one. Nothing public is built from
either.

### `POST /v1/sandboxes`

Creates a sandbox and returns it. With an `alias` nothing else holds, it answers `201`; with one that
already has a sandbox it returns that sandbox **unchanged** with `200`, so a caller can send this
before every piece of work. Without an alias it always creates one, and the caller keeps its id.

The body may be empty; whatever it leaves out takes the default from `GET /v1/info`.

```json
{
  "alias": "user-23",
  "imagePolicy": {"mode": "default"},
  "resources": {"cpus": 1.0, "memoryMb": 1024, "homeMb": 4096},
  "network": {"mode": "public"},
  "lifecycle": {"idleStopSeconds": 900, "maxSessionSeconds": 86400, "retainDays": 30},
  "env": {"LANG": "C.UTF-8"},
  "labels": {"team": "research"}
}
```

- That is the whole body but `from`, which starts the home as a copy of a
  [snapshot](#a-new-sandbox-from-a-snapshot): there is no other field, and an unknown one is
  [refused](#requests-and-responses). The values shown are the stock defaults — `GET /v1/info` gives
  the ones the server you are talking to actually uses — except `alias`, `env` and `labels`, which are
  empty unless you set them.
- The body is applied only when the sandbox is created. For an existing one, change settings with
  [`PATCH`](#patch-v1sandboxesid).
- `imagePolicy` picks which image the sandbox runs — see [below](#which-image-a-sandbox-runs).
  `network` is a [network policy](#network-policy). `resources` can be raised later with
  [`PATCH`](#patch-v1sandboxesid), the home only upward.
- `lifecycle.retainDays: 0` makes the sandbox ephemeral: the lifecycle sweep deletes it once no
  session runs and `idleStopSeconds` have passed since the last work in it ended — right after an
  idle stop, and up to that window after an explicit `stop`, so one created just before its first
  command is not swept in between. A sandbox with a published site keeps its record while the site is up;
  retention then takes only its home.
- `env` applies to every command, as it was when the command's session started. Everything in the
  sandbox can read it, so it is no place for secrets. The server adds `REGOLITH_MEMORY_MB`, `REGOLITH_CPUS` and `REGOLITH_HOME_MB`, since `free`
  and `nproc` inside a container report the whole machine rather than the sandbox's own share. Names
  starting with `REGOLITH_` are the server's, and an `env` that sets one is `invalid_request`.
- `labels` are yours to choose; `GET /v1/sandboxes` filters by them.

The response is a `SandboxInfo`:

```json
{
  "id": "5f2b9c7d1e3a4f6b8c0d2e4f6a8b0c1d",
  "alias": "user-23",
  "image": "ghcr.io/reified-io/regolith-sandbox:0.10.0",
  "imagePolicy": {"mode": "default"},
  "resources": {"cpus": 1.0, "memoryMb": 1024, "homeMb": 4096},
  "network": {"mode": "public", "allow": []},
  "lifecycle": {"idleStopSeconds": 900, "maxSessionSeconds": 86400, "retainDays": 30},
  "env": {},
  "labels": {"team": "research"},
  "state": "running",
  "session": {
    "startedAt": "2026-09-13T12:00:00Z",
    "lastActiveAt": "2026-09-13T12:04:10Z",
    "expiresAt": "2026-09-14T12:00:00Z",
    "image": "ghcr.io/reified-io/regolith-sandbox:0.9.0"
  },
  "lastSessionEnd": {"reason": "idle", "at": "2026-09-13T11:40:00Z"},
  "createdAt": "2026-09-01T09:30:00Z",
  "lastUsedAt": "2026-09-13T12:04:10Z",
  "deleteAfter": "2026-10-13T12:04:10Z"
}
```

- `state` is `stopped` or `running`. `session` is present only while there is one.
- `image` is the exact reference the sandbox's next session runs, `session.image` the one the
  running session started on, and `imagePolicy` the rule that picked them. The first two differ, as
  above, when the server has been offered a newer image since that session started. `image` is absent
  when the sandbox tracks a repository the server no longer offers: its next session does not start,
  and answers `conflict`, until `PATCH` gives it another `imagePolicy`.
- `lastUsedAt` is when the sandbox was last asked for something or, once its session has ended, when the
  last work in it did.
- `deleteAfter` is when retention deletes the sandbox, unless it is used before then. While the
  sandbox has a [site](#publishing) up, retention takes only its home at that time: the address was
  handed to people who never touch the sandbox, so the record stays for as long as the site, which
  has a [term](#publishing) of its own.
- `homeReleasedAt` is when retention took the home of a sandbox kept for its site, and absent
  otherwise. The site is still served, but the files it was built from are gone; the next use starts
  an empty home and clears the field, as it moves `lastUsedAt`.
- `lastSessionEnd` says how the previous session ended — see below.

### Which image a sandbox runs

A sandbox runs one of the images its server offers, which `GET /v1/info` lists under
`limits.images`; an image outside that list is refused, and a caller cannot bring one of its own.
Which of them it runs is decided by its `imagePolicy`, applied again at the start of every session,
so an upgraded server hands its sandboxes a newer image without them being recreated, and without
touching a home.

```json
{"mode": "default"}
{"mode": "track", "image": "ghcr.io/reified-io/regolith-sandbox-full"}
{"mode": "pin", "image": "ghcr.io/reified-io/regolith-sandbox-full:0.10.0"}
```

- `default` — the server's default image, whichever that is when a session starts. This is what a
  sandbox created without an `imagePolicy` gets, and what most callers want.
- `track` — the image the server offers for one repository, named as an image from `limits.images`
  without its tag or digest. A sandbox that needs the tools of another image, but not a particular
  version of it, tracks that image.
- `pin` — one exact image from `limits.images`, which never moves. For a sandbox whose tools must
  not change under its caller; it stays there even after the server stops offering that image.

A change takes effect at the next session: the running one keeps the image it started on. Nothing in
a home is touched, but tools a sandbox installed for itself can be bound to the version of an
interpreter the image carried — a Python virtual environment, a native npm module — so an agent that
keeps such a thing in its home should be ready to build it again.

### How the last session ended

| `lastSessionEnd.reason` | Meaning |
|---|---|
| `stopped` | `stop` was called |
| `idle` | No command or transfer for `idleStopSeconds` |
| `session_expired` | The session reached `maxSessionSeconds` |
| `capacity` | Reclaimed while idle, to start another sandbox's session |
| `cpu_limit` | Processes left behind by earlier commands burned more than `unattendedCpuSeconds` of CPU while no command ran |
| `policy_failed` | Its network policy could not be kept: the floor was lost under the session and had to be installed again, or a changed policy could not be put on it |
| `container_exited` | Its container exited on its own: a command ended the idle process that keeps a session alive, such as with `pkill sleep` or `kill -9 -1` |
| `unresponsive` | Nothing more could be started in it, typically because processes left behind filled its process limit |

The server keeps this in memory, so after a restart `lastSessionEnd` is absent until a session of
that sandbox ends again.

### `GET /v1/sandboxes/{id}`, `GET /v1/sandboxes`

One sandbox, or a page of them ordered by id. The list takes:

- `alias=user-23` — the sandbox filed under that alias, alone, or an empty page when there is none;
- `label=key=value` — repeatable; all must match;
- `limit` — 1–500, default 100;
- `cursor` — the previous page's `nextCursor`.

It answers `{"sandboxes": [SandboxInfo, ...], "nextCursor": "..."}`, with no `nextCursor` on the
last page.

### `PATCH /v1/sandboxes/{id}`

Changes `alias`, `imagePolicy`, `network`, `lifecycle`, `env`, `labels` or `resources`; fields left
out stay as they are, and so does any field of `resources` left out. An alias another sandbox holds is
`invalid_request`.

```json
{"network": {"mode": "none"}}
{"imagePolicy": {"mode": "pin", "image": "ghcr.io/reified-io/regolith-sandbox:0.10.0"}}
{"imagePolicy": {"mode": "default"}}
{"resources": {"memoryMb": 2048, "homeMb": 8192}}
```

A network policy applies to the running session immediately — install dependencies with `public`,
then switch to `none` before running untrusted code. If the running session cannot be given the new
policy, it is stopped rather than left on the old one, and `lastSessionEnd.reason` says
`policy_failed`; the change itself is kept, and the next session starts under it. Everything else
applies from the next session, so pinning a sandbox that is running takes hold once its session ends;
`stop` makes that now.

`resources` take the same bounds as on creation. CPUs and memory may go up or down. The home only
grows, and the floor is the home itself: a `homeMb` below the size it has is `invalid_request`. The
home is grown when the next session attaches it, with every file in it, so until then the record runs
ahead of the disk; if the host cannot hold the larger home and keep its reserve, that session does not
start, and `homeMb` may be brought back down to the size the home has.

### `POST /v1/sandboxes/{id}/start`, `POST /v1/sandboxes/{id}/stop`

`start` warms a session ahead of the first command; any operation would start one anyway. `stop`
ends the session and interrupts its commands; the home stays. Both return `SandboxInfo`.

### `DELETE /v1/sandboxes/{id}`

Deletes the sandbox, its home, its exec records and the site it published, and answers `204`. There
is no undo, and the site's address is never handed out again. From the moment a delete begins the
sandbox takes no new work: a command or a file operation that arrives meanwhile is `not_found`, and a
publish that was under way is taken down again when it finishes. A second delete meanwhile answers
once the first is done. A delete that fails leaves the sandbox usable, its alias kept unless another
sandbox took it in the meantime.

## Network policy

A sandbox's `network`, set when it is created and changed with `PATCH`:

```json
{"mode": "public"}
{"mode": "none"}
{"mode": "allowlist", "allow": [{"cidr": "140.82.112.0/20"}, {"cidr": "1.1.1.1"}]}
{"mode": "allowlist", "allow": [{"domain": "pypi.org"}, {"domain": "*.pythonhosted.org"}]}
```

- `public` — the internet, resolving names through Docker's resolver.
- `allowlist` — only what is listed, up to 64 entries. Each is one of:
  - `cidr` — an IPv4 network, reached directly on any port;
  - `domain` — a name, reached over HTTP and HTTPS on ports 80 and 443: `example.com` is that name
    alone, `*.example.com` every name below it but not itself. A name in other than ASCII letters is
    written in punycode (`xn--`).
- `none` — detached from every network: loopback only, no DNS.

With networks alone, names still resolve through Docker's resolver, which is a channel out, as with
any address allowlist. With any domain in the list, the sandbox's DNS and its traffic to ports 80
and 443 go through the server's egress proxy instead:

- Only a name a domain covers resolves; any other is answered as a name that does not exist,
  whichever resolver the query was sent to. A listed network is then reached by its address.
- A connection goes through only when the name it opens with — the TLS server name, or the `Host` of
  a plain HTTP request — is covered, and it goes to an address the proxy resolved for that name
  itself, never to the one the sandbox dialed. An HTTPS connection for another name, or for none,
  ends with a TLS `unrecognized_name` alert; a plain request is answered `403` with one line naming
  the host that is not allowed.
- A connection open when its name leaves the policy is closed.

[Security](sandbox-security.md#domain-rules) says what a domain rule does not stop.

Under every mode sits the same floor. Private, shared, loopback, link-local (cloud metadata),
multicast and reserved IPv4 space, the host itself and outbound SMTP are unreachable, and IPv6 is
off. An allowlist entry that lies entirely inside that space is refused, and so is a domain that is
an address, or a wildcard over a whole top-level domain such as `*.com`. A name that resolves into
that space reaches nothing.

## Snapshots

A snapshot is a copy of a sandbox's home — every file in it — kept beside the home on the server. It
takes the space of what the home holds, not of its size. A sandbox keeps up to `limits.maxSnapshots`
of them, and they go wherever its home goes: deleting the sandbox, or retention taking its home,
takes its snapshots too.

### `POST /v1/sandboxes/{id}/snapshots`

Copies the home and answers `201` with the snapshot. The body is optional:

```json
{"note": "before the upgrade"}
```

```json
{"id": "9a0c4e1b7d2f4a6c8e0b1d3f5a7c9e2b", "createdAt": "2026-09-13T12:10:00Z", "bytes": 52428800, "homeMb": 4096, "note": "before the upgrade"}
```

A home is copied only while nothing has it open, so a running session is stopped first, as `stop`
would, and its commands end `interrupted` with `stopped`; the next command starts a new session on
the same home. A request for this sandbox sent while the copy runs waits for it. `bytes` is what the
snapshot takes on the server's disk, and `homeMb` the size of the home it was taken of. A sandbox
that never ran is given the empty home it would have started with.

`note` says what the snapshot keeps, so that whoever lists them later can choose one by more than
its time. It is the caller's own text, kept as given and absent when none was sent: 1 to 200
characters on one line, with no leading or trailing whitespace, or `invalid_request`.

Past `limits.maxSnapshots` it answers `409 conflict`: delete one first. A copy that would leave the
host short of its reserve is `503 unavailable`.

### `GET /v1/sandboxes/{id}/snapshots`

Answers `{"snapshots": [...]}`, oldest first.

### `POST /v1/sandboxes/{id}/snapshots/{snapshot}/restore`

Replaces the home with a copy of the snapshot, stopping a running session first, and answers
`SandboxInfo`. Everything written since the snapshot was taken is gone; the snapshot stays, to be
restored again. The home takes the size it had then, and grows back to the sandbox's `homeMb` at the
next session. A snapshot of a home larger than that raises `homeMb` to its size, since a home never
shrinks.

### `DELETE /v1/sandboxes/{id}/snapshots/{snapshot}`

Deletes the snapshot and answers `204`; the home and the other snapshots stay.

### A new sandbox from a snapshot

`POST /v1/sandboxes` with `from` starts the new sandbox's home as a copy of a snapshot, and answers
once the copy is done:

```json
{"alias": "user-23-attempt-2", "from": {"sandbox": "5f2b9c7d1e3a4f6b8c0d2e4f6a8b0c1d", "snapshot": "9a0c4e1b7d2f4a6c8e0b1d3f5a7c9e2b"}}
```

Only the home comes from the snapshot. Its image, network, environment and everything else come from
the request and the server's defaults, as for any new sandbox. The home is at least as large as the
one the snapshot was taken of: without `resources.homeMb` it takes the larger of that and the
default, and a smaller `homeMb` is `invalid_request`. It is the new sandbox's own from then on —
nothing done in it reaches the snapshot or the sandbox it came from, and either can be deleted
without the other.

The sandbox the snapshot belongs to stays usable while the copy is made, and its session keeps
running. Only deleting it, or that snapshot, waits: either is `conflict` until the copy is done.

## Execs

An **exec** is one command in a sandbox. It runs in the sandbox's session, starting one if needed,
and its output is recorded on the server whatever the client does.

### `POST /v1/sandboxes/{id}/execs`

Starts a command and answers `201` with its first page of output — the same `OutputPage` that
[`GET .../output`](#get-v1sandboxesidexecsexecoutput) returns. Give either `shell` or `argv`:

```json
{"shell": "npm test", "cwd": "app", "env": {"CI": "1"}, "timeoutSeconds": 600}
{"argv": ["python3", "main.py"], "stdin": true}
```

- `shell` is a script for the sandbox shell; `argv` is a program and its arguments, run without a
  shell.
- A relative `cwd` resolves against the home, which is also the default.
- `timeoutSeconds` defaults to `execTimeoutSeconds` from `GET /v1/info`.
- Without `stdin: true` the command reads empty input, so it cannot hang waiting for it.
- `env` names may not start with `REGOLITH_`, which belong to the server.
- An `Idempotency-Key: <1–128 characters>` header makes the start safe to retry: a repeat with the
  same key returns the exec the first attempt started instead of running the command again. The key
  lives as long as that exec's record, which goes once it falls out of the
  [last 50 finished](#get-v1sandboxesidexecs-get-v1sandboxesidexecsexec) of its sandbox: a repeat
  after that starts the command anew, so retry soon, not after many other commands have run.
- `?waitSeconds=` (up to 30) holds the answer until the command finishes or the wait ends. Without it
  the page answers at once and usually holds no frames yet. A short command is then one request:
  `complete` is `true`, and `exec.outcome` says how it ended.

Read on from `nextOffset` while `complete` is `false`. The exec in the page is an `ExecInfo`:

```json
{
  "id": "5b0c3b2e9f7d4c1a8e6f0a1b2c3d4e5f",
  "shell": "npm test",
  "cwd": "/home/sandbox/app",
  "status": "finished",
  "outcome": {"type": "exited", "exitCode": 1},
  "startedAt": "2026-09-13T12:00:00Z",
  "finishedAt": "2026-09-13T12:01:12Z",
  "outputEnd": 48213,
  "outputTruncated": false,
  "stdinOpen": false
}
```

- `status` is `running` or `finished`; `outcome` and `finishedAt` appear once it has finished.
- `outputEnd` is the offset just past the output recorded so far.

### How an exec ends

An exec ends in exactly one `outcome`:

| `outcome.type` | Meaning |
|---|---|
| `exited` | The command exited on its own; `exitCode` holds the code |
| `timed_out` | It ran past `timeoutSeconds` and was stopped |
| `canceled` | `cancel` stopped it |
| `interrupted` | Its session ended under it; `reason` is `stopped`, `session_expired`, `sandbox_deleted`, `server_restarted`, `policy_failed`, `container_exited` or `unresponsive` |

A non-zero exit can carry a `reason` too, when a session limit explains it:

```json
{"type": "exited", "exitCode": 137, "reason": "oom_killed"}
```

| `reason` | Meaning |
|---|---|
| `oom_killed` | The kernel killed a process for exceeding the session's memory limit while the command ran; typically `exitCode` 137 |
| `pids_limited` | The session hit its process limit while the command ran, so a fork failed |

The server compares the session's cgroup event counters at the command's start and end. Commands
running at the same time share those counters, so a kill caused by one can be reported on another
that failed in the same window.

### `GET /v1/sandboxes/{id}/execs`, `GET /v1/sandboxes/{id}/execs/{exec}`

The list answers `{"execs": [ExecInfo, ...]}`, newest first; the server keeps the last 50 finished
execs per sandbox.

A single exec takes `waitSeconds`, up to 30: the request is held until the exec finishes or the wait
ends.

### `GET /v1/sandboxes/{id}/execs/{exec}/output`

Recorded output, from `offset` (default 0). Output is kept on the server whatever the client does,
so a client that lost its connection resumes from the last offset it saw. It comes in two forms.

`tailBytes` instead of `offset` starts near the end: at the earliest frame after which at most that
many bytes of the log remain, or at the last frame when even that one is larger. A failing command
explains itself at the end, and this reads it without the rest. Read on from `nextOffset` as from any
page.

**As JSON**, the default. `waitSeconds` (up to 30) holds the request until new output or the end
arrives; without it the page holds what is recorded now, which may be nothing. `maxBytes` bounds the
page's text, though a page always carries at least one frame when there is one, so a reader can move
past a frame larger than its bound.

```json
{
  "frames": [
    {"kind": "stdout", "text": "compiling...\n", "end": 20},
    {"kind": "stderr", "text": "warning: unused variable\n", "end": 51}
  ],
  "nextOffset": 51,
  "complete": false,
  "exec": {"id": "5b0c3b2e9f7d4c1a8e6f0a1b2c3d4e5f", "status": "running", "outputEnd": 51, "...": "..."}
}
```

Ask again with `offset` set to `nextOffset` until `complete` is `true`: the exec has finished and
nothing more will appear.

`exec` is the exec as the server saw it while it built the page — the same document
[`GET .../execs/{exec}`](#get-v1sandboxesidexecsexec) returns. A client following a command reads its
status, its outcome and its exit code from the page it is already asking for, rather than a second
request after every one.

**As a stream**, with `Accept: text/event-stream`. Each frame is one event, whose `id` is the offset
to resume from, and an `end` event closes the stream with the finished `ExecInfo`:

```
event: stdout
id: 20
data: {"kind":"stdout","text":"compiling...\n","end":20}

event: end
id: 51
data: {"id":"5b0c3b2e9f7d4c1a8e6f0a1b2c3d4e5f","status":"finished",...}
```

Reconnecting with `Last-Event-ID` resumes after that event, whatever `offset` or `tailBytes` the URL
carries; on the first connection either one says where the stream starts. A stream that cannot start
— no such exec, an id that is not the end of a frame — is refused with a problem document like any
other request, never answered with an empty stream.

Either way:

- Frames of one stream keep their order. Stdout and stderr are separate pipes, so the two interleave
  in the order the server read them, which can differ slightly from the order they were written.
- Output beyond the server's cap (`maxOutputBytes`) is dropped from the middle. The log keeps its
  start and, once the exec finishes, a `gap` frame with `droppedBytes` followed by the last part.
  `outputTruncated` is true from the moment the log stops taking output in order, and false again at the
  end if nothing had to be dropped after all. It is also true when the server could not write the log,
  which then just ends early.
- Text is UTF-8; malformed bytes arrive as U+FFFD.

### `POST /v1/sandboxes/{id}/execs/{exec}/stdin`

Raw bytes for the command's stdin, up to 1 MiB per request; `?close=true` closes stdin after
writing. Answers `204`, `404 not_found` for an exec that does not exist, or `409 conflict` when it was
started without stdin, has finished, or its stdin is already closed.

### `POST /v1/sandboxes/{id}/execs/{exec}/cancel`

Sends SIGTERM to every process the exec started, detached ones included, then SIGKILL after five
seconds. Returns at once with `ExecInfo`; canceling a finished exec changes nothing.

A command that ends on SIGTERM is `canceled` at once, and what it left running gets the SIGKILL
afterward. A process that cleared its own environment escapes both signals: the exec ends `canceled` all
the same, ten seconds later, and the process runs on until the session ends. `stop` ends everything.

The signal is delivered by a process started inside the session, so when not even that can start —
the session's process limit is full — cancel stops the session instead, as a timeout does. The exec
still ends `canceled` or `timed_out`; any other command in that session ends `interrupted` with
`unresponsive`.

A session the server can no longer reach is not kept. When its container has exited, the first command
that runs into it ends `interrupted` with `container_exited`, or the lifecycle sweep notices within
15 seconds; when nothing can be started in it with no other command running, the command ends
`interrupted` with `unresponsive`. Either way the next use starts a fresh session on the same home.

## Files

File operations run inside the session, as the sandbox user, and reach exactly what a command could.
Paths are absolute or relative to the home. Like any other use, a file operation starts a session.

| Request | Does |
|---|---|
| `GET /v1/sandboxes/{id}/files/content?path=&maxBytes=&offset=&length=` | The file's bytes, or `length` of them from `offset`, as `application/octet-stream` |
| `PUT /v1/sandboxes/{id}/files/content?path=` | Replaces the file atomically with the body, creating parent directories; returns a `FileEntry` |
| `GET /v1/sandboxes/{id}/files/archive?path=` | The directory as a tar archive written by the sandbox user, as `application/x-tar` |
| `PUT /v1/sandboxes/{id}/files/archive?path=` | Unpacks the tar archive in the body into the directory, creating it; `204` |
| `GET /v1/sandboxes/{id}/files/entries?path=` | `{"path": ..., "entries": [FileEntry, ...], "truncated": false}` for a directory |
| `GET /v1/sandboxes/{id}/files/stat?path=` | One `FileEntry`; a symlink is described, not followed |
| `GET /v1/sandboxes/{id}/files/usage` | `{"totalBytes": ..., "usedBytes": ..., "freeBytes": ...}` for the home |
| `DELETE /v1/sandboxes/{id}/files?path=&recursive=true` | Deletes a file, an empty directory, or with `recursive` a whole tree; `204` |

A `FileEntry`:

```json
{
  "path": "/home/sandbox/notes/today.txt",
  "name": "today.txt",
  "type": "file",
  "size": 17,
  "modifiedAt": "2026-09-13T12:00:00Z",
  "mode": 420
}
```

`mode` is the permission bits as a decimal number: 420 is `0644`.

A listing returns at most 10,000 entries; `truncated` says the directory holds more.

Every transfer is capped at `maxFileBytes`: a file, a part of one, and an archive either way. A read
may set a lower bound of its own with `maxBytes`: a read that would return more than that is refused
with `payload_too_large` before any of it is sent, just as one past `maxFileBytes` is — read a larger
file in parts with `offset` and `length`. A file that grows past the bound while it is sent ends the
response early, and so does an archive that grows past `maxFileBytes`. Only a regular file is read, or
a symlink that leads to one: anything else, such as a fifo, is refused with `invalid_request`, and so is
a file the sandbox user cannot open, before the response starts. The home itself cannot be replaced or
deleted — delete the sandbox for that.

An archive is unpacked by `tar` inside the session as the sandbox user, so it lands only where a
command could write. Members that climb out with `..` are not unpacked, and an archive that has any is
`invalid_request` once the rest of it is. An archive that fails part of the way leaves what it had
unpacked by then.

`freeBytes` in the home's usage is what the sandbox can still write, so a command that needs room can
check first and delete files to make it.

A write outside what the sandbox user can write — the root of a sandbox is read-only, so that is
everything but the home and `/tmp` — is refused with `invalid_request`. A write lands only once its
whole body has arrived: a failed upload leaves the file as it was, and a body shorter than its
`Content-Length` is a failed one. A transfer in which nothing moves for a minute on the sandbox's side is
stopped and is `unavailable`. A home is a fixed-size disk, and
a write it has no room for is refused with `insufficient_storage`; deleting files makes room, while
a larger `payload_too_large` limit would not.

## Publishing

A sandbox can put a directory on the web through the server's [pages role](pages.md). Without one,
these endpoints answer `501 not_implemented`, and `GET /v1/info` says `"publishing": false`.

### `POST /v1/sandboxes/{id}/site`

Publishes a directory of the sandbox and returns its public address.

```json
{"path": "dist", "until": "2026-12-13T12:00:00Z"}
```

`path` is a directory inside the sandbox, relative to the home unless it is absolute. `until` is when
the server takes the site down, and is optional: without it the site gets `defaults.siteDays` from
now, or keeps a longer term it already has. A publish is a use of the site, so the default runs from
the last one the way retention runs from a sandbox's last use, and updating the files never shortens
a term set on purpose. A term in the past, or further than `limits.maxSiteDays` from now, is refused
with `invalid_request`. The response is a `PublishedSite`:

```json
{
  "url": "https://k7m2q9xwtp.sites.example.com",
  "release": "0f1e2d3c4b5a69788796a5b4c3d2e1f0",
  "files": 12,
  "bytes": 48213,
  "publishedAt": "2026-09-13T12:00:00Z",
  "until": "2026-12-13T12:00:00Z",
  "hasIndex": true
}
```

`hasIndex` says whether the directory held an `index.html` at its top, the page the address opens.
A directory without one publishes fine and its link then shows nothing, which is the one mistake
the other numbers cannot reveal: publish the directory that holds the page, not the one above it.

The address is the server's to choose, and it is random on purpose: it is public, so an address built
from the sandbox or from a caller's own identity would hand that identity to everyone with the link
and make every other site on the server guessable from one. It belongs to this sandbox until the site
is taken down, so publishing again keeps the link alive and nobody has to record it.

What goes out is a **snapshot taken now**, not the home. The sandbox keeps changing, its session
stops, and the site stays exactly as it was published.

- Publishing again replaces the site atomically; earlier releases are kept on the pages side for
  rollback.
- The pages role's caps — files, file size, total size — are checked before anything is copied out
  of the sandbox, and again while it is: a directory that grows under the copy is refused the moment
  it passes a cap. A directory whose files change while they are copied is refused with `conflict`;
  publish once the build has finished.
- The files are read as the sandbox user, so the snapshot holds exactly what a command could read.
  A file or directory whose name starts with a dot fails the whole publish with `invalid_request`.
  Symlinks are left behind, not followed.
- A first publish that fails takes down whatever it may have put up, as long as the pages role answers; one
  that updates a site leaves the release that was there, or the new one whole.
- A sandbox has one site, and a site belongs to one sandbox: there is no name to collide over, and
  nothing can replace a site it did not publish.
- A site lives until its term, a takedown or deleting the sandbox, whichever comes first. A site
  that is published again lives on from there; a client that wants a term of its own — one that
  sells hosting by the period, say — names it, and moves it on as each period is paid for.
- The term is the truth. Past it the site is gone wherever it is read, whether or not the sweep has
  taken it down yet: `GET` answers `not_found`, `PATCH` has nothing to move, and publishing again is
  a new site at a new address, the old one taken down first. `DELETE` takes a lapsed site down too.
- While the site is up, retention takes only the sandbox's home, never the record: the site keeps
  its address, and the next use of the sandbox starts an empty home (see `homeReleasedAt`).

### `PATCH /v1/sandboxes/{id}/site`

Moves the site's term, later or earlier, and answers the `PublishedSite` with its new `until`; a
field left out stays as it is:

```json
{"until": "2027-01-13T12:00:00Z"}
```

The same bounds as on publishing apply. It answers `404 not_found` when nothing is published, or
when the site is past its term.

### `GET /v1/sandboxes/{id}/site`, `DELETE /v1/sandboxes/{id}/site`

What this sandbox has published, and taking it down. Both answer `404 not_found` when it has nothing.
`DELETE` answers `204` and leaves the sandbox and its files untouched; what was served is gone, and
publishing again gives the sandbox a new address.

## Not in v1

Left out on purpose, each with room in the protocol: credential brokering in network policy, a
start command with a readiness probe, preview URLs for ports, an archived state for idle homes,
lifecycle webhooks, PTY over WebSocket, and an MCP adapter.
[Architecture](architecture.md#what-v1-leaves-out) sketches how each would fit.
