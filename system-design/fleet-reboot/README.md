# Fleet Reboot Orchestrator · system design, step by step

**Company tags:** `CoreWeave`

PDF: [fleet-reboot.pdf](fleet-reboot.pdf)

> Part 2 · Design: one leader controller admits machines one at a time into a sliding window, only while every budget (cluster, rack, customer reservation) has room and the wave's failure rate is under its threshold; each machine walks a state machine (cordon, drain with a checkpoint grace period, install to the spare slot, reboot, health check) with a deadline per state, falls back to its old slot or a power cycle over the out-of-band network, and goes to repair when stuck; all state lives in one SQL database behind a fenced lease, and every action is keyed and checked against the machine's boot id, so a crashed controller resumes without rebooting anything twice

Draining uses the preempt-with-grace signal and requeue from [GPU Cluster Scheduling](../ai-gpu-cluster-scheduling/README.md), and the wave gating is a simpler cousin of the canary gates in [Model Rollout](../ai-model-rollout/README.md); this design focuses on what differs: taking machines away safely, one machine's life through a reboot, and surviving our own crashes.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. An operator starts a rollout (target kernel and firmware version, clusters, waves); the system updates and reboots every machine and shows progress
2. Never take down more machines of a cluster, rack or customer reservation than its limit; drain customer jobs before a reboot
3. Check each machine after the reboot; return it to service only if healthy; handle stuck and failed machines without a human watching
4. Pause automatically when too many machines fail; an operator can pause, resume or roll back
5. A controller crash loses no progress and never reboots a machine twice by mistake

Below the line: building and testing the image, the repair workflow after hand-off, the job scheduler itself, customer credits for lost time

### Non-functional requirements

- **Safe capacity:** the limits hold at every moment, counting machines that are already broken, and also while the controller is down
- **Small blast radius:** a bad version is caught in the 20-machine canary or within \~180 machines per cluster of a wave, never a whole cluster
- **Durable:** every action survives a crash and is safe to repeat
- **Timely:** the whole fleet in a few days; nobody babysits it
- **Scale (assumed):** 40,000 machines × 8 GPUs in 20 clusters of 2,000; racks of 16 (125 per cluster); \~30% of machines in customer reservations; \~1% of each cluster already in repair at any time; per machine: drain \~10 min median (30 min cap), install + reboot \~15 min, health check \~15 min, so \~40 min median; \~1% of machines fail the health check after any reboot (latent hardware faults)

### API

- POST /rollouts {target versions, package_uri, hash, clusters, waves, limits} → rollout_id
- GET /rollouts/{id} → counts by state per wave and cluster, failure rate, failed and skipped machines, machines blocked by a full budget (by reservation and age)
- POST /rollouts/{id}:pause · :resume · :rollback
- Node agent: POST /agent/commands {task_id, attempt, epoch, action, package_uri + hash (install only)}; GET /agent/status → boot_id, versions, step, health result (the leader polls each in-flight machine every 30 s)

### Entities

- **rollout** (SQL DB): rollout_id, target versions and package (uri, hash), previous versions and package (from the rollout that installed them), waves (cluster lists), limits, failure threshold, state (running / paused / done / rolled back)
- **cluster** (same DB): cluster_id PK, the row DD1's planner locks
- **machine_task** (same DB): (rollout_id, machine_id) PK (= task_id), wave, state, attempt, deadline, boot_id_before, retries (drains sent back to pending, max 3), power_cycles (max 2), repair_ticket_id (the leader files one, keyed by task_id, for any failed row without it), ticket_closed_at (set when its poll sees the ticket closed; the row then stops counting)
- **machine** (inventory, read-only to us): machine_id, cluster, rack, reservation_id, status (in service / in repair), current versions
- **reservation** (inventory, read-only to us): reservation_id, max_unavailable (default 5%); its machines are the machine rows with that reservation_id
- **controller_lease** (DD3): holder, epoch, expires_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · plan:** the controller takes the next 100 machines from the inventory list

**Core 2 · reboot:** it installs the package and reboots each over ssh

**Core 3 · check:** a machine that answers ping again counts as done; the next batch starts when all 100 are done

