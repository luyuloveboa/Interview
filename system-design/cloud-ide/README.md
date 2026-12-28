# Cloud IDE · system design, step by step

**Company tags:** `OpenAI`

PDF: [cloud-ide.pdf](cloud-ide.pdf)

> Part 2 · Design: one microVM per workspace, lazy restore from a memory snapshot plus a chunked disk, continuous incremental snapshots, a routing gateway that wakes stopped workspaces

Why each workspace gets its own microVM (untrusted code, hard limits) is DD1 of [Code Execution Sandbox](../code-execution-sandbox/README.md); this design takes it as given.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Create a workspace from a template or a git repo, and open it in the browser: file tree, editor, terminal, run code
2. A workspace keeps its state: files, installed packages and, when possible, running processes. It stops when idle and resumes later
3. Resume a stopped workspace, with a disk of up to 120 GB, in 5 s or less (stopped < 7 days; older ones cold-boot in \~20 s, DD2)
4. Open a port the workspace serves (a web app under development) in another browser tab

Below the line: real-time co-editing, git hosting, an AI assistant, billing

### Non-functional requirements

- **Fast resume:** p95 ≤ 5 s from click to a usable editor and terminal; keystrokes echo in < 50 ms inside the region
- **Durable:** editor saves are never lost while the editor is open (otherwise at most \~10 s); a host failure loses at most \~10 s of disk changes, and running processes and terminals restart (cold boot \~20 s); a stopped workspace is never lost
- **Isolated:** users run arbitrary code; one workspace can't read another's data and gets a guaranteed CPU share plus caps on its I/O and network
- **Cheap when idle:** an idle workspace holds no host memory; storage is paid once for data many workspaces share
- **Scale (assumed):** 2M workspaces stored, 100k running at peak; size classes 4 / 8 / 16 GB RAM (avg 8 GB); disk up to 120 GB, usually 10–30 GB, most of it a shared base image (OS, language toolchains); hosts 64 cores, 512 GB RAM, 8 TB NVMe, 100 Gb/s NIC; object store in the same region

### API

**Core**

- POST /workspaces {template | repo_url, size_class} → ws_id
- POST /workspaces/{id}:start → {state, url}; POST /workspaces/{id}:stop; PATCH /workspaces/{id} {public_ports, keep_running_until} (DD3)
- GET /workspaces/{id} → state, size, last snapshot time
- WebSocket wss://{ws_id}.ide.example/session → the editor protocol: file read / write, language server messages, terminal streams
- https://{port}-{ws_id}.preview-ide.example/... → a forwarded port (a different registrable domain, DD3)

**Internal**

- Host agent ↔ control plane: start(ws_id, manifest key, epoch), stop(ws_id), commit(ws_id, epoch, manifest key) (DD2), heartbeat {running VMs, free memory, cached chunks}

### Entities

**Core** (control plane DB = Postgres, sharded by ws_id)

- **workspace**: ws_id PK, owner, size_class, state (stopped / starting / running / stopping / error) + state_at (when it last changed; DD3 resets a stuck start), host_id, epoch (bumped on every start), current manifest key, public ports, keep_running_until (DD3)
- **host**: host_id PK, zone, host type (CPU model, kernel and VMM version); free memory and liveness come from its heartbeat

**Storage**

- **chunk store**: object storage of compressed 4 MB chunks; base image chunks are keyed by sha256 and shared across all workspaces, a workspace's own disk chunks are keyed ws_id/epoch/sha256 (the epoch of the host that wrote them) and its memory chunks ws_id/epoch/mem/sha256, apart from disk (DD2)
- **manifest**: an object per snapshot, key ws_id/epoch/seq: base_image_id, host type (CPU model, kernel and VMM version), disk (offset → chunk for every changed chunk), memory_snapshot (chunk list; set only in a stop manifest, where memory and disk are from the same instant), hot set (chunk list)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create and open:** the control plane picks a host with free memory, the host boots a microVM from the template image, and the browser connects to an editor server inside the VM

**Core 2 · keep state:** on stop, the host uploads the whole disk image to the object store and shuts the VM down

**Core 3 · resume:** the host downloads the disk image and boots the VM; the editor server, language servers and the user's processes start from scratch

**Core 4 · ports:** the editor server proxies a port over the same WebSocket

**Why start here:** the simplest thing that meets every functional requirement except the 5 s resume; then fix the problems one by one

**Problems:**

