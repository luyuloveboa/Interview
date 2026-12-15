# Fleet Reboot Orchestrator · system design, step by step

**Company tags:** `CoreWeave`

PDF: [fleet-reboot.pdf](fleet-reboot.pdf)

> Part 2 · Design: a planner admits machines one at a time into a sliding window, only while every budget (cluster, rack, customer reservation) has room and the wave's failure rate is under its threshold; each machine walks a state machine (cordon, drain with a checkpoint grace period, install to the spare slot, reboot, health check) with a deadline per state, falls back to its old slot or a power cycle over the out-of-band network, and goes to repair when stuck; all state lives in one SQL database behind a single leader with a fenced lease, and every action is keyed and checked against the machine's boot id, so a crashed controller resumes without rebooting anything twice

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
- **Small blast radius:** a bad version is caught in the 20-machine canary or within \~130 machines per cluster of a wave, never a whole cluster
- **Durable:** every action survives a crash and is safe to repeat
- **Timely:** the whole fleet in a few days; nobody babysits it
- **Scale (assumed):** 40,000 machines × 8 GPUs in 20 clusters of 2,000; racks of 16 (125 per cluster); \~30% of machines in customer reservations; \~1% of each cluster already in repair at any time; per machine: drain \~10 min median (30 min cap), install + reboot \~15 min, health check \~15 min, so \~40 min median; \~1% of machines fail the health check after any reboot (latent hardware faults)

### API

- POST /rollouts {target versions, package_uri, clusters, waves, limits} → rollout_id
- GET /rollouts/{id} → counts by state per wave and cluster, failure rate, failed machines, machines blocked by a full budget (by reservation and age)
- POST /rollouts/{id}:pause · :resume · :rollback
- Node agent: POST /agent/commands {task_id, attempt, epoch, action}; the agent reports a heartbeat every 30 s (boot_id, versions, step, health result)
- Out-of-band: BMC power status, power cycle, console log

### Entities

- **rollout** (SQL DB): rollout_id, target versions, previous versions, waves (cluster lists), limits, failure threshold, state (running / paused / done / rolled back)
- **machine_task** (same DB): (rollout_id, machine_id) PK, wave, state, attempt, deadline, boot_id_before, retries, last_error
- **machine** (inventory, read-only to us): machine_id, cluster, rack, reservation_id, status (in service / in repair), current versions
- **reservation**: reservation_id, machines, max_unavailable (default 5%), optional maintenance window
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

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. List order can take a whole rack, a customer's whole reservation or too much of a small cluster at once, and the reboot kills running jobs without a checkpoint
2. Ping is not health: a machine with 7 working GPUs goes back to customers; one hung machine stalls its batch forever; a bad version just keeps going across the fleet
3. A crash loses the batch state: a rerun reboots machines again, or leaves some cordoned forever; ssh can't reach a hung machine

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Plan batches under capacity limits

![Step 1 · DD1 Plan batches under capacity limits](diagrams/step-1.png)

#### DD1 · Never more than the limit down, and a bad version stops early

**Problem:** fixed batches in list order ignore topology and customers, and wait for their slowest machine; nothing stops a bad version

**Changed:** a planner admits machines one at a time into a sliding window, against budgets counted from the database; waves with a gate between them

