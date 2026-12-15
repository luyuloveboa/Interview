# Model Weight Distribution · system design, step by step

**Company tags:** `Anthropic`

PDF: [model-weight-distribution.pdf](model-weight-distribution.pdf)

> Part 2 · Design: piece-level P2P inside each rack, seeds as the only nodes that cross a rack or a datacenter boundary, per-link bandwidth budgets, verified pieces and atomic activation

A related, simpler variant (a pipelined peer tree inside a rollout) is DD1 of [Model Rollout Platform](../ai-model-rollout/README.md).

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Register a model checkpoint (a set of files in object storage) and start distributing it to a target set of machines (a cluster, or machines with a label)
2. Every target machine ends up with a complete, verified copy on its local disk
3. Operators see progress per datacenter and per machine, and can pause or cancel
4. Distribution respects bandwidth caps: per machine, per rack uplink, per cross-datacenter link, and the object store's egress

Below the line: loading weights into GPUs and shifting traffic (that is a rollout), deleting old versions from disk, who may start a distribution

### Non-functional requirements

- **Fast:** 1 TB on 10,000 machines in a few minutes; close to "one machine downloading 1 TB at its own cap"
- **Bounded impact:** distribution never takes more than its share of any link; serving or training traffic on the same network keeps priority
- **Correct:** a machine never activates a partial or corrupt copy; a malicious or broken peer can't poison others
- **Resilient:** machines, seeds and the tracker can fail mid-transfer; work resumes, nothing restarts from zero
- **Scale (assumed):** checkpoint up to 1 TB, cut into 256 MB pieces (\~4,000); 10,000 machines in 4 datacenters (2,500 each), 32 machines per rack (\~80 racks per DC); 200 Gb/s NIC (\~25 GB/s) per machine, distribution capped at 8 GB/s down and 10 GB/s up (upload gets more so the swarm has slack); local NVMe sustains about 8 GB/s writes plus about 10 GB/s reads at once (otherwise disk, not the network, sets the floor); rack uplink 200 GB/s (4:1 oversubscribed), distribution share 50 GB/s; one cross-DC link per DC pair, 100 GB/s each, distribution share 20 GB/s; object store egress for us 40 GB/s, in DC 1 only; a few distributions per day, sometimes two at once

### API

**Core**