1. Resume of a 120 GB disk at the \~2.5 GB/s one resume gets takes \~50 s (still \~10 s at full line rate), plus a boot and restarting tools (\~20 s); running processes are gone
2. A host failure loses every edit since the last start; every stop uploads the whole disk, so 2M × 20 GB = 40 PB, mostly the same base image again and again
3. The browser can't know which host runs its workspace, a stopped workspace can't be woken by opening its URL, idle VMs hold memory forever, and a preview app on the IDE's origin could read the IDE's cookies

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Resume in 5 s: memory snapshot and lazy disk

![Step 1 · DD1 Resume in 5 s: memory snapshot and lazy disk](diagrams/step-1.png)

#### DD1 · Don't copy 120 GB before the user can type

**Problem:** "restore a 120 GB workspace in 5 s": a full copy is \~50 s at one resume's share of the NIC and still \~10 s at full line rate, over budget either way, and a cold boot loses the running processes

**Changed:** resume restores a memory snapshot and starts at once; disk and memory chunks are fetched only when first touched, with the hot set prefetched in parallel

- **Disk:** the workspace disk is a copy-on-write layer over a shared base image, split into 4 MB chunks. The VM's virtual disk is served by a lazy loader on the host: a read of a chunk not yet on local NVMe fetches it from the chunk store, then serves it. Popular base images are pre-cached on every host, so mostly only the user's own changes cross the network
- **Memory:** on stop the VM's memory is saved as chunks too. On resume the VM is restored before its memory is local: each page fault on a missing chunk fetches that chunk (Firecracker with userfaultfd). The editor, language servers and the user's dev server come back still running. After the hot set, the loader fetches the rest of memory in the background (\~1 GB, \~0.4 s)
- **Hot set:** each snapshot records the chunks touched just before stop and in the first minute of the last resume. On resume the loader prefetches them in parallel (64 in flight) while the VM already runs, so most faults hit local NVMe
- **Placement:** the control plane prefers the host the workspace last ran on, whose cache often still has its chunks (resume < 1 s); otherwise any host of the same host type in the region, same zone first, because a memory snapshot only restores on the same CPU model and VMM version. If none is free, or after a VMM upgrade, it is a cold boot from the disk snapshot

**Size:** hot set \~2 GB (\~1 GB of memory, \~1 GB of disk). A resume may use \~2.5 GB/s of the host's 12.5 GB/s NIC ≈ 0.8 s. Timeline: pick host 0.1 s, read manifests 0.2 s, restore VM 0.2 s, prefetch 0.8 s (the VM runs meanwhile), reconnect the WebSocket and redraw 0.5 s ≈ 2 s p50. After that only disk reads can miss the cache: one chunk fetch (\~30–50 ms); requests slower than 100 ms are sent again (hedged), which keeps p95 under 5 s. Monday 9 am: \~50k resumes in 30 min ≈ 30/s per region, spread over \~1,800 hosts

**When things fail:** the chunk store is slow → hedged requests, then the VM's I/O waits; after 30 s the workspace goes to error, the snapshot is untouched, and opening it again retries the start. Memory snapshot missing or too old (DD2) → cold boot from the disk snapshot (\~20 s, processes restart); the UI says so

**Trade-off:** I chose lazy restore with a prefetched hot set because only \~2 GB of a 120 GB workspace is needed in the first minute. A full copy before start is simpler with steady I/O after; it's better for small workspaces (< 5 GB, \~2 s to copy), and I'd switch for those.

**In the interview:** "I never copy the 120 GB. The disk is a copy-on-write layer over a shared base image in 4 MB chunks, and a lazy loader on the host fetches each chunk the first time it's read. The VM is restored from its memory snapshot at once, and page faults fetch missing memory chunks, so the editor and dev server come back still running. The recorded hot set is prefetched in parallel while the VM runs. I prefer the last host, whose cache often still has the chunks; otherwise same host type, because a memory snapshot only restores on the same CPU and VMM. If the memory snapshot is missing or too old, it's a cold boot in about 20 seconds. I chose this over a full copy, which I'd use only for workspaces under 5 GB. Here I'd do the math: the hot set is about 2 GB at 2.5 GB a second, about 0.8 seconds, so with host pick, manifests and reconnect, about 2 seconds p50."

### Step 2 · DD2 Durable and cheap: incremental, deduplicated snapshots

![Step 2 · DD2 Durable and cheap: incremental, deduplicated snapshots](diagrams/step-2.png)

#### DD2 · Lose at most 10 s, store each byte once

**Problem:** a host failure loses all edits since the start, and full images per stop store the same base image millions of times

**Changed:** the loader uploads changed chunks every 10 s as a new snapshot; chunks are stored by content hash, so identical chunks are stored once; the host deletes chunks its newer snapshots no longer need, and a daily cron in the control plane cleans up the rest

