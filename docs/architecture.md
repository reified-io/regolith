# Architecture

How Regolith is put together: the modules, the server's layers, the lifecycle of sessions and
commands, what is stored where, and what the server does at startup. It is written for people
changing the code; to use Regolith, the [API](api.md) and [configuration](configuration.md) are
enough.

## Modules

```
protocol   wire types of /v1 and of the pages intake — the contract
server     the control plane
pages      the public role: published sites and the intake that receives them
egress     the proxy behind domain rules, which the control plane runs from its own image
sdk        Kotlin client (protocol + Ktor client)
images     the server image, and the base and full sandbox images
skills     the Agent Skill for using a Regolith server
```

`protocol` depends on nothing but kotlinx.serialization, so any JVM client can use the types without
the SDK. The server's API tests drive it through the real SDK, which keeps the two honest with each
other.

## Server layers

```
   http                docker · store · publish
    │                            │
    ▼                            │ implement
   app ─────────▶ ports ◀────────┘
    │
    ▼
   domain · output · config
```

Dependencies point inward:

- `domain` is the model and its invariants, with no I/O.
- `ports` are the interfaces the application needs from the world.
- `app` holds the use cases.
- The adapters implement ports or call the application, and never each other: `http` (Ktor, the only
  layer that knows the `/v1` wire types), `docker`, `store` and `publish` (the pages intake, over
  `protocol.pages`).

`Main.kt` builds every object once, by hand, and dispatches the server's commands; `ops` holds the
operator commands that are not the API. Both may use every layer, and no layer may use them.
`ArchitectureTest` checks the imports.

| Port | Production adapter | What it owns |
|---|---|---|
| `SandboxRuntime` | `DockerRuntime` | Session containers, the commands in them, their files, network attachment |
| `HomeStore` | `HomeDisks` | Fixed-size homes on loop devices, and their snapshots |
| `NetworkEnforcer` | `HostFirewall` | The host network floor, each sandbox's policy, and the egress proxy behind domain rules |
| `StateStore` | `FileStateStore` | Records and output logs |
| `SitePublisher` | `PagesPublisher` | Releases sent to the pages role |

`HomeDisks` and `HostFirewall` do their privileged work through **helper containers** (`Helpers`):
short runs of the server's own image with exactly the capability one fixed script needs. The server
resolves that image to an id at startup — from `REGOLITH_HELPER_IMAGE`, or by inspecting the
container it runs in — so what it checks and what it runs come from one build.
[Security](sandbox-security.md) describes both.

`HostFirewall` also runs the **egress proxy** from that image, for as long as the server runs: a
process in the host's network namespace with no capability, attached to the server's own stdin,
which takes the whole table of domain rules on every change and acknowledges it before the rules
that redirect to it move. When the server goes, its stdin ends, and so does the proxy.

## Sandboxes and sessions

`Sandboxes` is the registry and the owner of each sandbox: its record in memory, persisted on every
change, and one lock. Everything that reads a record and then acts on it does both under that lock —
starting a session, changing a policy, taking a snapshot, deleting — so a session always starts from
the record as it is now, never from a copy taken before a change. `Sessions` is the pool of running
containers, at most one per sandbox and `REGOLITH_MAX_SESSIONS` in total; it keeps no lock of its own
per sandbox and is driven by `Sandboxes`, under the sandbox's lock. Work that runs long — a command, a
file transfer, a publish upload — takes a lease while holding the lock and keeps only the lease, so it
never keeps the sandbox from being stopped.

**Three names, none of them the same thing.** The `SandboxId` is the server's, and everything is
addressed by it: the API path, the container, the volume, the record. The `Alias` is the caller's own
identity for what the sandbox holds, kept in an index beside the records so a caller finds its
sandbox again without a table of its own. The `SiteLabel` is public, made at random when a sandbox
first publishes and kept with its record, so an address gives away neither the other two nor each
other. Keeping them apart is why none of them can leak into somewhere it does not belong.

Starting a session, under the sandbox's lock:

1. Check the health gates.
2. Resolve the sandbox's image against the catalog.
3. Take a slot. If none is free, reclaim the longest idle session of a sandbox whose lock is free now:
   a held lock is skipped, never waited for, because its holder may itself be waiting for a slot.