**Core 4 · resume:** none; the operator reruns the script on the machines still on the old version

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. List order can take a whole rack, a customer's whole reservation or too much of a small cluster at once, and the reboot kills running jobs without a checkpoint; a bad version just keeps going across the fleet
2. Ping is not health: a machine with 7 working GPUs goes back to customers; one hung machine stalls its batch forever
3. A crash loses the batch state: a rerun reboots machines again, or leaves some cordoned forever; ssh can't reach a hung machine

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Plan batches under capacity limits

![Step 1 · DD1 Plan batches under capacity limits](diagrams/step-1.png)

#### DD1 · Never more than the limit down, and a bad version stops early

**Problem:** fixed batches in list order ignore topology and customers, and wait for their slowest machine; nothing stops a bad version

**Changed:** the controller's planner loop admits machines one at a time into a sliding window, against budgets counted from the database; waves with a gate between them

- **Budgets:** at most 5% of a cluster unavailable for any reason (100 machines), at most 2 per rack (power draw at boot, stress-test heat), and each reservation's own max_unavailable, at least 1 (so a 16-machine reservation at 5% can still move). "Unavailable" = our in-flight tasks, failed tasks until their repair ticket closes, and machines the inventory marks in repair, each counted once, so a cluster with 20 broken machines gives the rollout 80 slots, not 100
- **Admit, in a sliding window:** every 30 s, per cluster, the planner takes a per-cluster row lock (a reservation sits inside one cluster, so this covers its budget too), recounts unavailable machines by cluster, rack and reservation, and admits pending machines that the inventory shows in service while every budget has room, moving their task rows to cordoned in the same transaction. Nothing is counted in memory, so a crash can't leave stale counters. A slot is refilled at the next 30 s planner pass after its machine finishes, so a 30-min drain holds one slot, not a batch. Reserved machines are admitted from the start up to their own budget, since that is their long pole; other slots go to idle machines first, then preemptible work
- **Drain:** cordon (no new jobs), then the scheduler preempts with a grace period for a checkpoint and requeues the job, preferring machines already on the new version
- **Waves and gate:** canary = 20 idle machines in one cluster, then the rest of that cluster, then 4 clusters, then the last 15. The gate pauses admission when, in a wave, failed, rolled back and rolling back machines pass 3% of finished ones (after 50 finished and at least 5 failed, so the 1% baseline trips it in only \~3% of waves) or 3 fail in a row in one cluster; in the canary any rolled-back machine pauses (new slot fails, old slot passes: a version fault), and so do 2 failed machines; a single failed machine (both slots fail) is hardware and goes to repair without pausing. In-flight machines finish; nothing new starts. Rollback first moves the old rollout's pending tasks to cancelled (a final state), then starts a new rollout to the previous versions through the same budgets for the machines it touched, so untouched machines are free for the next rollout. In-flight machines finish first; a machine with a task past pending and not finished in any rollout is never admitted, so two state machines never drive one machine

