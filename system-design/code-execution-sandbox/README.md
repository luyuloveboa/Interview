# Code Execution Sandbox · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/J4S2buHJGXNTinkKtKPQUz · PDF: [code-execution-sandbox.pdf](code-execution-sandbox.pdf)

> Part 2 · Design: Firecracker microVMs from a warm pool, sticky sessions, hard limits on everything

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Users, or an AI agent acting for them, submit code (Python, JavaScript, shell, …) and get back stdout, stderr, exit code and any files written
2. Code runs isolated, with CPU, memory, disk and time limits, and can't reach other users' data or our internal network
3. A session keeps its state (files, installed packages, running interpreter) across calls, so an agent can work in steps

Below the line: GPUs, GUI or browser sandboxes, persistent workspaces beyond a day

### Non-functional requirements

- **Security first:** all code is untrusted; escaping the sandbox or reaching another tenant is a serious incident
- **Fast start:** a new session is ready in < 300 ms p95; a call in an existing session adds < 50 ms overhead
- **Availability:** 99.9%; losing one host loses only the sessions on it
- **Scale:** \~100k concurrent sessions, \~5k executions/s at peak; most run for seconds, sessions idle out after \~10 min

### API

**Core**

- POST /sessions {image: "python-3.12", size: small | medium | large, egress?: false} → session_id
- POST /sessions/{id}/exec {exec_id, code | command, timeout_s} → {stdout, stderr, exit_code, duration} (streamed for long runs); a repeated exec_id returns the first result (or status `unknown` if an agent restart lost it), never runs twice
- GET /sessions/{id}/executions/{exec_id} → status and result (after a dropped connection)
- PUT / GET /sessions/{id}/files/{path} (upload inputs, fetch outputs) · DELETE /sessions/{id}

**Below the line**

- Snapshots to resume a session later

Auth: API key or the agent platform's service token; each session belongs to one tenant

### Entities

**Core**

- **session**: session_id PK, tenant_id, image, size class (vCPU, memory, disk), egress on/off, host_id, vm_id, state (starting / ready / busy / idle / gone), last_used_at
- **execution**: (session_id, exec_id) PK (exec_id from the client), code hash, status (queued / running / done / failed / unknown), exit_code, stdout / stderr (capped, large output to S3), started_at, finished_at

**Used by the deep dives**

- **image** (DD2): image_id, size class, root filesystem + memory snapshot location, version
- **host** (DD3): host_id, zone, free vCPU and memory, warm VMs per image, health
- **tenant quota** (DD4): max concurrent sessions, CPU-seconds per day, egress allowed

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · run code:** API → Execution service, which starts a Docker container from the language image on a worker host, runs the code, and returns stdout, stderr and the exit code

**Core 2 · isolation:** the container has CPU and memory limits and no network

**Core 3 · sessions:** the container is kept running between calls; the service remembers which host has it

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. Containers share the host kernel: one kernel bug lets hostile code escape to the host and every other tenant
2. Starting a container and an interpreter takes seconds, not 300 ms
3. Calls must reach the host that holds the session; hosts fill unevenly and die
4. Fork bombs, crypto mining, huge outputs and outbound attacks can hurt neighbors and us

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Isolation: a microVM per session

![Step 1 · DD1 Isolation: a microVM per session](diagrams/step-1.png)

#### DD1 · Assume every program is hostile

**Problem:** we run arbitrary code from anyone; a container boundary is only the shared Linux kernel, a large attack surface

**Changed:** each session runs in its own Firecracker microVM; the host agent manages VMs

- Firecracker (KVM): each session gets its own guest kernel; the host exposes only a few virtual devices (virtio block, vsock, optionally net). An escape needs a hypervisor or KVM bug, a much smaller surface than the kernel's syscalls
- The VM process runs under a jailer (unprivileged user, chroot, seccomp, cgroups), so a bug in Firecracker's own code lands in an empty jail; a KVM bug in the host kernel is the residual risk, hence the dedicated hosts below
- Inside the VM a persistent interpreter (kernel) runs as an unprivileged user; root filesystem read-only, writes to a per-session overlay disk with a size cap
- Network: none by default (no NIC). Sessions created with egress get a tap device in an isolated network namespace whose only route is the egress proxy (allowlist, rate limits); metadata endpoints and our internal ranges are never reachable
- The host agent talks to the guest over vsock (run this, stream output), never over a network
- Hosts are bare-metal (Firecracker needs KVM), dedicated to sandboxes, with no credentials, in separate accounts and networks from production

**Why microVMs, not containers or gVisor:** VM-level isolation at near-container speed (\~125 ms boot, \~5 MB overhead); gVisor is a good middle ground but still shares more with the host

**When things fail:** a VM crashes or hangs → the agent kills it; the call returns an error and the session is marked gone

### Step 2 · DD2 Fast start: warm pool and snapshots

![Step 2 · DD2 Fast start: warm pool and snapshots](diagrams/step-2.png)

#### DD2 · Ready in < 300 ms

**Problem:** booting a VM, then starting Python and importing common libraries takes 1–3 s; the target is < 300 ms

**Added:** warm pool per (image, size class, egress) on every host; images as root filesystem + memory snapshot