4. Open the home.
5. Start the container on that image with an idle entrypoint, attached to the sandbox network, in place
   of any container an earlier start left behind, which went before the home was opened. A
   `none` session is detached again here, before anything runs in it: Docker never connects a
   container started in its own `none` mode to anything afterward, and the policy may change.
6. Apply the network policy to its address.
7. Publish the session.

Starts of different sandboxes run side by side; the slot is given back when the session ends, or when
its start fails. A session leaves the pool only once its container is gone: one whose container could
not be removed stays, marked as ending, holding its slot and leasing nothing, and the lifecycle sweep
tries the stop again every tick. A container the server forgot would run on with nothing watching it.

Nothing of the caller's can run before step 6. Commands only arrive through a lease on a published
session, and until its policy is applied the container's address matches no policy and reaches
nothing. If the container does not start, or its policy cannot be applied, it is removed and the request
fails; one that will not go joins the pool as ending, like any other stop that failed.

Homes made, grown or copied side by side each keep back, beside the host reserve, the space the
others are taking at that moment, since the helper checks for room and takes it under one home's lock
only. A copy counts the size of the home its snapshot was taken of, which a restore may have shrunk
since.

**The image.** A sandbox records an image policy, not an image: the server's default, a repository
it tracks, or one pinned reference. Step 2 applies it against `ImageCatalog`, which answers with a
reference from the configured images and nothing else, so an upgraded server hands its sandboxes a
newer image at their next session while a pinned sandbox stays where it is. The running session
keeps the image it started on, and `SandboxInfo` reports both that one and the next. A tracked
repository the configuration stopped offering resolves to nothing and the session start fails,
rather than quietly starting on another image; `doctor` names such sandboxes.

**Leases.** Work holds a `Lease` while it runs: an exec from its start to its recorded outcome, a
file operation for its duration. A session with a lease is never reclaimed or stopped for being idle
— only stopped explicitly, by deletion, at its maximum lifetime, or by the network guard. A
background process started by a finished command holds no lease, and ends with its idle session.

**Changing the policy of a running session.** To `none`, the policy is released and the session
detached. From `none`, the session is attached and the policy applied to its new address, its processes
paused from one to the other: the address may be one a session that has just died gave back, whose rules
are in force until the sweep finds out. A session that cannot be given its rules is ended without its
processes running again. Otherwise
the policy is replaced in place. The record is the policy asked for: when the running session cannot
be given it, the session is stopped with `policy_failed` rather than left on the one it had, and the
next session starts under the new one or does not start.

**Snapshots.** A snapshot and a restore work on a home that nothing has open. The sandbox's session
is ended and its lock held until the copy is done, so a command sent meanwhile waits rather than
attaching the home under the copy. A new sandbox's home made from a snapshot copies the snapshot, not
the home, so the source sandbox keeps its session: its lock is held only to pin the snapshot, and
until the copy is done deleting that snapshot or the source sandbox is `conflict`. That home exists
before its sandbox's record does, so a note of it is on disk first: a server that dies in between deletes
the unfinished home at its next start instead of taking it for somebody's files.

**Use.** Retention counts from `lastUsedAt`: the last request for the sandbox or, once its session has
ended, the end of the last work in it. It is written at most once a minute, so after a restart a sandbox is
kept for at least its idle window, whatever its record says.

**Deleting.** A delete takes two steps, so the commands of the session it ends can record how they
ended. Under the lock, the sandbox stops admitting work — anything that arrives after is `not_found` —
and its session ends. Once the leases of that session are closed, the home and the records go, under the
lock again, and the site after them. An alias is free from the first step on, so a server that dies in
between can find it on two records, and leaves it to the newer sandbox. Once begun, a delete runs to its end whatever cancels its
caller; one that fails gives the sandbox back, its home read as released if it was already destroyed,
and its alias kept only if no create of that alias is under way. A second delete waits for the first.
A publish still under way when its sandbox goes finds it gone when it comes to record the site, and
takes down what it just put up. Retention deletes the same way, deciding again under the lock whether
the sandbox is still due: a use that came in since the sweep looked keeps it.
The record lists the snapshots; the copies themselves live in the home's disk volume, and a home
that goes takes them with it.