- POST /artifacts {uri, manifest_uri} → artifact_id (the checkpoint writer's manifest; the service checks and signs it)
- POST /distributions {artifact_id, targets: {cluster, labels}, priority} → dist_id
- GET /distributions/{id} → state, per DC: staged / total, ETA, failed machines with reasons
- POST /distributions/{id}:pause · :resume · :cancel

**Internal (machine agent ↔ tracker, agent ↔ agent)**

- POST /announce {dist_id, node_id, have (bitmap or diff), rates, current role} → {role, peers [{node, addr, rack}], rate caps}
- Have channel (agent ↔ agent, on each peer connection): full have bitmap once on connect, then HAVE(index) to every connected peer the moment a piece verifies
- GET /pieces/{artifact_id}/{index} → 256 MB piece (served by every agent from page cache or local disk, range requests allowed)

### Entities

**Core** (Distribution DB = Postgres in the coordinator)

- **artifact**: artifact_id PK, source uri, total size, piece size, manifest (files: path, size, offset in the piece stream; pieces: index, size, sha256), signature
- **distribution**: dist_id PK, artifact_id, target selector, priority, state (running / paused / cancelled / done), created_at
- **node_progress**: (dist_id, node_id) PK, dc, rack, pieces_have, state (pending / downloading / staged / failed / cancelled), error

**In memory, per DC (tracker)**

- **swarm**: (dist_id) → node_id → {have bitmap (4,000 bits = 500 bytes), role (dc_seed / rack_seed / leaf), last announce}

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · register:** the training job's checkpoint writer computes a sha256 per 256 MB piece while it writes and uploads a manifest; the coordinator checks and signs it (seconds, no second read of 1 TB) and stores the artifact

**Core 2 · distribute:** it tells the agent on every target machine to download the files from the object store

**Core 3 · progress:** agents report bytes done; the coordinator shows it

**Core 4 · caps:** none yet

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. 10,000 × 1 TB = 10 PB from a store that gives us 40 GB/s: \~70 hours, and 7.5 PB crosses DC links
2. Nothing limits our share of rack uplinks or DC links, so a distribution can hurt serving traffic
3. No integrity check: a truncated or corrupt file gets loaded; a crash restarts the whole download

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 P2P with locality: seeds cross boundaries, everyone else stays in the rack

![Step 1 · DD1 P2P with locality: seeds cross boundaries, everyone else stays in the rack](diagrams/step-1.png)

#### DD1 · Get 1 TB onto 10,000 machines without 10 PB of reads

**Problem:** the object store and DC links can't carry one copy per machine

**Changed:** machines download pieces from each other (P2P); a tracker per DC tells each agent which peers to connect to, and connected peers tell each other which pieces they have; roles decide who may cross a rack or DC boundary

- The checkpoint is cut into 256 MB pieces (\~4,000), listed in the manifest with a sha256 each. Agents download any missing piece from any peer that has it and serve every piece they hold, so upload capacity grows with the number of machines
- Roles, assigned by the tracker:
  - **DC seeds** (16 per DC): the only machines that read the object store (DC 1) or another DC (DC 2–4). Piece i belongs to seed i mod 16, so each piece is read once from the store and crosses each DC link once. DC seeds are targets too: they get the other 15/16 from any DC seed or rack seed in their DC, so a DC seed only has to send its own share once into the DC plus one copy per other DC
  - **Rack seeds** (2 per rack): the only machines that fetch from outside their rack, from DC seeds or from other racks' seeds. Rack seed 0 owns even pieces, rack seed 1 odd ones, so each piece enters a rack once
  - **Leaves** (the other 30): fetch only from machines in their own rack
- Inside each group it is a swarm: agents ask for the rarest piece first among their peers (pieces spread evenly, no hot piece), keep \~4 requests in flight per peer, and send HAVE to their connected peers the moment a piece verifies, so everything is pipelined: a piece can be on its way to a leaf while the rest are still in the store
- Who has which piece comes from peers' HAVE messages, not the tracker: at 8 GB/s a machine gets \~31 pieces/s, so a 5 s tracker view would be \~150 pieces stale and break rarest-first
- Tracker per DC, only for finding peers and assigning roles: agents announce every 5 s (bitmap diffs); the tracker answers with up to 30 peers in the right group that have pieces the agent lacks; the coordinator gives each tracker the other DCs' DC seed lists, so DC seeds can find cross-DC peers; trackers report DC seed changes to the coordinator, which pushes the new list with the next announce reply
- Disk: each piece is hashed in memory as it streams in (no read-back), and recently arrived pieces are served from the page cache, since rarest-first asks for a new piece soon after it lands; most uploads never touch the disk

**Size:** a machine needs 1 TB at its 8 GB/s cap ≈ 125 s; that is the floor, if local NVMe keeps up (8 GB/s writes plus up to 10 GB/s reads for uploads the page cache misses). Store: 1 TB at 40 GB/s = 25 s. Cross-DC: 1 TB per DC at 20 GB/s = 50 s, pipelined behind the store. Rack: 1 TB enters through 2 seeds (2 × 8 GB/s → \~63 s). Between racks, the 160 rack seeds of a DC swarm with each other (1.6 TB/s upload), so 16 DC seeds don't have to feed 80 racks alone; that uses \~640 GB/s, about 40% of the rack seeds' upload (\~48% counting what DC seeds fetch from them). Inside a rack, 31 downloaders need \~248 GB/s; 30 leaves give 300 GB/s plus what the seeds have left. With equal up and down caps the whole DC's upload would only just match demand (no idle time allowed), which is why upload gets 10 GB/s: \~25% slack. Total ≈ 3–4 min including start-up and stragglers. Tracker: 2,500 machines / 5 s = 500 announces/s, state 2,500 × 500 bytes ≈ 1.25 MB per distribution. HAVE: \~31 pieces/s × up to 30 peers ≈ 1,000 tiny messages/s per agent

**When things fail:** a seed dies or stays slow → its pieces are still on other machines; the tracker gives its role and unfetched pieces to the machine in that rack (or DC) with the most pieces (DD3)

**Trade-off:** I chose a tracker-guided swarm with seed roles because it uses every machine's upload, keeps traffic inside racks, and needs no new storage tier. A fixed tree is simpler and fine for hundreds of machines, but one slow parent slows its whole subtree; I'd add a per-DC cache cluster if many different artifacts churned all day.

**In the interview:** "10,000 copies from the store would be 10 PB, so machines swarm 256 MB pieces from each other. Roles control who crosses a boundary. Only 16 DC seeds per DC read the store or another DC, each owning piece i mod 16, so a piece is read once and crosses each DC link once. Two rack seeds per rack fetch from outside, so each piece enters a rack once, and leaves only talk inside their rack. Peers trade rarest first and send HAVE the moment a piece verifies; the per-DC tracker only finds peers and assigns roles. I chose this over a fixed tree because one slow parent slows a whole subtree; a tree is fine for hundreds of machines. A dead or slow seed's role goes to the machine with the most pieces. Here I'd do the math: 1 TB at a machine's 8 GB/s cap is 125 seconds; the store needs 25 and each DC link 50, so with start-up and stragglers it's about 3 to 4 minutes."

### Step 2 · DD2 Bandwidth caps and priorities

![Step 2 · DD2 Bandwidth caps and priorities](diagrams/step-2.png)

#### DD2 · Stay inside every link's budget

**Problem:** "shared bandwidth cap": the network carries serving and training traffic too; we may use only a share of each machine NIC, rack uplink, DC link and store egress, and two distributions may run at once

**Changed:** the coordinator turns link budgets into per-agent rates; agents enforce them with token buckets; distribution traffic uses a low-priority network class

- Because of DD1's roles, every shared link has a known, small set of senders, so a link budget becomes per-agent rates by division:
  - store egress 40 GB/s ÷ 16 DC-1 seeds = 2.5 GB/s each for store reads
  - cross-DC 20 GB/s per DC pair ÷ 16 seeds of the receiving DC = 1.25 GB/s each; DC 1 feeds DC 2–4 over three separate links, and DC 2–4 seeds may also relay to each other
  - rack uplink 50 GB/s ÷ 2 rack seeds = 25 GB/s, so the machine caps bind: through the uplink ≤ 16 GB/s in + ≤ 20 GB/s out. In the 16 racks that also host a DC seed, 3 machines use the uplink: ≤ 24 in / ≤ 30 out, still inside 50 GB/s. When two distributions run at once, the tracker gives both the same rack seeds and DC seeds, so they share those machines' token buckets and the uplink math still holds
  - seeds get a sub-bucket for each shared link they use (store reads, each cross-DC link), taken out of the same totals
- The agent has one token bucket for download and one for upload (8 and 10 GB/s by default). Several active distributions share it by weight (priority 8 for an urgent rollback, 1 for a background copy), so an urgent copy finishes first without idling the link
- Caps arrive in every announce reply, so an operator can lower them during an incident and they apply within 5 s
- **Pause / cancel:** the coordinator tells the trackers; the next announce reply carries cap 0 for that distribution (≤ 5 s). Resume restores the caps and agents continue from their bitmaps. Cancel also tells agents to delete the staging directory, and node_progress is marked cancelled
- Packets carry a low-priority traffic class (DSCP), so switches drop or delay distribution traffic first when serving traffic bursts; TCP backs off on its own
- Each agent also leaves room for its own machine: cap = min(configured cap, NIC capacity − other traffic − 20% headroom), measured every second

**Size:** at the default caps the slowest link is the machine itself (125 s per TB); the DC link budget (50 s per TB) and store budget (25 s per TB) are not on the critical path. Halving every cap doubles the time and nothing else changes

**When things fail:** an agent ignores its cap (bug) → the traffic class still protects serving traffic; the coordinator's dashboards compare measured link use with the budget and pause the distribution if a budget is exceeded for a minute

**Trade-off:** I chose static division plus token buckets because DD1 already fixes who uses which link, so no central rate controller is needed. A central controller that reallocates bandwidth every few seconds (like a WAN traffic engineer) uses links better when the load is uneven; I'd add one only if seeds often sat idle while others were capped.

**In the interview:** "The network carries serving traffic too, so we may only use a share of each link. Because of the roles, every shared link has a small, known set of senders, so a budget turns into per-agent rates by division. Each agent enforces its rate with one download and one upload token bucket, 8 and 10 GB/s by default, shared by weight between distributions. Caps come back in every announce reply, so an operator can lower them, or pause with cap 0, within 5 seconds. Packets carry a low-priority DSCP class, so if a buggy agent ignores its cap, switches still drop our traffic first. I chose static division over a central controller because the roles already fix who uses which link; I'd add one if seeds often sat idle while others were capped. Here I'd do the math: store egress 40 GB/s over 16 seeds is 2.5 each, and two rack seeds use at most 16 GB/s in and 20 out, inside a 50 GB/s uplink share."

### Step 3 · DD3 Integrity, failures and completion

![Step 3 · DD3 Integrity, failures and completion](diagrams/step-3.png)

#### DD3 · Never activate a bad copy, survive every failure

**Problem:** P2P means data comes from machines we don't fully trust to be healthy (bad disk, bad RAM, a compromised machine); machines, seeds and trackers fail during a run; somebody has to decide "done"

**Changed:** signed manifest and per-piece checks in the agent; crash-safe progress on disk; role failover and a soft-state tracker; endgame for stragglers; atomic activation

- **Integrity:** the manifest (piece sha256s) is signed by the coordinator's key; agents verify the signature with a pinned public key before downloading anything. A piece is hashed in memory as it streams in; once it verifies and is handed to the file write (page cache), it is announced (HAVE) and served; no read-back to hash. A mismatch → drop it, fetch it from another peer, report a strike against the sender; 3 strikes from at least 2 different reporters → the tracker stops handing out that peer for this distribution
- **Crash safety:** pieces are written at their offset into the files of a staging directory; the have-bitmap is saved after fsync every few pieces. A restarted agent resumes from the bitmap, so a crash costs at most a few pieces
- **Seed failure:** a seed that misses 3 announces (15 s) loses its role; the tracker promotes the machine in the same rack (or DC) with the most pieces and gives it the dead seed's piece set. A seed that is alive but slow (rate below about half the median of its group for \~15 s) is replaced the same way: its role and unfetched pieces move to the promoted machine, so one slow DC seed can't hold back 1/16 of the checkpoint
- **Tracker failure:** a standby replica behind the same DNS name takes over; it keeps only soft state and rebuilds from the next round of announces (5 s); agents report their current role in each announce, and the new tracker adopts those roles instead of picking new seeds (if two claim the same role, it keeps the one with more pieces and demotes the other; otherwise two seeds could own the same pieces and break DD2's budgets). Meanwhile agents keep their last peer list and continue. Durable state (distribution, per-machine result) lives only in the coordinator's Postgres
- **Stragglers:** when a machine lacks < 1% of its pieces, it asks 2 peers for each missing piece and cancels the slower request (endgame). A machine with no progress for 30 s (6 announces) gets its missing pieces through its rack seeds, which the tracker marks urgent, so DD2's link budgets still hold; if its rack seeds are gone, it waits for the tracker's seed failover (15 s)
- **Completion:** when all pieces verify, the agent fsyncs and renames the staging directory to /weights/{artifact_id} (per-piece hashes in a signed manifest already cover every byte, so no second full read); only then it reports "staged". A rename is atomic, so a loader never sees a partial directory. The distribution is done when every target is staged or failed with a reason (disk full, machine down); operators see the failed list. While the target selector still matches, the tracker keeps the artifact's swarm open and staged machines keep serving it: a machine that reboots, is repaired or is added later announces, pulls from its rack peers, and its failed record flips to staged (a new machine gets a new record)

**Size:** hashing 1 TB at \~2 GB/s per core with 8 cores ≈ 1 min, spread over the download as pieces arrive, with no extra disk reads. Coordinator writes: 10,000 state changes per distribution, trivial for Postgres

**When things fail:** many strikes from one rack → likely a bad switch, not bad peers; the coordinator pauses that rack and alerts. Coordinator down → transfers continue (agents and trackers don't need it); results are reported when it's back. A machine comes back after "done" → it joins the still-open swarm and catches up from its rack

**Trade-off:** I chose per-piece hashes in a signed manifest because they make any peer safe to download from and let a machine resume piece by piece. A Merkle tree over smaller blocks catches corruption earlier and wastes less on a bad piece; I'd switch if pieces were much bigger or corruption were common.

**In the interview:** "Data comes from peers we don't fully trust, so the coordinator signs the manifest of per-piece sha256s, checked with a pinned key. Each piece is hashed in memory as it streams in and is only announced and served after it verifies; a mismatch is dropped, refetched elsewhere, and the sender gets a strike; 3 strikes from 2 reporters cut it off. Pieces go into a staging directory and the have-bitmap is saved after fsync, so a crash costs a few pieces. A seed missing 3 announces, or running at half its group's median, is replaced; a standby tracker rebuilds soft state from the next announces. When all pieces verify, the agent renames staging to the final directory atomically, so a loader never sees a partial copy. I chose per-piece hashes over a Merkle tree on smaller blocks because they make any peer safe; I'd switch if corruption were common. Here I'd do the math: hashing 1 TB at 2 GB/s per core on 8 cores is about a minute."