- Each image is built ahead of time per size class: boot, start the interpreter, import common packages, then take a Firecracker snapshot (memory + device state). Restoring takes \~20–50 ms
- Every host keeps a pool of restored VMs per popular (image, size, egress) waiting; a new session claims one (\~10 ms) and the agent restores a replacement in the background. Memory and vCPU are fixed per size class, which is why sizes, not arbitrary limits, are offered
- Restored VMs must differ: Firecracker's VM generation id tells the guest it was restored; the guest agent then reseeds the kernel RNG, Python's random and OpenSSL, and refreshes the clock before running any user code. Python's hash seed is fixed at interpreter start, so clones of one snapshot share it: acceptable, since it only guards against hash flooding and each VM serves one tenant
- Restored memory is paged in lazily from the host's NVMe; the agent pre-touches the interpreter's hot pages so the first call meets the < 50 ms overhead
- Pool size follows the recent arrival rate: assuming \~100k sessions living \~15 min ≈ \~110 starts/s on average, \~300/s at peak ≈ \~3/s per host, so \~30 s of peak starts is \~90 warm VMs per host (\~3% of its memory, as they share snapshot pages), \~15 for each of the few popular keys; restores take \~20–50 ms, so the pool mainly absorbs bursts; a rare image restores on demand from NVMe (\~100 ms), or from S3 if not cached (seconds); new image versions are pre-warmed on hosts before switching

**Why snapshots:** the expensive part is interpreter start and imports, not the VM; a snapshot skips both

**When things fail:** a host's pool runs dry → restore on demand (slower start); the placement (DD3) prefers hosts with warm VMs

### Step 3 · DD3 Sessions: sticky routing and placement

![Step 3 · DD3 Sessions: sticky routing and placement](diagrams/step-3.png)

#### DD3 · Send each call to its session's VM

**Problem:** a session lives on one VM on one host; every call must reach it, hosts must fill evenly, retries must not run code twice, and a host failure must be handled cleanly

**Added:** Scheduler (placement), Session store (Postgres, cached in Redis), routing through the host agent

- Placement: on create, the API asks the Scheduler, which picks a host in the tenant's region with a warm VM of that key and free memory (least-loaded of a few random candidates); the host agent claims the VM atomically, so two Schedulers can't take the same one, and releases a claim not confirmed within \~10 s. The API writes session_id → (host, vm) to Postgres (source of truth), cached in Redis
- Calls: the API looks up the session (Redis, then Postgres) and forwards to the host's agent, which runs the code over vsock
- Idempotent exec: before running, the agent records the exec_id on local disk (fsync) and reloads those records after a restart; an exec that was started but has no result asks the guest (which keeps its own record) and, if the guest can't tell, becomes `unknown`: returned to the caller as such and never re-run (a still-queued one is failed as not run); it keeps recent results and writes execution rows to Postgres asynchronously (partitioned by day, kept \~2 days; output over 64 KB in S3), off the exec path; a repeated exec_id returns the stored or running result, and GET /sessions/{id}/executions/{exec_id} reads the agent's local record first, then Postgres, so it works before the async row lands; on a lost host it returns the Postgres row if present, else "session lost"
- One exec at a time per session: a second is queued (or 409 if asked not to queue)
- Capacity: \~100k sessions at 1–2 GB is 100–200 TB if fully touched; snapshot pages are shared copy-on-write and idle VMs ballooned down, so a 1.5 TB host holds \~2–3k sessions → \~35–50 hosts by memory. CPU is the real limit: 5k execs/s × \~2 s ≈ 10k busy vCPUs, \~1 per core without cross-tenant SMT sharing → ≥ 100 hosts of \~96 cores. Placement uses both
- Idle sessions (\~10 min without an exec) are destroyed; a 24 h cap ends any session
- Host lost (no heartbeats) → its sessions are marked gone; the next call returns "session lost" and the client recreates it

**Why sticky:** the session's state is the VM's memory and disk; moving it per call costs far more than routing to it

**When things fail:** Redis down → lookups go to Postgres; Postgres down → existing sessions keep working from the cache, new ones wait

### Step 4 · DD4 Abuse and noisy neighbors

![Step 4 · DD4 Abuse and noisy neighbors](diagrams/step-4.png)

#### DD4 · Contain abuse, keep neighbors fast

**Problem:** some code is hostile or just careless: fork bombs, infinite loops, filling the disk, mining crypto, flooding stdout, attacking the internet from our IPs, probing neighbors through side channels

**Added:** limits at every layer, per-tenant quotas, the egress proxy, abuse detection

- Per exec: on timeout (default 30 s, max \~10 min) the agent interrupts the running code (SIGINT to the kernel), keeping the session's state; if it doesn't stop within a few seconds, the kernel is killed and restarted and the caller is told its in-memory state is lost. Output capped (64 KB inline, the rest to S3, then truncated)
- Per VM: memory fixed by size class (an out-of-memory kills only the guest's process); disk overlay capped; process count limited inside the guest
- Per host: each VM has a cgroup CPU quota; Linux core scheduling with a cookie per tenant keeps VMs of different tenants off sibling hyperthreads, closing the main cross-tenant side channel
- Per tenant: max concurrent sessions and CPU-seconds per day (counters in Redis, fed by host agents' reports through the API; not drawn); new or free tenants get small limits and no egress
- Egress: only through the proxy, with allowlisted domains, bandwidth caps and logging
- Detection: sustained full CPU with mining-like patterns, scanning attempts at the proxy → kill the session and flag the tenant
- Hosts are recycled from a clean image every \~2 days: a host stops taking new sessions, its last ones end within the 24 h cap, then it's reimaged

**Why limits everywhere:** each layer catches what the one inside it missed; no single limit is trusted to hold

**When things fail:** a host behaves oddly (unexpected processes, integrity check fails) → drain it, keep it for forensics, replace it