**Guards.** Two loops stop sessions from outside the request flow. Each stop names the session it
was decided about and is checked again under the sandbox's lock, so a session started or used since
is never the one that ends:

- The lifecycle sweep ends idle and expired sessions.
- The **CPU guard** reads each session's cgroup counter every 30 seconds and adds up only the CPU
  spent over intervals with no activity at all — no lease at the tick, none taken or released since
  the last one. A command's own work never counts, but a process it left running does. Past
  `REGOLITH_UNATTENDED_CPU_SECONDS`, the session is stopped if it is still idle.

Every stop records its reason, which `SandboxInfo.lastSessionEnd` reports. A session holds the reason
it is ending from before its container goes, and a command that dies with it reports that reason.

## Execs

```
start ──▶ lease session ──▶ docker exec ──▶ pumps: stdout, stderr ──▶ output log
                                  │
               exit / timeout / cancel / session ended
                                  │
            drain window ──▶ detach ──▶ finish log ──▶ record outcome ──▶ release lease
```

- **Outcome precedence.** The reason a session was ending when the command ended wins, then a cancel,
  then the timeout, then the exit code. So a stopped session records `interrupted: stopped`, not the
  137 its killed processes report; a command whose own cancel or timeout had to end the session keeps
  saying `canceled` or `timed_out`.
- **Always finished.** Whatever goes wrong while a command is followed, it is let go of, its log is
  finished after its pumps' last frame, and its lease closed. An outcome that cannot be written is kept
  in memory and answered from there, so the exec never reads as running again, and the lifecycle sweep
  tries to write it until it can; on disk the record stays unfinished meanwhile, and a restart closes it
  as `server_restarted`. A command that cannot start leaves
  neither a record nor a log behind. An exec that cannot be followed never keeps its
  session busy.
- **Threads.** Each command's two output pumps block a thread each for its whole life. They run on a
  dispatcher of their own, sized for the most commands the server allows, so no number of quiet
  commands takes the threads every docker call and record write needs.
- **Exit causes.** When a command starts, the session's `memory.events` and `pids.events` counters
  are read in the background; when it exits non-zero, they are read again. A grown `oom_kill` count
  makes the outcome `exited: oom_killed`, otherwise a grown `max` count makes it `pids_limited`. The
  counters belong to the whole session, so a concurrent command can take the blame for its
  neighbor. A failed read only leaves the reason out.
- **Environment.** A command gets the sandbox's `env` as it was when its session started, and its own
  over it. None of it is set on the container, where the server's helpers would take it too.
- **Signals.** Each exec carries `REGOLITH_EXEC_ID` in its environment. Cancel and timeout send
  SIGTERM, then SIGKILL after a grace period, to every process in the session carrying that marker —
  detached descendants included, which get it even when the command itself ended at once. A command that
  outlives both shed the marker: it is let go of, and stopping the session is what ends it.
- **Drain window.** A detached child inherits the output pipes and can hold them open forever. After
  the command itself ends, output gets two seconds to drain; then the local client is detached and
  the log finished. A log that cannot be written any more does not stop the reading: the rest of both
  pipes is drained and dropped, so the command never stalls on it, and the log ends at its last whole
  frame, marked truncated.
- **Idempotency.** A start with a known key returns the existing exec. Keys are kept with the exec
  record, so they last as long as the record.
- **Retention.** The last 50 finished execs per sandbox are kept, records and logs.
- **Restart.** Sessions do not survive a server restart. On startup, unfinished records are closed
  as `interrupted: server_restarted`, and their logs are cut back to the last whole frame. One past the
  output cap has lost the tail it held in memory, which its record has said since it got there.

## The output log

One file per exec, holding a sequence of frames:

```
0xFE  kind (1 = stdout, 2 = stderr, 3 = gap)  length (u32, big-endian)  payload
```

- An offset is the byte position of a frame boundary. Clients resume from any frame's `end`.
- Stdout and stderr payloads are always valid UTF-8: the writer holds back a character split across
  two reads and replaces malformed bytes. `0xFE` never occurs in UTF-8, so a reader rejects an
  offset that does not start a frame.
- Readers read only up to the end the writer has published, never to the file's length, which may
  include a frame still being written.
