# Cloud IDE · system design, step by step

**Company tags:** `OpenAI`

> Part 2 · Design: one microVM per workspace, lazy restore from a memory snapshot plus a chunked disk, continuous incremental snapshots, a routing gateway that wakes stopped workspaces

Diagrams are Mermaid (GitHub renders them). Orange = new or changed in that step. Why each workspace gets its own microVM (untrusted code, hard limits) is DD1 of [Code Execution Sandbox](../code-execution-sandbox/README.md); this design takes it as given.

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
- **Durable:** editor saves are never lost; a host failure loses about 10 s of terminal and process changes at most in steady state; a stopped workspace is never lost
- **Isolated:** users run arbitrary code; one workspace can't read another's data and gets a guaranteed CPU share plus caps on its I/O and network
- **Cheap when idle:** an idle workspace holds no host memory; storage is paid once for data many workspaces share
- **Scale (assumed):** 2M workspaces stored, 100k running at peak; size classes 4 / 8 / 16 GB RAM (avg 8 GB) plus a rare large class of 64 GB; disk up to 120 GB, usually 10–30 GB, most of it a shared base image (OS, language toolchains); hosts 64 cores, 512 GB RAM, 8 TB NVMe, 100 Gb/s NIC; object store in the same region
- **Large class (64 GB RAM):** resume stays about the same, because memory is restored lazily and only the hot set is prefetched. What grows is the upload at stop (64 GB at 2.5 GB/s ≈ 25 s, less once zero pages are skipped), memory-snapshot storage and scheduler headroom (free 64 GB slots on hosts)

### API

**Core**

- POST /workspaces {template | repo_url, size_class} → ws_id
- POST /workspaces/{id}:start → {state, url}; POST /workspaces/{id}:stop
- GET /workspaces/{id} → state, size, open ports, last snapshot time
- WebSocket wss://{ws_id}.ide.example/session → the editor protocol: file read / write, language server messages, terminal streams
- https://{port}-{ws_id}.preview-ide.example/... → a forwarded port (a different registrable domain, DD3)

**Internal**

- Host agent ↔ control plane: start(ws_id, manifest key, epoch), stop(ws_id), heartbeat {running VMs, free memory, cached chunks}

### Entities

**Core** (control plane DB = Postgres)

- **workspace**: ws_id PK, owner, size_class, state (stopped / starting / running / stopping / error), host_id, epoch (bumped on every start), current manifest key, last_active
- **host**: host_id PK, zone, memory used / total, state

**Storage**

- **chunk store**: object storage, key = sha256 of a 4 MB chunk (compressed), shared across all workspaces; plus pack objects that hold one round's small writes
- **manifest**: an object per snapshot, key ws_id/epoch/seq: base_image_id, host type (CPU model, kernel and VMM version), disk (offset → chunk, or 64 KB range → pack object and offset, for every changed range), memory_snapshot (chunk list; set only in a stop manifest, where memory and disk are from the same instant), pinned_chunks (memory chunks kept for GC only, never restored), hot set (chunk list)
- **route table**: ws_id → host:port, in Redis

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  BR[Browser] -- "WebSocket" --> HO[Host: microVM per workspace]
  BR -- "create / start / stop" --> CP[Control plane]
  CP --> PG[(Workspace DB)]
  CP -- "start ws on host" --> HO
  HO -- "on start: download whole disk image" --> S3[(Object store)]
  HO -- "on stop: upload whole disk image" --> S3
```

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

```mermaid
flowchart LR
  BR[Browser] -- "WebSocket" --> HO[Host]
  BR --> CP[Control plane: prefer the last host]:::new
  CP --> PG[(Workspace DB)]
  CP -- "start ws, manifest, epoch" --> HO
  HO --- VM[microVM restored from memory snapshot]:::new
  VM -- "disk reads, page faults" --> LD[Lazy loader on host: fetch chunk on first touch, prefetch hot set, then the rest of memory]:::new
  LD --> NV[(Local NVMe chunk cache, base images pre-cached)]:::new
  LD -- "missing chunks" --> S3[(Chunk store)]
  classDef new stroke:#f60,stroke-width:3px
  class CP,VM,LD,NV new
