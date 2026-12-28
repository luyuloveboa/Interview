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
- **Scale:** \~100k concurrent sessions, \~5k executions/s at peak; most run for seconds, sessions idle out after \~10 min; \~300 session starts/s at peak (assumed \~5 min average life, since most agents delete a session when done instead of waiting for the idle timeout: 100k ÷ 300 s ≈ 330/s)

### API

**Core**

- POST /sessions {image: "python-3.12", size: small | medium | large, egress?: false} → session_id
- POST /sessions/{id}/exec {exec_id, code | command, timeout_s} → {stdout, stderr, output_url (S3, when over 64 KB), exit_code, duration} (streamed for long runs); a repeated exec_id returns the first result or its status, never runs twice ("session lost" if its VM died)
- PUT / GET /sessions/{id}/files/{path} (upload inputs, fetch outputs) · DELETE /sessions/{id}

**Below the line**

- Snapshots to resume a session later

Auth: API key or the agent platform's service token; each session belongs to one tenant

### Entities

**Core**

- **session**: session_id PK, tenant_id, image, size class (vCPU, memory, disk), egress on/off, host_id, vm_id, created_at, state (starting / ready / gone; busy, idle and last use are tracked by the host agent, so no write per exec, DD3)

**Used by the deep dives**

- **execution** (DD3): (session_id, exec_id) (exec_id from the client), status (running / done / failed), exit_code, stdout / stderr (capped, large output to S3); kept by the guest agent inside the session's VM for the session's life, not in a database
- **host** (DD3): host_id, free vCPU and memory, warm VMs per (image, size class, egress), last heartbeat (each heartbeat also lists the host's live session_ids)
- **tenant quota** (DD3): max concurrent sessions, active sessions, CPU-seconds used today, egress allowed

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

1. Containers share the host kernel: one kernel bug lets hostile code escape to the host and every other tenant; fork bombs, crypto mining, huge outputs and outbound attacks can hurt neighbors and us
2. Starting a container and an interpreter takes seconds, not 300 ms
3. Calls must reach the host that holds the session; hosts fill unevenly and die; a retried call can run twice

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Isolation and limits: a microVM per session

![Step 1 · DD1 Isolation and limits: a microVM per session](diagrams/step-1.png)

#### DD1 · Assume every program is hostile

**Problem:** we run arbitrary code from anyone; a container boundary is only the shared Linux kernel, a large attack surface. Some code is also careless or abusive: fork bombs, infinite loops, filling the disk, mining crypto, flooding stdout, attacking the internet from our IPs

**Changed:** each session runs in its own Firecracker microVM managed by a host agent; fixed limits per exec and per VM; network only through an egress proxy

- **MicroVM:** Firecracker (KVM) gives each session its own guest kernel; the host exposes only a few virtual devices (virtio block, vsock), so an escape needs a hypervisor or KVM bug. The VM process runs under a jailer on dedicated hosts that hold no database or customer credentials, so even a Firecracker bug lands in an empty jail
- **Per VM:** the interpreter runs as an unprivileged user on a read-only root; writes go to a capped overlay disk; memory is fixed by size class, process count is limited, and a cgroup CPU quota per VM protects neighbors
- **Per exec:** on timeout (default 30 s, max \~10 min) the agent interrupts the code and keeps the session; if it won't stop, the interpreter restarts and the caller is told memory state is lost. Output is capped (64 KB inline, rest to S3, then truncated)
- **Network:** no NIC by default. Egress sessions get a tap device whose only route is the egress proxy: allowlisted domains, bandwidth caps, logging; metadata endpoints and internal ranges are never reachable. Mining-like CPU or scanning at the proxy → kill the session, flag the tenant. The host agent talks to the guest over vsock, never over a network

**Size:** \~125 ms boot and \~5 MB overhead per VM, so 100k sessions cost about 500 GB of overhead; over \~250 hosts (DD3) that is about 400 VMs per host, which is why per-VM limits matter

**Trade-off:** I chose Firecracker microVMs because they give VM-level isolation at near-container speed and a tiny device surface. gVisor also works and is better when hosts can't expose KVM (most cloud VMs) or density matters more; I'd switch if we had to run on nested-virt-less cloud instances. Dedicated hosts per tenant are better when a contract forbids sharing hosts.

**When things fail:** a VM crashes or hangs → the agent kills it; the call returns an error and the session is marked gone; a host behaves oddly (unexpected processes, integrity check fails) → drain it, keep it for forensics, replace it

**If there's time:** core scheduling to keep different tenants off sibling hyperthreads; recycle hosts from a clean image every \~2 days

**In the interview:** "All code is untrusted, and a container boundary is just the shared Linux kernel. So every session gets its own Firecracker microVM with its own guest kernel; the host exposes only a few virtual devices, so an escape needs a hypervisor or KVM bug, and a jailer contains even a Firecracker bug. Then fixed limits: per VM, memory, disk, process count and a CPU quota; per exec, a 30-second default timeout that interrupts the code and keeps the session, and output capped at 64 KB inline. There's no NIC by default; egress sessions only route to a proxy with an allowlist and logging, and mining or scanning kills the session. I chose Firecracker over gVisor because it gives VM isolation at near-container speed; I'd switch to gVisor on cloud instances without nested virtualization. If a VM hangs, the agent kills it. Here I'd do the math: 100k sessions over 250 hosts is about 400 VMs per host, at 5 MB overhead each."

### Step 2 · DD2 Fast start: warm pool and snapshots

![Step 2 · DD2 Fast start: warm pool and snapshots](diagrams/step-2.png)

#### DD2 · Ready in < 300 ms

**Problem:** booting a VM, then starting Python and importing common libraries takes 1–3 s; the target is < 300 ms

**Added:** warm pool per (image, size class, egress) on every host; images as root filesystem + memory snapshot

- Each image is built ahead per size class: boot, start the interpreter, import common packages, then take a Firecracker snapshot (memory + device state); restoring takes \~20–50 ms
- Every host keeps restored VMs waiting per popular key; a new session claims one (\~10 ms) and the agent restores a replacement in the background
- Restored clones must differ: on the VM generation id change the guest agent reseeds the kernel RNG, Python's random and OpenSSL, and fixes the clock before any user code
- Restored memory pages in lazily from host NVMe; the agent pre-touches the interpreter's hot pages so the first call stays under 50 ms

**Size:** \~300 session starts/s at peak (Scale) ≈ \~1.2/s per host (\~250 hosts, DD3); \~30 s of starts ≈ \~36 warm VMs per host (\~5% of memory, snapshot pages shared); a rare image restores on demand from NVMe (\~100 ms) or S3 (seconds)

**Trade-off:** I chose snapshot restore plus a small warm pool because the cost is interpreter start and imports, not the VM, and a snapshot skips both. A large pool of fully booted VMs also works and is better with few images and flat traffic; I'd grow the pool if restore p95 exceeded \~100 ms.

**When things fail:** a host's pool runs dry → restore on demand (slower start); placement (DD3) prefers hosts with warm VMs

**In the interview:** "Booting a VM is not the slow part; starting Python and importing libraries takes 1 to 3 seconds. So for each image and size class I boot once, start the interpreter, import common packages and take a Firecracker memory snapshot, which restores in 20 to 50 ms. Each host also keeps a few restored VMs waiting per popular key; a new session claims one in about 10 ms. The catch is that clones must differ, so on the VM generation id change the guest reseeds its random generators and fixes the clock before user code runs. I chose snapshots plus a small pool over a big pool of booted VMs because a snapshot skips interpreter start and imports; I'd grow the pool if restore p95 passed 100 ms. If a pool runs dry, I restore on demand. Here I'd do the math: about 300 starts a second over 250 hosts is 1.2 a second each, so 30 seconds of buffer is about 36 warm VMs per host."

### Step 3 · DD3 Sessions: sticky routing, placement and retries

![Step 3 · DD3 Sessions: sticky routing, placement and retries](diagrams/step-3.png)

#### DD3 · Send each call to its session's VM

**Problem:** every call must reach its session's VM, hosts must fill evenly, retries must not run code twice, and one tenant must not take all the capacity

**Added:** Session store (Postgres) for sessions, hosts and tenant quotas; placement and routing as functions inside the Execution API; exec records kept inside each session's VM

- **Placement and quotas:** on create, the API takes a slot with one conditional update on the tenant row (active + 1 only if active < max, else 429) and inserts the session as starting in the same transaction, so two parallel creates can't both pass; marking a session gone (a conditional state change, so it happens once) gives the slot back in the same transaction, and so does a create whose placement fails. Then it picks two random hosts with a warm VM of that key (from heartbeats) and takes the less loaded; the agent claims a VM atomically (fails → another pair). Host agents report CPU-seconds to the API with each \~10 s heartbeat, and the API adds them to the tenant's row against a daily limit; new or free tenants get small limits and no egress
- **Routing:** session_id → (host, vm) never changes, so API servers cache it
- **Idempotent exec:** the guest agent in the session's VM keeps exec_id → status and result for the session's life. A repeated exec_id returns the first result, or the status while it still runs, and never runs again, so after a dropped connection the client just re-sends the same exec_id. The session's state lives only in that VM anyway, so if the VM or host is lost, the session and its exec records go together and the client gets "session lost": no second copy to keep in sync and no database write per exec
- **Lifetime:** one exec at a time per session (next queued, or 409); idle \~10 min → destroyed and marked gone; 24 h cap; the host agent enforces all three locally. Hosts never touch Postgres: the agent sends its heartbeat to the API with a token good only for its own host_id, so an escaped VM finds no database credentials (DD1). Each \~10 s heartbeat lists the host's live session_ids, and the API marks gone any ready session missing from two heartbeats in a row and any starting session older than 60 s (the ready mark is conditional on starting, so a create that finishes after that fails), and answers with any listed session that is already gone (a late create, or a host cut off for a while), which the host destroys. So a lost mark-gone call or a create that died can't leak a quota slot, and waiting for two heartbeats spares a session placed between them; a retried create's extra session just idles out in 10 min

**Size:** CPU 5k execs/s × \~2 s ≈ 10k vCPUs ≈ \~100 hosts of 96 cores; memory 100k sessions × \~0.5–1 GB ≈ 50–100 TB; at \~80% fill (room for warm pools, the host OS and losing a host) a 512 GB host holds \~410 GB, so 100 TB needs \~250 hosts. Postgres sees only session creates (\~300/s), state changes and heartbeats with quota updates (250 hosts every 10 s = 25/s): one primary + sync standby

**Trade-off:** I chose placement inside the API and exec records in the VM because hosts are few (\~250), routes are immutable and a lost VM already loses the session. A separate scheduler is better for bin-packing many resource types; I'd add one past \~1k hosts or for GPUs. A Postgres row per exec is better if results must outlive the session.

**When things fail:** host lost (heartbeats stop) → the API marks its sessions gone, freeing their quota slots, and they return "session lost"; a client times out and retries with the same exec_id → the VM returns the first result or its status; Postgres failover (\~30 s) → new sessions wait, but running sessions keep working because routes are cached

**In the interview:** "Routes never change, so API servers cache them. On create, the API takes a quota slot with a conditional increment on the tenant row, so parallel creates can't overshoot, then picks two random hosts with a warm VM for that key and takes the less loaded. For retries, the guest agent inside the session's VM remembers each exec_id with its result, so a repeat returns the first result and never runs twice, with no database write per exec. Hosts hold no database credentials; they heartbeat to the API with their live sessions, so a session that vanished without a gone call still frees its slot, and so does a create stuck in starting past 60 seconds. I chose placement in the API over a separate scheduler because hosts are few and routes immutable; I'd add one past 1k hosts or for GPUs. Here I'd do the math: 5k execs at 2 seconds is 10k vCPUs, but 100k sessions at up to 1 GB is 100 TB, which at 80% fill of 512 GB is about 250 hosts."