- A reader can start near the end: the earliest frame after which a given number of bytes remain is
  found by walking the frame headers alone.
- The log is capped. Output fills it from the start until only the tail budget remains; after that
  the newest bytes are kept in memory, and on finish the writer appends a gap frame with the dropped
  count, then that tail. A failing command explains itself at the end, so the end is never what gets
  dropped.

## State

`FileStateStore` keeps JSON records under `REGOLITH_STATE_DIR`:

```
lock                              exclusive: one server per directory
namespace                         the namespace this directory belongs to
sandboxes/<id>/sandbox.json
sandboxes/<id>/execs/<exec>.json
sandboxes/<id>/execs/<exec>.log
unfinished/<id>                   a home being made from a snapshot, for a sandbox not yet recorded
unfinished/<id>-<snapshot>        a snapshot being taken, not yet recorded
publish/<uuid>                    the snapshot of a publish under way
```

Each record is the domain model wrapped with a schema number. There are no migrations: changing a
persisted domain type raises `FileStateStore.SCHEMA`, and a server refuses records of another
schema. Writes go to a temporary file that is synced, renamed into place, and followed by a sync of
the directory, so a crash leaves the old record or the new one and never an empty file. A delete removes
`sandbox.json` first: a directory without one is what a delete cut short left, and goes at the next start.

## Startup and shutdown

Startup runs its preconditions before the API listens, and any failure exits:

1. Open the state directory: take the lock, check the namespace.
2. Resolve the helper image.
3. Load sandboxes.
4. Refuse to start while a home exists that no sandbox record claims, or whose name holds no
   sandbox id (see [security](sandbox-security.md#homes)); `orphans` resolves the first, and an
   operator the second. It comes before anything touches a container, so a server started by mistake on
   another state directory does not end the sessions of the one that is running.
5. Close unfinished exec records, and delete the snapshots of publishes cut short.
6. Initialize the runtime: refuse a Docker host that host firewall rules cannot police (see
   [security](sandbox-security.md#the-network-floor)) or that cannot hold a container to its limits,
   remove containers left by a previous run of this namespace, and ensure the sandbox network exists.
7. Release home attachments left by a previous run, and delete the homes and snapshots it noted as being
   made and never finished.
8. Install the network floor and start the egress proxy, and prove both with a control listener and
   throwaway probes.
9. Check host storage. Short of it, the server starts and refuses new sessions until there is more.

Then five loops run in the background:

| Loop | Every | Does |
|---|---|---|
| Lifecycle sweep | 15 s | Ends sessions whose container has exited, stops idle and expired sessions, takes down sites past their term, deletes sandboxes past retention — only the home of one whose site is up |
| Storage guard | 10 s | Fails the `storage` health check, and with it new sessions, while free space is below the reserve; an upload lands in a home, which takes no host space |
| CPU guard | 30 s | Stops sessions that burn CPU with nothing of their own running, and idle sessions it could not read on two ticks running |
| Network guard | 5 min | Re-reads the firewall and repairs drift in place; a floor it cannot repair is installed again from the start |
| Egress watch | 10 s | Starts the egress proxy again when it has exited while a session's policy names domains; those sessions reach nothing by name until it is back. A start that fails is not tried again for a minute |

Once, alongside them, the server pulls every image in its catalog. A session start would pull what
it needs anyway, but it holds the session capacity while it does, so after an upgrade that changed
the images each sandbox in turn would wait for a download.

A floor the network guard cannot repair in place stops every session, which would otherwise run
unconfined, and is then installed and proven again the way it was at startup: the sandbox network
itself may be gone — `docker network prune` takes it as unused between sessions, and the bridge the
floor hangs off with it — and the runtime makes it again. New sessions are refused meanwhile; one
already under way finishes first and is stopped with the rest before the floor goes back. A session
that will not stop is never left under a floor put back around it: the next pass starts over, and the
check reports healthy again only once the floor is installed. Only a floor that cannot be
re-established either latches the `network` health check to failing; the latch does not clear on its
own.

On shutdown the API stops accepting requests, every session is stopped, side by side, and the commands
that ran in them are given fifteen seconds to be recorded as `interrupted: server_restarted` before the
state lock is let go of; the next start closes whatever record that left.
`compose.yaml` gives all that two minutes, where Docker's own ten seconds could cut it short.

## Commands

The server image runs one program, which takes a command:

| Command | Does |
|---|---|
| `serve` (the default) | Runs the control plane API |
| `pages` | Runs the public role: serves published sites and takes releases in (see [pages](pages.md)) |
| `egress` | Runs the egress proxy behind domain rules; the control plane starts it itself, from its own image |
| `doctor` | Checks the host against every startup precondition and prints each check with its fix; exits 1 if one would stop the server |
| `orphans` | Lists homes that no sandbox record claims, homes whose name holds no sandbox id, and sites the pages role serves for no record |
| `orphans adopt` | Gives each orphaned home a record again: default settings, its own size, label `regolith.adopted=true` |
| `orphans delete` | Deletes orphaned homes and their files, and takes orphaned sites down. When the state directory records no sandbox at all, which a wrong one does not either, it has to be `orphans delete all` |

`doctor` changes nothing — no rule, no loop attachment, no pull, no lock — so it can run beside a
live server. It checks:

- the Docker daemon, that it is a rootful engine programming iptables, and cgroup v2 with memory,
  pids and CPU limits;
- the helper image and the sandbox images;
- the netfilter backend and hook positions, and a LAN control for the network proof;
- loop devices and free space;
- the state directory, its namespace, and orphaned homes;
- when one is configured, whether the pages role answers, accepts this server's token, and serves
  no site that no record here claims — one left by a lost state directory, or by a sandbox deleted
  while the role was unreachable.

`orphans` reads records off disk and takes no lock, so it answers beside a running server.
`orphans adopt` and `orphans delete` write records, so they take the state lock and need the server
stopped. The lock is the state directory's, so they also refuse while any container of the namespace
runs: then a server is running, on another directory.

## Pages

The `pages` role is a second deployable from the same image, normally on a machine with a public
address. It shares the project's conventions — a token, problem documents, atomic writes, a file
store — and nothing else: it holds no Docker socket, starts no container, and has no route that runs
anything.

```
visitors       ──▶ public listener ──▶ manifest lookup ──▶ blob
control plane  ──▶ intake listener ──▶ release         ──▶ activate (atomic pointer)
```

- **Content-addressed.** A release is a manifest of `path → sha-256, size, content type`, plus blobs
  named by their hash. Publishing the same file twice stores one blob, and a rollback is a pointer.
- **A snapshot the sandbox user takes.** The control plane lists the directory, refuses what the
  role's caps would refuse, then streams it out as a tar archive written by `tar` inside the session,
  unpacked on the server under the same caps while it arrives. Nothing reads the home as root, and
  nothing lands on the server's disk that the caps would not allow.
- **Serving is a map lookup.** A request path becomes a manifest key; nothing maps it onto a
  filesystem path, so traversal, symlinks and dotfiles are not a class of bug that exists here.
- **Two listeners.** The public one only reads. The intake takes the token and binds to the loopback
  address by default, so publishing has no public endpoint unless an operator gives it one.
- **Verified while it arrives.** Bytes are hashed as they are written and refused if they do not
  match the name they were sent under; a release goes live only once every file it names is stored.

[Pages](pages.md) covers deploying and operating it.

## What v1 leaves out

Each of these can be added without reshaping what exists:

- **Credential brokering** in network policy — the egress proxy terminating TLS for brokered
  domains with a per-sandbox CA and injecting headers, so a sandbox uses a token it never sees, and
  sees inside the connections it now only matches by name. `NetworkAllow` is an object so it can
  join it.
- **A start command with a readiness probe** — a process started with every session, its output an
  ordinary exec, ready when a TCP port answers or a command succeeds.
- **An archived state** — compress an idle home instead of keeping it preallocated; a snapshot's
  sparse copy is most of the way there.
- **Preview URLs** for ports, **lifecycle webhooks**, **PTY** over WebSocket, and an **MCP**
  adapter.
- **A stronger runtime** (`runsc`, Kata) for session containers, selectable per server. Helpers keep
  the default runtime: host networking, loop devices and `iptables-restore` are what a sandboxed
  kernel does not do. The cgroup counters and `/proc` that the CPU guard, exit causes and signals
  read have to be proven under it first.