**Size:** per cluster 80 slots ÷ 40 min = 120 machines/h → 2,000 in \~17 h (up to \~20 h as DD2's failures shrink slots and refills wait for the 30 s pass); the rack limit (2 × 125 racks = 250) binds only in racks that already have broken machines. Waves: canary \~1 h + 2 h bake, then three waves of \~17 h with 4 h bakes ≈ 62 h. A 400-machine reservation at 4% (16, minus \~4 of its own in repair = 12 at once, falling to \~8 as its own 1% failures wait for repair) needs \~27 h, so a wave holding one takes \~27 h, not 17: with one such wave the run is ≈ 72 h = 3 days; if every wave holds one, ≈ 3 + 3 × 27 + 8 = 92 h ≈ 3.8 days. Peak: 15 clusters × 80 = 1,200 machines in flight, 3% of the fleet. Canary: pausing on any failure would stop 1 − 0.99^20 ≈ 18% of canaries for the \~1% hardware faults alone; 2 hardware failures in 20 happen only \~2% of the time. A bad version that fails 10%+ of machines: \~80 in flight + 50 finished ≈ 130 machines touched per cluster before the gate trips (≈ 180 if it fails 5%: 5 failures need \~100 finished)

**When things fail:** many machines in a cluster break → they count as unavailable, so the planner admits fewer on its own; inventory unreachable → the planner admits nothing (it can't prove there is room); broken machines fill a small reservation's budget → its machines wait, listed as blocked in GET /rollouts, until a repair closes or the owner raises max_unavailable; any still blocked when the rest of the wave is done are skipped (DD2)

**Trade-off:** I chose a sliding window with budgets recounted from the database because one slow drain doesn't hold back 99 machines and the limits are checked at every admit. Fixed batches are easier to read in an audit log; I'd use them only when a whole rack must change together, such as rack-switch firmware.

**In the interview:** "Every 30 seconds per cluster, the planner takes a row lock, recounts unavailable machines from the database, and admits pending machines while every budget has room: 5% of the cluster, 2 per rack, and each reservation's own max_unavailable. Unavailable counts our in-flight tasks, failed ones until they're repaired, and machines already in repair, so 20 broken machines leave 80 slots, not 100. A finished machine's slot refills at the next pass, so one slow drain holds one slot. Leftover slots go to idle machines first, and a wave gate pauses admission when failures pass 3% after 50 finished and 5 failed. A rollback cancels the pending tasks and sends touched machines back through the same budgets. If the inventory is unreachable, the planner admits nothing, because it can't prove there's room. I chose this over fixed batches, which I'd use only when a whole rack must change together. Here I'd do the math: 80 slots over a 40 minute cycle is 120 machines an hour, so a 2,000-machine cluster takes about 17 hours, and a version that fails 10% touches about 130 machines per cluster before the gate trips."

### Step 2 · DD2 One machine: drain, reboot, check, and what if it sticks

![Step 2 · DD2 One machine: drain, reboot, check, and what if it sticks](diagrams/step-2.png)

#### DD2 · Every machine ends healthy and in service, or in repair

**Problem:** "answers ping" is not healthy, one hung machine stalls the rollout, and a machine that fails after the update has no way back

**Changed:** an explicit state machine with a deadline per state; the node agent does the local steps; the BMC handles machines whose OS is gone

- **States:** pending → cordoned → draining → installing → rebooting → verifying → done (uncordoned). Side exits: rollout rolled back while a task is pending → cancelled; still in repair, or blocked by a rack or reservation budget full of broken machines, when the rest of its wave is done → skipped (final, listed for the operator to cover in a follow-up rollout, which leaves out machines already updated; we assume repair hands a machine back on the target version); verify fails → rolling back → rolled back or failed; a drain refused again after 3 retries → skipped (final: still in service on the old version, listed for the operator); any other deadline past its retries → failed, which files a repair ticket with the console log and health output and keeps the machine counting against its cluster's budget until that ticket closes
- **Drain and install:** drain waits 30 min for jobs to checkpoint and leave; past that, preemptible work is killed, but a reserved customer's job never is: the machine is uncordoned and goes back to pending (up to 3 times, then skipped and listed for the operator in GET /rollouts). Install (10 min) runs after the drain, since flashing firmware needs idle devices; the agent writes the new firmware and kernel to the spare slot (A/B) and keeps the old slot as the boot fallback
- **Reboot (20 min):** done when a status poll shows a new boot_id. The agent marks the new slot good only once it is up on it and answering status polls, so a power cycle after a failed boot comes up on the old slot. No status answer by the deadline → BMC power cycle, at most 2; then failed
- **Verify (20 min) and rollback:** versions match, 8 GPUs visible, a GPU memory test, a 5-min stress test with thermals, GPU-to-GPU bandwidth, NICs at full speed, no new GPU error counters. Pass → uncordon. Fail → boot the old slot (one more \~15 min cycle) and verify again; pass → rolled back, in service, counted as a failure for the gate; fail again → the hardware is bad, failed

**Size:** median 40 min per machine, p99 \~60 min (30 min drain + 15 + 15); a machine that never comes back is declared failed \~1 h after its reboot (20 min deadline + 2 power cycles of 20 min). The rollout's own \~1% health-check failures (\~20 per cluster, on top of the \~1% already in repair that DD1's 80 slots allow for) stay counted as unavailable until repaired (assumed days), cutting slots from 80 toward 60 over the run, a slower finish, never a broken limit

**When things fail:** the agent crashes mid-install → the spare slot is rewritten on retry (the old slot still boots); the machine boots with no network → no status answer, BMC power cycle, then failed; the scheduler won't confirm the drain → deadline, then the retry path, never a reboot under a running job

**Trade-off:** I chose a 15-min health check with a stress test because it catches dead GPUs, bad links and thermal faults at a third of the cycle time. A multi-hour burn-in finds more latent faults, but would triple the time per machine and the capacity held out; I'd add it only for firmware that touches GPU power or memory timing.

**In the interview:** "Each machine walks a state machine with a deadline per state: cordon, drain, install, reboot, verify. Drain waits up to 30 minutes; preemptible work is then killed, but a reserved customer's job never is; that machine goes back to pending. Install writes to the spare slot, keeping the old one as fallback. Reboot is done when a status poll shows a new boot id; if there's none, the BMC power cycles it at most twice, then it's failed. Verify includes a 5-minute GPU stress test. If verify fails, I boot the old slot and verify again; a pass means rolled back and counted as a failure for the gate, a second fail goes to repair. I chose a 15-minute check over a multi-hour burn-in, which would triple the time; I'd add burn-in only for firmware touching GPU power or memory timing. Here I'd do the math: median 40 minutes, p99 about 60, and the rollout's 1% failures send 20 more per cluster to repair, cutting slots from 80 toward 60."

### Step 3 · DD3 Survive the controller's own crash

![Step 3 · DD3 Survive the controller's own crash](diagrams/step-3.png)

#### DD3 · A crash costs a minute, and no machine reboots twice

**Problem:** a controller dies between "send reboot" and "record it"; the restart doesn't know whether the reboot happened, and two controllers might both act

**Changed:** a leader and a standby of the same controller, with a fenced lease in the database; every action is "write intent, send keyed command, learn the result by observing the machine"

- **Lease:** the leader renews a lease row every 10 s (expires after 30 s); the standby takes over by bumping the epoch. Every transaction (task updates, admits) reads the lease row FOR SHARE and goes on only if epoch = mine, and the agent rejects commands with an older epoch, so a paused old leader can't write state or command an agent after it wakes. BMCs can't check an epoch, so the leader sends a BMC command only while its lease has more than 10 s left, and re-checks right before that the machine still doesn't answer a status poll; pausing in that last moment can still send one late power cycle; after a long pause the machine may be back in service, and its job then restarts from its last checkpoint
- **Intent first, keyed commands:** the task row moves to the next state with attempt + 1 and a deadline before the command is sent, so a crash costs one resend, never two actions. The agent stores (task_id, attempt) and its result; a repeat returns the stored result. Install skips a slot whose hash already matches; reboot compares the current boot_id with boot_id_before, and if it changed, the reboot already happened. The write that moves a row to rebooting or rolling back stores the current boot_id as boot_id_before, so a rollback's second reboot isn't mistaken for the first. Power cycles are counted in the row before they are sent, so the cap of 2 holds across crashes
- **Observe, don't trust replies:** progress comes from agent status polls and, when the OS or data network is down, BMC power state over the separate management network. The leader pulls, so after a failover agents need not find the new leader. Resume = load every non-terminal task, observe its machine, continue from its state

**Size:** 40,000 machines × \~8 state changes ≈ 320k task updates in \~3 days ≈ 1–2 writes/s; at most 1,200 machines in flight, observed every 30 s ≈ 40 reads/s; one small database with a synchronous replica. Failover: \~30 s for the lease to expire, then a few seconds to re-observe 1,200 machines

**When things fail:** leader crash mid-reboot → the new leader sees rebooting with boot_id_before, sees a new boot_id, moves on; old leader wakes after a long pause → its transactions see a newer epoch and abort; controller or database down → each admitted machine finishes its current step and waits, cordoned, and nothing new is admitted, so capacity never drops below the budget; management network down → stuck machines wait at their deadline and keep counting against the budget

**Trade-off:** I chose one leader with state rows and a fenced lease in an ordinary database because the load is tiny and anyone can query the state. A durable workflow engine gives retries and history for free; I'd switch if many kinds of fleet operations share it, or run one controller per region if regions must work cut off.

**In the interview:** "State lives in SQL behind one leader with a fenced lease. A standby takes over by bumping the epoch; every transaction checks it and the agent rejects older ones, so a paused old leader can't write state or command an agent. Every action writes its intent first: the row moves to the next state, attempt plus one, before the command is sent, so a crash costs one resend. Commands are keyed by task and attempt, so a repeat returns the stored result, and a changed boot id means the reboot already happened. Progress comes from status polls and BMC power state, never from replies. If the controller is down, admitted machines finish their step and wait cordoned. I chose this over a durable workflow engine because the load is tiny; I'd switch if many fleet operations shared it. Here I'd do the math: 40,000 machines times 8 state changes over 3 days is 1 to 2 writes a second, and 1,200 in flight observed every 30 seconds is 40 reads a second."
