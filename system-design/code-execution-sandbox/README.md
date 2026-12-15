# Code Execution Sandbox · system design, step by step

**Company tags:** `OpenAI` `Google`

Whiteboard (Claude artifact): https://claude.ai/artifact/D3T5AeHbhpSDyALQG3zqch · PDF: [code-execution-sandbox.pdf](code-execution-sandbox.pdf)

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
- POST /sessions/{id}/exec {exec_id, code | command, timeout_s} → {stdout, stderr, exit_code, duration} (streamed for long runs); a repeated exec_id returns the first result or its status (unknown if a crash left it unclear), never runs twice
- GET /sessions/{id}/executions/{exec_id} → status and result (after a dropped connection)
- PUT / GET /sessions/{id}/files/{path} (upload inputs, fetch outputs) · DELETE /sessions/{id}

**Below the line**

- Snapshots to resume a session later

Auth: API key or the agent platform's service token; each session belongs to one tenant

### Entities

**Core**

- **session**: session_id PK, tenant_id, image, size class (vCPU, memory, disk), egress on/off, host_id, vm_id, state (starting / ready / busy / idle / gone), last_used_at
- **execution**: (session_id, exec_id) PK (exec_id from the client), code hash, status (queued / running / done / failed / unknown), lease_until (DD3), exit_code, stdout / stderr (capped, large output to S3), started_at, finished_at

**Used by the deep dives**

- **image** (DD2): image_id, size class, root filesystem + memory snapshot location, version
- **host** (DD3): host_id, zone, free vCPU and memory, warm VMs per image, last heartbeat
- **tenant quota** (DD4): max concurrent sessions, CPU-seconds used today, egress allowed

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

- Firecracker (KVM): each session gets its own guest kernel; the host exposes only a few virtual devices (virtio block, vsock). An escape needs a hypervisor or KVM bug, a far smaller surface than the kernel's syscalls
- The VM process runs under a jailer (unprivileged user, chroot, seccomp, cgroups), so a Firecracker bug lands in an empty jail
- Inside the VM the interpreter runs as an unprivileged user; root filesystem read-only, writes go to a capped per-session overlay disk
- Network: no NIC by default. Egress sessions get a tap device whose only route is the egress proxy; metadata endpoints and internal ranges are never reachable
- The host agent talks to the guest over vsock, never over a network; hosts are bare-metal, dedicated, credential-free, in separate accounts from production

**Trade-off:** I chose Firecracker microVMs because they give VM-level isolation at near-container speed (\~125 ms boot, \~5 MB overhead) and a tiny device surface. gVisor also works and is better when hosts can't expose KVM (most cloud VMs) or density matters more; I'd switch if we had to run on nested-virt-less cloud instances.

**When things fail:** a VM crashes or hangs → the agent kills it; the call returns an error and the session is marked gone

**In the interview:** "All code is untrusted, and a container boundary is just the shared Linux kernel. So every session gets its own Firecracker microVM with its own guest kernel; the host exposes only a few virtual devices, so an escape needs a hypervisor or KVM bug. The VM process runs under a jailer, so even a Firecracker bug lands in an empty jail. Inside, the interpreter runs unprivileged on a read-only root. There's no NIC by default; egress sessions only route to the egress proxy, and the host agent talks to the guest over vsock, never the network. I chose Firecracker over gVisor because it gives VM isolation at near-container speed; I'd switch to gVisor if we had to run on cloud instances without nested virtualization. If a VM crashes or hangs, the agent kills it, the call errors and the session is marked gone. Here I'd do the math: about 125 ms boot and 5 MB overhead, so 100k sessions cost only about 500 GB of overhead."

### Step 2 · DD2 Fast start: warm pool and snapshots

![Step 2 · DD2 Fast start: warm pool and snapshots](diagrams/step-2.png)

#### DD2 · Ready in < 300 ms

**Problem:** booting a VM, then starting Python and importing common libraries takes 1–3 s; the target is < 300 ms

**Added:** warm pool per (image, size class, egress) on every host; images as root filesystem + memory snapshot

- Each image is built ahead per size class: boot, start the interpreter, import common packages, then take a Firecracker snapshot (memory + device state); restoring takes \~20–50 ms
- Every host keeps restored VMs waiting per popular key; a new session claims one (\~10 ms) and the agent restores a replacement in the background
- Restored clones must differ: on the VM generation id change the guest agent reseeds the kernel RNG, Python's random and OpenSSL, and fixes the clock before any user code
- Restored memory pages in lazily from host NVMe; the agent pre-touches the interpreter's hot pages so the first call stays under 50 ms

**Size:** \~300 session starts/s at peak ≈ \~1.5/s per host (\~200 hosts, DD3); \~30 s of starts ≈ \~45 warm VMs per host (\~5% of memory, snapshot pages shared); a rare image restores on demand from NVMe (\~100 ms) or S3 (seconds)

**Trade-off:** I chose snapshot restore plus a small warm pool because the cost is interpreter start and imports, not the VM, and a snapshot skips both. A large pool of fully booted VMs also works and is better with few images and flat traffic; I'd grow the pool if restore p95 exceeded \~100 ms.

**When things fail:** a host's pool runs dry → restore on demand (slower start); placement (DD3) prefers hosts with warm VMs

**In the interview:** "Booting a VM is not the slow part; starting Python and importing libraries takes 1 to 3 seconds. So for each image and size class I boot once, start the interpreter, import common packages and take a Firecracker memory snapshot, which restores in 20 to 50 ms. Each host also keeps a few restored VMs waiting per popular key; a new session claims one in about 10 ms. The catch is that clones must differ, so on the VM generation id change the guest reseeds its random generators and fixes the clock before user code runs. I chose snapshots plus a small pool over a big pool of booted VMs because a snapshot skips interpreter start and imports; I'd grow the pool if restore p95 passed 100 ms. If a pool runs dry, I restore on demand. Here I'd do the math: 300 starts a second over 200 hosts is 1.5 a second each, so 30 seconds of buffer is about 45 warm VMs per host."