```

#### DD1 · Don't copy 120 GB before the user can type

**Problem:** "restore a 120 GB workspace in 5 s": a full copy is \~50 s at one resume's share of the NIC and still \~10 s at full line rate, over budget either way, and a cold boot loses the running processes

**Changed:** resume restores a memory snapshot and starts at once; disk and memory chunks are fetched only when first touched, with the hot set prefetched in parallel

- **Disk:** the workspace disk is a copy-on-write layer over a shared base image, split into 4 MB chunks. The VM's virtual disk is served by a lazy loader on the host: a read of a chunk not yet on local NVMe fetches it from the chunk store, then serves it. Current and popular base image versions are pre-cached on every host; older versions are fetched lazily like any other chunk and mostly share chunks with the current one, so mostly only the user's own changes cross the network
- **Memory:** on stop the VM's memory is saved as chunks too. On resume the VM is restored before its memory is local: each page fault on a missing chunk fetches that chunk (Firecracker with userfaultfd). The editor server, language servers and the user's dev server come back still running, with no restart. Once the hot set is in, the loader fetches the rest of the memory snapshot in the background (\~2 GB non-zero minus the \~1 GB in the hot set ≈ 1 GB, \~0.4 s at 2.5 GB/s; up to \~25 s for a 64 GB VM), and new manifests carry those chunks in pinned_chunks until it's done, so a running VM never depends on remote memory and GC can't drop chunks it still needs
- **Hot set:** each snapshot records which chunks were touched in the last few minutes before stop and in the first minute of the last resume. On resume the loader prefetches them in parallel (64 requests in flight) while the VM already runs, so most faults hit local NVMe
- **Placement:** the control plane prefers the host the workspace last ran on, whose cache often still has its chunks (resume < 1 s); otherwise any host of the same host type in the region, same zone first (the chunk store is regional, so a zone outage doesn't force cold boots), because a memory snapshot only restores on the same CPU model and VMM version (if none is free, a cold boot)
- **Upgrades:** a new VMM or host kernel would break every saved memory snapshot, so a small pool of hosts stays on the previous version until those snapshots age out (memory snapshots are kept 7 days, DD2); a workspace stopped before the upgrade resumes on that pool, and when it stops there it saves only its disk snapshot (no memory snapshot), so its next resume is a cold boot (\~20 s) on the new version and the old pool shrinks as its memory snapshots age out
- **Head start:** when the user opens the dashboard or the workspace URL, the control plane picks a host and starts the prefetch before the click
- Chunks never read are never fetched: a 120 GB disk is mostly toolchains in the cached base image and build output nobody opens again

**Size:** hot set \~2 GB (\~1 GB of memory, \~1 GB of disk). A resume may use \~2.5 GB/s of the host's 12.5 GB/s NIC ≈ 0.8 s. Timeline: pick host 0.1 s, read manifests 0.2 s, restore VM 0.2 s, prefetch 0.8 s (the VM runs meanwhile), reconnect the WebSocket and redraw 0.5 s ≈ 2 s p50. About 0.4 s later all memory is local, so only disk reads can miss the cache: one chunk fetch (\~30–50 ms); requests slower than 100 ms are sent again (hedged), which keeps p95 under 5 s. Monday 9 am: \~50k resumes in 30 min ≈ 30/s per region, spread over \~1,800 hosts

**When things fail:** the chunk store is slow → hedged requests, then the VM's I/O waits; after 30 s the workspace goes to error with "storage unavailable" and the snapshot is untouched. Memory snapshot missing or too old (DD2) → cold boot from the disk snapshot (\~20 s, processes restart); the UI says so

**Trade-off:** I chose lazy restore with a prefetched hot set because only \~2 GB of a 120 GB workspace is needed in the first minute, so 5 s is reachable without moving the data. A full copy before start is simpler and gives steady I/O afterwards; I'd switch to it for small workspaces (< 5 GB, copied in \~2 s) where a cold read later would cost more than the copy.

**In the interview:** "I never copy the 120 GB up front: I restore the VM from a memory snapshot right away and fetch 4 MB chunks of memory and disk on first touch, prefetching the recorded hot set in parallel and the rest of memory right after, so a resume moves about 2 GB before the user can type and takes about 2 seconds."

### Step 2 · DD2 Durable and cheap: incremental, deduplicated snapshots

```mermaid
flowchart LR
  BR[Browser] -- "WebSocket" --> HO[Host]
  BR --> CP[Control plane]
  CP --> PG[(Workspace DB: current manifest + epoch)]
  HO --- VM[microVM]
  VM --> LD[Lazy loader: tracks dirty chunks]:::new
  LD -- "every 10 s: upload new chunks by hash" --> S3[(Chunk store, content-addressed)]:::new
  LD -- "manifest object, then commit if epoch matches" --> CP
  GC[GC: mark chunks of kept snapshots, sweep the rest]:::new
  GC --> S3
  GC --> PG
  classDef new stroke:#f60,stroke-width:3px
  class LD,S3,GC new