- **Continuous snapshots:** the loader tracks written 4 MB chunks. Every 10 s, if anything was written, it takes a crash-consistent point: the guest freezes the filesystem for a few ms and the loader marks the dirty chunks copy-on-write, so later writes go to new local copies and the frozen versions are uploaded unchanged. The manifest is written as an object too, and is committed only after all its chunks are uploaded, so every committed snapshot is complete
- **Commit with an epoch:** the workspace row in Postgres points at the current manifest and holds an epoch that is bumped on every start. A commit is a conditional update (only if the epoch still matches), so a host that lost the workspace can't overwrite a newer snapshot
- **Stop:** idle stop (DD3) first has the guest drop its page cache (balloon), leaving \~2 GB of non-zero memory (\~0.8 s at 2.5 GB/s). Then it pauses the VM, takes the final disk round and the memory snapshot while paused, so both are from the same instant, and commits both in one manifest
- **Dedup, retention, deletion:** the key is sha256 of the chunk, so the base image and unchanged chunks are stored once; zero chunks are not stored. A workspace's own chunks are keyed ws_id/epoch/sha256 (memory chunks under ws_id/epoch/mem/, written once at stop), so only that epoch's host writes them. Keep the last 3 snapshots, plus the stop manifest's memory snapshot for 7 days; older workspaces cold-boot (\~20 s, the scope of requirement 3). After each winning commit, the host deletes its own chunks that no kept manifest and no round still uploading references, so a replaced chunk lives about 30 s, not days. Guard: the loader skips an upload only for chunks in its current manifest or the base image, so it never relies on a chunk it may delete. A daily cron deletes mem/ chunks older than 7 days and unreferenced own chunks under an older epoch than the workspace's current one (left by a dead host, which can no longer commit)

**Size:** storage: 2M workspaces × \~3 GB of own changes after dedup and compression ≈ 6 PB, plus memory snapshots for \~500k recently stopped workspaces × \~2 GB ≈ 1 PB (instead of 40 PB of full images). Uploads: most VMs write little between rounds, but a whole 4 MB chunk goes out per change: \~1 to 2 MB/s per VM on average ≈ 100 to 200 GB/s for the region, 50 to 100 MB/s per host, under 1% of its NIC; a package install burst is capped per VM. Churn: replaced chunks live \~30 s, so 100 to 200 GB/s × 30 s ≈ 3 to 6 TB of garbage at any time, tiny next to 7 PB (held for a day before a GC, it would be 9 to 17 PB). Requests: 100 to 200 GB/s ÷ 4 MB ≈ 25k to 50k PUTs a second, plus as many deletes, spread over hash-keyed names; that request bill is the main running cost, so packing rounds (below) comes first if time allows. Commits: 10k/s conditional updates of one small row by key, a few Postgres shards by ws_id

**When things fail:** host dies → the workspace is marked stopped at its last committed snapshot (≤ 10 s of disk writes lost; processes restart) and the next open cold-boots it elsewhere with a new epoch; chunks it uploaded but never committed or deleted are removed by the daily cron once the workspace has started again under a newer epoch; the editor keeps each save until a committed snapshot contains it and resends unconfirmed saves after reconnecting. An upload or commit fails → the dirty chunks go out with the next round; a commit refused for an epoch mismatch means the workspace runs elsewhere, so the host kills that VM. The IDE shows "changes not backed up" when the oldest uncommitted write is over 30 s old

**If there's time:** pack a round's small writes into one object (64 KB ranges) and compact later, which cuts upload 5 to 10× and PUTs to at most one per writing VM per round (≤ 10k/s); cheaper storage classes for chunks by access age; daily restore points

**Trade-off:** I chose 10 s incremental snapshots because they bound loss cheaply with one write path to object storage. Replicating every disk write to a second host gives zero loss, but doubles write traffic and needs a second host per workspace; I'd add it only if users couldn't accept losing 10 s of disk writes and the running processes after a host failure.

**In the interview:** "Every 10 seconds the guest freezes the filesystem and the loader uploads the dirty 4 MB chunks, keyed by sha256, so the base image is stored once. The manifest is committed after its chunks, with a conditional update on the epoch, so a host that lost the workspace can't overwrite a newer snapshot. If a host dies, we lose at most 10 seconds of disk writes, running processes restart with a cold boot, and the editor resends unconfirmed saves. After each winning commit, the host deletes its own chunks no kept snapshot references, so replaced chunks live about 30 seconds, not a day. I chose this over replicating every write to a second host, which gives zero loss but doubles write traffic. Here I'd do the math: 2M workspaces at about 3 GB is 6 PB, plus 1 PB of memory snapshots, not 40 PB; uploads of 100 to 200 GB a second are 25k to 50k PUTs, and held a day that churn would add 9 to 17 PB."