- **Budgets:** at most 5% of a cluster unavailable for any reason (100 machines), at most 2 per rack (power draw at boot, stress-test heat, spreading customers), and each reservation's own max_unavailable, at least 1 (so a 16-machine reservation at 5% can still move). "Unavailable" = our in-flight and failed tasks + machines the inventory marks in repair, each machine counted once, so a cluster with 20 broken machines gives the rollout 80 slots, not 100
- **Admit:** every 30 s, per cluster, the planner takes a per-cluster row lock (a reservation sits inside one cluster, so this lock covers its budget too), recounts unavailable machines by cluster, rack and reservation, and admits pending machines in order while every budget has room, moving their task rows (created as pending at rollout start) to cordoned in the same transaction. Nothing is counted in memory, so a crash can't leave stale counters
- **Order:** reserved machines are admitted from the start, but only up to their reservation's own budget (inside its maintenance window if it has one, and only while the window has at least \~1 h, the p99 cycle, left), because that small budget is their long pole; the remaining cluster slots go to idle machines first, then machines running preemptible work. Draining one machine of a 32-machine training job stops the whole job, so its other 31 machines become idle and the planner takes them first while they stay idle (2 per rack at a time), so the job is interrupted far fewer times
- **Drain:** cordon (no new jobs), then the scheduler preempts with a grace period for a checkpoint and requeues the job, preferring machines already on the new version, so the job isn't hit again
- **Sliding window:** a slot is refilled the moment its machine finishes; a 30-min drain or a stuck machine holds one slot, not a batch
- **Waves and gate:** canary = 20 idle machines in one cluster, then the rest of that cluster, then 4 clusters, then the last 15. The gate pauses admission when, in a wave, failed + rolled back machines pass 3% of finished ones (after 50 finished, and at least 3 failed, so the 1% baseline doesn't trip it by chance) or 3 fail in a row in one cluster; in the canary any failure pauses for a human look. In-flight machines finish; nothing new starts
- **Rollback:** pause the rollout, then a new rollout to the previous versions over every machine reporting the new version (late finishers included), through the same budgets; the planner never admits a machine that has a non-terminal task in any rollout, so two state machines never drive one machine

**Size:** per cluster 80 slots ÷ 40 min = 120 machines/h → 2,000 in \~17 h; the rack limit (2 × 125 racks = 250) never binds on throughput. Waves: canary \~1 h + 2 h bake, then three waves of \~17 h with 4 h bakes ≈ 3 + 51 + 8 = 62 h ≈ 2.6 days. A 400-machine reservation at 2% (8 at once) needs \~33 h, the long pole, so ≈ 3.3 days in all. Peak: 15 clusters × 80 = 1,200 machines in flight, 3% of the fleet. A bad version: at most \~80 in flight + 50 finished ≈ 130 machines touched per cluster of a wave before the gate trips (\~1,250 in the 15-cluster wave, most rolled back to the old slot)

**When things fail:** many machines in a cluster break → they count as unavailable, so the planner admits fewer on its own; inventory unreachable → the planner admits nothing (it can't prove there is room); a reservation's window closes → its in-flight machines finish, no new ones start; broken machines fill a small reservation's budget (a 16-machine one has 1 slot) → its machines wait, listed as blocked in GET /rollouts, and the operator asks the owner to raise max_unavailable or waits for repair

**Trade-off:** I chose a sliding window with budgets recounted from the database because one slow drain doesn't hold back 99 machines and the limits are checked at every admit. Fixed batches are easier to read in an audit log; I'd use them only when a whole rack must change together, such as rack-switch firmware.

**In the interview:** "Every 30 seconds per cluster, the planner takes a row lock, recounts unavailable machines from the database, and admits pending machines one at a time while every budget has room: 5% of the cluster, 2 per rack, and each reservation's own max_unavailable. Unavailable counts our in-flight and failed tasks plus machines already in repair, so 20 broken machines leave 80 slots, not 100. A slot refills the moment its machine finishes, so one slow drain holds one slot. Leftover slots go to idle machines first, and a wave gate pauses admission when failures pass 3% after 50 finished. If the inventory is unreachable, the planner admits nothing, because it can't prove there's room. I chose this over fixed batches, which I'd use only when a whole rack must change together. Here I'd do the math: 80 slots over a 40 minute cycle is 120 machines an hour, so a 2,000-machine cluster takes about 17 hours, and a bad version touches about 130 machines per cluster before the gate trips."

### Step 2 · DD2 One machine: drain, reboot, check, and what if it sticks

![Step 2 · DD2 One machine: drain, reboot, check, and what if it sticks](diagrams/step-2.png)

#### DD2 · Every machine ends healthy and in service, or rolled back, or in repair

**Problem:** "answers ping" is not healthy, one hung machine stalls the rollout, and a machine that fails after the update has no way back

**Changed:** an explicit state machine with a deadline per state; the node agent does the local steps; the BMC handles machines whose OS is gone

- **States:** pending → cordoned → draining → installing → rebooting → verifying → done (uncordoned). Side exits: verifying fails → rolling back → verifying old → rolled back (in service on the old version) or failed; any deadline past its retries → failed
- **Drain (30 min):** wait for jobs to checkpoint and leave. Past the deadline: preemptible work is killed; a reserved customer's job is never killed, the machine is uncordoned and goes back to pending to retry later (up to 3 times, then flagged to the operator)
- **Install (10 min):** after the drain, because flashing GPU and NIC firmware needs idle devices; the agent writes the new firmware and kernel to the spare slot (A/B), keeps the old slot as the boot fallback, and records boot_id_before
- **Reboot (20 min):** done when the heartbeat shows a new boot_id. The new slot is marked good only after the agent's first heartbeat on it, so a power cycle after a failed boot comes up on the old slot; verify then sees the old versions → rolled back. No heartbeat by the deadline → BMC power cycle, at most 2; still no heartbeat, or BMC can't power it on → failed
- **Verify (20 min):** versions match the target, 8 GPUs visible, GPU memory test, a 5-min stress test with thermals, GPU-to-GPU bandwidth inside the node, NICs up at full speed, no new GPU error counters. Pass → uncordon
- **Per-machine rollback:** verify fails → boot the old slot (one more \~15 min cycle) and verify again; pass → rolled back, back in service, counted as a failure of the new version for the gate; fail again → the hardware is bad, failed
- **Failed:** a repair ticket with the state, console log and health output; the machine stays out of service, so it keeps counting against its cluster's budget

**Size:** median 40 min per machine, p99 \~60 min (30 min drain + 15 + 15); a machine that never comes back is declared failed \~1 h after its reboot (20 min deadline + 2 power cycles of 20 min each). At the \~1% baseline, \~20 machines per cluster (\~400 in the fleet) go to repair; that cuts a cluster's slots from 80 toward 60 by the end, a slower finish, never a broken limit

**When things fail:** the agent crashes mid-install → the spare slot is rewritten on retry (the old slot still boots); the machine boots but has no network → no heartbeat, BMC power cycle, then failed; the scheduler won't confirm the drain → deadline, then the retry path, never a reboot under a running job

**Trade-off:** I chose a 15-min health check with a stress test because it catches dead GPUs, bad links and thermal faults at a third of the cycle time. A multi-hour burn-in finds more latent faults, but would triple the time per machine and the capacity held out; I'd add it only for firmware that touches GPU power or memory timing.

**In the interview:** "Each machine walks a state machine with a deadline per state: cordon, drain, install, reboot, verify. Drain waits up to 30 minutes; preemptible work is then killed, but a reserved customer's job never is; that machine goes back to pending. Install writes to the spare slot, keeping the old one as fallback. Reboot is done when the heartbeat shows a new boot id; if there's none, the BMC power cycles it at most twice, then it's failed. Verify includes a 5-minute GPU stress test. If verify fails, I boot the old slot and verify again; a pass means rolled back and counted as a failure for the gate, a second fail goes to repair. I chose a 15-minute check over a multi-hour burn-in, which would triple the time; I'd add burn-in only for firmware touching GPU power or memory timing. Here I'd do the math: median 40 minutes, p99 about 60, and the 1% baseline sends about 20 machines per cluster to repair, cutting slots from 80 toward 60."

### Step 3 · DD3 Survive the controller's own crash

![Step 3 · DD3 Survive the controller's own crash](diagrams/step-3.png)

#### DD3 · A crash costs a minute, and no machine reboots twice

**Problem:** a controller dies between "send reboot" and "record it"; the restart doesn't know whether the reboot happened, and two controllers might both act

**Changed:** stateless controllers, one leader with a fenced lease in the database; every action is "write intent, send keyed command, learn the result by observing the machine"

- **Lease:** the leader renews a lease row every 10 s (expires after 30 s); a standby takes over by bumping the epoch. Every transaction (task updates, planner admits) reads the lease row FOR SHARE and goes on only if epoch = mine, and the agent rejects commands with an older epoch, so a paused old leader can't act after it wakes. BMCs can't check an epoch, so the leader sends a BMC command only while its lease has more than 10 s left on its own clock, and right before sending re-checks that the machine still has no heartbeat
- **Write intent first:** the task row moves to the next state with attempt + 1 and a deadline before the command is sent. A crash after the write but before the send costs one command, re-sent on resume; never two
- **Keyed commands:** the agent stores (task_id, attempt) and its result; a repeat returns the stored result. Install checks the slot's hash and skips if already written; reboot compares the current boot_id with the one recorded at the request, and if it changed, the reboot already happened
- **Observe, don't trust replies:** progress comes from heartbeats and BMC power state, not from a command's reply. Resume = load every non-terminal task, observe its machine, then continue from its state
- **Out-of-band:** the BMC sits on a separate management network, so power state and power cycle work when the OS is hung or the data network is down; power cycles are counted in the task row before they are sent, so the cap of 2 holds across crashes
- **Controller down:** each admitted machine finishes the step it was sent and waits, cordoned; nothing new is admitted, so capacity never drops below the budget

**Size:** 40,000 machines × \~8 state changes ≈ 320k task updates in \~3 days ≈ 1–2 writes/s; at most 1,200 machines in flight, observed every 30 s ≈ 40 reads/s; one small database with a synchronous replica. Failover: \~30 s for the lease to expire, then a few seconds to re-observe 1,200 machines

**When things fail:** leader crash mid-reboot → the new leader sees rebooting with boot_id_before, sees a new boot_id, moves on; old leader wakes after a long pause → its transactions see a newer epoch and abort, and the agent rejects its epoch; database down → nothing new is admitted, in-flight machines finish their current step and stay cordoned until it returns; management network down → stuck machines wait at their deadline and keep counting against the budget

**Trade-off:** I chose one leader with state rows and a fenced lease in an ordinary database because the load is tiny and anyone can query the state. A durable workflow engine gives retries and history for free; I'd switch if many kinds of fleet operations share it, or run one controller per region if regions must work cut off.

**In the interview:** "State lives in SQL behind one leader with a fenced lease. A standby takes over by bumping the epoch; every transaction checks it and the agent rejects older ones, so a paused old leader can't act. Every action writes its intent first: the row moves to the next state, attempt plus one, before the command is sent, so a crash costs one resend. Commands are keyed by task and attempt, so a repeat returns the stored result, and a changed boot id means the reboot already happened. Progress comes from heartbeats and BMC power state, never from replies. If the controller is down, admitted machines finish their step and wait cordoned. I chose this over a durable workflow engine because the load is tiny; I'd switch if many fleet operations shared it. Here I'd do the math: 40,000 machines times 8 state changes over 3 days is 1 to 2 writes a second, and 1,200 in flight observed every 30 seconds is 40 reads a second."