```

#### DD2 · Lose at most 10 s, store each byte once

**Problem:** a host failure loses all edits since the start, and full images per stop store the same base image millions of times

**Changed:** the loader uploads changed chunks every 10 s as a new snapshot; chunks are stored by content hash, so identical chunks are stored once; old snapshots and unused chunks are cleaned up

- **Continuous snapshots:** the loader tracks written 64 KB blocks. Every 10 s, if anything was written, it takes a crash-consistent point: the guest freezes the filesystem for a few ms and the loader marks the dirty blocks copy-on-write, so later writes go to new local copies and the frozen versions are uploaded unchanged. Changed 64 KB blocks of a round go into one pack object, and the manifest maps those ranges to (pack, offset), so a 1-byte write doesn't upload 4 MB. On stop, and every 30 rounds, the loader compacts: it rewrites changed ranges into whole 4 MB content-addressed chunks, so lazy reads touch few objects. The manifest is written as an object too, and is committed only after all its chunks are uploaded, so every committed snapshot is complete
- **Commit:** the workspace row in Postgres points at the current manifest and holds an epoch that is bumped on every start. A commit is a conditional update (only if the epoch still matches), so a host that lost the workspace can't overwrite a newer snapshot
- **Stop:** idle stop (DD3) first has the guest drop its page cache and report free pages to the host (balloon), which leaves \~2 GB of non-zero memory to save (\~0.8 s at 2.5 GB/s; up to \~25 s for a 64 GB VM). Then it pauses the VM, takes the final disk round and the memory snapshot while it is paused, so both are from the same instant, commits both in one manifest and frees the VM. If the user comes back while it stops, the VM is simply resumed on the same host
- **Dedup:** the key is sha256 of the chunk, so the shared base image and unchanged chunks across a workspace's snapshots are stored once (chunks are at fixed disk offsets, so the same package installed in two workspaces usually won't match; popular toolchains go into the base images instead). Zero chunks are not stored at all
- **Retention:** keep the last 3 snapshots per workspace plus one per day for 7 days (restore points). Memory snapshots are kept only for workspaces stopped less than 7 days; older ones resume with a cold boot (\~20 s, the scope of requirement 3). Each object moves to an infrequent-access storage class by its own access age, not per workspace, because chunks are shared; that class has the same read latency, so resume time doesn't change
- **GC:** daily mark and sweep: mark every chunk listed in a kept manifest or base image and write the unmarked ones to a delete-candidate table. A manifest commit removes its chunks and packs from that table in the same transaction (an uploader may have skipped a chunk because it already existed). After a 1-day grace period GC takes candidates still listed and not referenced by any manifest committed since the mark began, marks them deleting in a transaction, then deletes the objects. A commit that references a chunk marked deleting, or no longer known, fails, and the uploader uploads that chunk again. A pack is kept while any of its ranges is referenced. A resumed VM's memory chunks stay in pinned_chunks of its new manifests until they are all local (DD1), so GC never deletes memory a running VM still needs; resume restores memory only from memory_snapshot and cold-boots otherwise, so a host death right after a resume never pairs old memory with a newer disk

**Size:** storage: 2M workspaces × \~3 GB of own changes after dedup and compression ≈ 6 PB, plus memory snapshots for \~500k recently stopped workspaces × \~2 GB ≈ 1 PB (instead of 40 PB of full images). Uploads: most VMs write little between rounds (an editor save, a log line); with 64 KB blocks packed per round, \~0.2 MB/s per VM on average ≈ 20 GB/s and \~20k object writes/s for the region (a pack and a manifest per round, plus compaction) (4 MB chunk granularity would make it 5–10× more). Commits: 10k/s conditional updates of one small row, fine for a sharded Postgres; a package install bursts to hundreds of MB/s for one VM, capped per VM so it can't take the host's NIC

**When things fail:** host dies → the workspace is marked stopped at its last committed snapshot (≤ 10 s of terminal and process changes lost, processes lost) and the next open cold-boots it elsewhere with a new epoch; the editor keeps each save until the host reports a committed snapshot that contains it and resends any unconfirmed saves through the gateway once it reconnects to the new epoch, so editor work is never lost. An upload fails → the dirty chunks stay dirty and go out with the next round; a commit that can't reach the control plane counts the same way, but a commit refused for an epoch mismatch means the workspace runs elsewhere, so the host kills that VM at once; a round that hasn't finished by the next tick merges into the next one (a big package install). So the bound is \~10 s in steady state, and the IDE shows "changes not backed up" whenever the oldest uncommitted write is more than 30 s old, whatever the cause

**Trade-off:** I chose 10 s incremental snapshots because they bound loss cheaply with one write path to object storage. Replicating every disk write to a second host gives zero loss, but doubles write traffic and needs a second host per workspace; I'd add it only if users couldn't accept losing 10 s of terminal and process changes after a host failure.

**In the interview:** "Every 10 seconds the host freezes a copy-on-write point and uploads only what changed, keyed by hash so identical data is stored once, and commits a manifest after the chunks land; a dead host costs at most 10 seconds of terminal changes, since the editor resends any save not yet in a committed snapshot, and storage is about 7 PB instead of 40."

### Step 3 · DD3 Routing, waking and idle stop

```mermaid
flowchart LR
  BR[Browser] -- "*.ide.example" --> GW[Gateway: auth, route lookup, wake on connect]:::new
  BR -- "*.preview-ide.example" --> GW
  GW -- "ws_id → host" --> RT[(Route table, Redis)]:::new
  GW -- "WebSocket / HTTP" --> HO[Host: idle detector]:::new
  GW -- "stopped? start" --> CP[Control plane: scheduler, 10% headroom]:::new
  CP --> PG[(Workspace DB)]
  CP --> RT
  CP --> HO
  HO --> LD[Lazy loader] --> S3[(Chunk store)]
  classDef new stroke:#f60,stroke-width:3px
  class GW,RT,HO,CP new