### Step 3 · DD3 Routing, waking and idle stop

![Step 3 · DD3 Routing, waking and idle stop](diagrams/step-3.png)

#### DD3 · Reach the right VM, wake it, put it to sleep

**Problem:** the browser only knows a URL; workspaces move between hosts; a stopped workspace must wake when opened; idle VMs waste memory; preview apps must not reach the IDE's cookies

**Changed:** a gateway routes by the ws_id in the hostname and starts stopped workspaces; previews use another domain; hosts stop idle VMs; the control plane fences failed hosts

- **Gateway:** wildcard DNS sends every {ws_id}.ide.example to a fleet of stateless gateways. A gateway checks the user's session, reads the host from the workspace row (cached for 10 s; a host refuses a workspace it doesn't run, and the gateway re-reads the row) and proxies the WebSocket. It strips the session cookie before proxying; the VM only gets a short-lived token for that one workspace, so code in it can't steal a visitor's session. If the workspace is stopped or in error, the gateway calls start, a conditional update to starting that bumps the epoch, only if the state hasn't changed; a start that loses the race, from a second tab, just waits for the winner's route; if the workspace is stopping, the gateway waits for stopped, then calls start. The gateway shows "resuming", then connects when the VM is up
- **Previews:** {port}-{ws_id}.preview-ide.example is a different registrable domain on the Public Suffix List, so a user's app can't read or set IDE cookies or another preview's; the gateway requires a preview cookie for that host, set by a one-time signed redirect from the IDE domain, unless the owner makes the port public, and strips that cookie before proxying
- **Idle stop and headroom:** the host tracks the last WebSocket input and CPU use. No connected editor for 30 min and low CPU → snapshot and stop (DD2), freeing the memory; a user can pin "keep running" for up to 12 h (keep_running_until, which the heartbeat reply hands to the host). The scheduler never overcommits memory (CPU 2:1, with cgroup weights so each vCPU is guaranteed at least half a core). The fleet is sized for the 100k peak (\~2,000 hosts) and kept up, so Monday-morning resumes never wait for capacity; the \~10% free memory per host type absorbs host failures and bin-packing
- **Host failure:** 3 missed heartbeats (15 s) → its workspaces are marked stopped at their last snapshot, gateways close their connections to that host, and open editors wake them elsewhere with a new epoch. Two fences stop split-brain: a host with no control-plane ack for 60 s pauses its VMs (and kills any whose epoch is stale on reconnect), and a partitioned host's commits fail the epoch check, so only the new VM's edits are kept. Cost: a control-plane outage over 60 s freezes running workspaces; I accept that

**Size:** 100k running × 8 GB = 800 TB of RAM; \~450 GB usable per host → \~1,800 hosts, \~2,000 with headroom. 100k open WebSockets: \~25 gateways at 5k connections each, so a few can fail. Route lookups: a few per connect, cached; the DB sees hundreds of route reads per second

**When things fail:** a gateway dies → the editor reconnects through another in about a second (the VM keeps running). Cached routes keep open sessions working during a DB failover. A start that died half-way → the control plane, which already watches host heartbeats, resets a workspace in starting for over 60 s (by state_at) to stopped, and the next open starts it with a new epoch, so a late VM from the dead start is fenced

**Trade-off:** I chose a stateless gateway that looks up the host in the workspace DB because workspaces move and wake on demand. Giving each running VM a public address and DNS record is simpler to proxy, but DNS changes are slow on resume and expose hosts; I'd only consider it for a very small fleet.

**In the interview:** "The ws_id is in the hostname, and wildcard DNS sends it to stateless gateways. A gateway checks the session, looks up the host in the workspace DB, cached, strips the session cookie and proxies the WebSocket. If the workspace is stopped, it calls start, a conditional update that bumps the epoch, so a second tab waits. Previews live on a separate registrable domain so a user's app can't read IDE cookies. Hosts stop a VM after 30 minutes with no editor and low CPU. If a host misses 3 heartbeats, its workspaces are marked stopped and wake elsewhere with a new epoch; a partitioned host pauses its VMs after 60 seconds without an ack, and its commits fail the epoch check. I chose a lookup gateway over a public address and DNS record per VM, because DNS changes are slow on resume. Here I'd do the math: 100k running at 8 GB is 800 TB of RAM, about 1,800 hosts, and 100k WebSockets at 5k each is 20 gateways, 25 with spares."