### Step 3 · DD3 Sessions: sticky routing and placement

![Step 3 · DD3 Sessions: sticky routing and placement](diagrams/step-3.png)

#### DD3 · Send each call to its session's VM

**Problem:** every call must reach its session's VM, hosts must fill evenly, retries must not run code twice

**Added:** Session store (Postgres); placement and routing as functions inside the Execution API

- Placement: on create, pick two random hosts with a warm VM of that key (from heartbeats), take the less loaded; the agent claims a VM atomically (fails → another pair)
- Routing: session_id → (host, vm) never changes, so API servers cache it
- Idempotent exec: INSERT (session_id, exec_id) ON CONFLICT DO NOTHING before running (sync commit, so failover can't lose it); an existing row returns its result or status
- Stuck rows: the agent renews lease_until every \~10 s; a sweeper claims an expired row (UPDATE … WHERE lease_until < now()) and re-drives it. The guest refuses an exec_id it has seen, so resends are safe. Queued → resend. Running → ask the guest: result → write it; still running → renew, wait; never started → run; can't tell → unknown; VM gone → failed
- One exec at a time per session (next queued, or 409); idle \~10 min → destroyed; 24 h cap

**Size:** CPU 5k execs/s × \~2 s ≈ 10k vCPUs ≈ \~100 hosts of 96 cores; memory 100k sessions × \~0.5–1 GB ≈ 50–100 TB ≈ \~200 hosts of 512 GB; Postgres \~10k writes/s, by-day partitions, one primary + sync standby (\~1 ms/write)

**Trade-off:** I chose placement inside the API and a Postgres row per exec because hosts are few (\~200), routes are immutable and Postgres is already there. A separate scheduler is better for bin-packing many resource types; I'd add one past \~1k hosts or for GPUs.

**When things fail:** host lost → its sessions return "session lost". Postgres failover (\~30 s) → clients retry with the same exec_id; the standby has every row. Standby lost → execs pause until it's swapped

**In the interview:** "A session's route to its host and VM never changes, so API servers just cache it. On create, placement picks two random hosts with a warm VM for that key and takes the less loaded. For retries, I insert the session and exec_id row with ON CONFLICT DO NOTHING before running, synchronously replicated, so a repeat returns the first result or status. The agent renews a lease every 10 seconds; a sweeper takes expired rows and asks the guest whether it finished, is running or never started, and writes unknown if it can't tell. I chose placement inside the API plus Postgres over a separate scheduler because hosts are few and routes are immutable; I'd add a scheduler past 1k hosts or for GPUs. A Postgres failover is about 30 seconds, and clients retry with the same exec_id. Here I'd do the math: 5k execs at 2 seconds is 10k vCPUs, but 100k sessions at up to 1 GB is 100 TB, so memory sets about 200 hosts."

### Step 4 · DD4 Abuse and noisy neighbors

![Step 4 · DD4 Abuse and noisy neighbors](diagrams/step-4.png)

#### DD4 · Contain abuse, keep neighbors fast

**Problem:** some code is hostile or careless: fork bombs, infinite loops, filling the disk, mining crypto, flooding stdout, attacking the internet from our IPs, probing neighbors through side channels

**Added / changed:** limits at every layer, per-tenant quotas, egress proxy gets an allowlist, caps and logging, abuse detection

- Per exec: on timeout (default 30 s, max \~10 min) the agent interrupts the code and keeps the session; if it won't stop, the interpreter restarts and the caller is told memory state is lost. Output capped (64 KB inline, rest to S3, then truncated)
- Per VM: memory fixed by size class, disk overlay capped, process count limited; per host: cgroup CPU quota per VM, and core scheduling keeps different tenants off sibling hyperthreads
- Per tenant: max concurrent sessions (checked at create) and CPU-seconds per day (agents add usage to the tenant's Postgres row every \~10 s); new or free tenants get small limits and no egress
- Egress only through the proxy: allowlisted domains, bandwidth caps, logging. Mining-like CPU or scanning at the proxy → kill the session, flag the tenant
- Hosts are recycled from a clean image every \~2 days: drain, let the 24 h cap end the last sessions, reimage

**Trade-off:** I chose fixed limits at each layer because each catches what the one inside missed and none needs coordination. Per-tenant dedicated hosts also work and are better for enterprise tenants who demand no co-tenancy; I'd add them if side-channel risk or a contract required it.

**When things fail:** a host behaves oddly (unexpected processes, integrity check fails) → drain it, keep it for forensics, replace it

**In the interview:** "Some code is hostile or careless, so I put fixed limits at every layer, each catching what the one inside missed. Per exec, a timeout, default 30 seconds, interrupts the code and keeps the session; if it won't stop, the interpreter restarts and the caller is told memory is lost. Output is capped at 64 KB inline, the rest to S3. Per VM, memory, disk and process count are fixed. Per host, cgroup CPU quotas, and core scheduling keeps tenants off sibling hyperthreads. Per tenant, max concurrent sessions and CPU-seconds a day, small for new or free tenants, with no egress. Egress goes only through the proxy with allowlists and logging; mining or scanning kills the session and flags the tenant. I chose shared hosts with layered limits over dedicated hosts per tenant; I'd add dedicated hosts if side-channel risk or a contract required it. Here I'd do the math: 100k sessions over 200 hosts is about 500 VMs per host, so per-VM limits really matter."