```

#### DD3 · Reach the right VM, wake it, put it to sleep

**Problem:** the browser only knows a URL; workspaces move between hosts; a stopped workspace must wake when opened; idle VMs waste memory; preview apps must not reach the IDE's cookies

**Changed:** a gateway routes by the ws_id in the hostname and starts stopped workspaces; previews use another domain; hosts stop idle VMs; the scheduler keeps headroom

- **Gateway:** wildcard DNS sends every {ws_id}.ide.example to a fleet of stateless gateways. A gateway checks the user's session (owner or invited user), looks up ws_id → host:port (Redis, cached for 10 s, invalidated when the control plane moves a workspace) and proxies the WebSocket. The gateway serves the editor's web UI itself and strips the session cookie before proxying; the VM only gets a short-lived token for that one workspace, so code in a workspace can't steal a visitor's session. If the workspace is stopped, it calls start, which is a conditional update (stopped → starting, bumping the epoch, only if still stopped); a start that loses the race, from a second tab or gateway, just waits for the winner's route. The gateway shows "resuming" on the open connection, then connects when the VM is up
- **Previews:** {port}-{ws_id}.preview-ide.example is a different registrable domain, so the user's app can't read or set IDE cookies. preview-ide.example is on the Public Suffix List, so each preview host is its own site: one preview can't set cookies for another. Private by default: a host-only login cookie per preview host, which the gateway checks and strips before proxying, so the app never sees it. The owner can make a port public; then the gateway serves it without login and with a rate limit
- **Idle stop:** the host tracks the last WebSocket input and CPU use. No connected editor for 30 min and low CPU → snapshot and stop (DD2), freeing the memory. A user can pin "keep running" for up to 12 h for long builds
- **Scheduler:** places a VM on the host with the most free memory, same zone first (prefer the last host, DD1); memory is not overcommitted, CPU is (2:1). It keeps \~10% free memory per host type across the region (a memory snapshot needs the same host type) so Monday-morning resumes never wait for capacity
- **Host failure:** 3 missed heartbeats (15 s) → its workspaces are marked stopped at their last snapshot and removed from the route table, and gateways close their open connections to that host; open editors reconnect and wake them elsewhere with a new epoch. If hosts in several zones go silent at once, or the control plane can't reach its own probes, it assumes its own problem and declares none dead; a whole zone going dark is still failed over. A host that can't reach the control plane keeps its VMs running; the fence is the epoch: a partitioned host's commits are refused once the workspace has started elsewhere, and it then kills that VM at once, so only the new one's edits are kept

**Size:** 100k running × 8 GB = 800 TB of RAM; \~450 GB usable per host → \~1,800 hosts, \~2,000 with headroom. 100k open WebSockets: \~25 gateways at 5k connections each, so a few can fail. Route lookups: a few per connect, cached; Redis sees hundreds per second

**When things fail:** a gateway dies → its WebSockets drop, and the editor reconnects through another gateway in about a second without losing state (the VM keeps running). Redis down → gateways fall back to the control plane DB for lookups (slower, still correct)

**Trade-off:** I chose a stateless gateway with a route table because workspaces move and wake on demand, and a URL that encodes ws_id needs no client logic. Giving each running VM a public address and DNS record is simpler to proxy, but DNS changes are slow on resume and expose hosts; I'd only consider it for a very small fleet.

**In the interview:** "The ws_id is in the hostname; a stateless gateway authenticates, looks up the host in Redis and, if the workspace is stopped, starts it and holds the connection; previews live on a separate domain, and hosts snapshot and stop anything idle for 30 minutes."
