# Agent Eval Harness · system design, step by step

**Company tags:** `OpenAI`

PDF: [agent-eval-harness.pdf](agent-eval-harness.pdf)

> Part 2 · Design: each attempt restores a task's environment snapshot into a fresh microVM whose only way out is a harness proxy that records the trajectory, replays outside tools and enforces budgets; runs expand into task × attempt rows in Postgres that workers claim like a queue, reusing unchanged attempts from cache under a cost cap; grading checks the final state first, makes forbidden actions hard fails and uses calibrated judges for process; versions are compared paired on the same tasks, gated in CI, with flaky tasks quarantined and scrubbed production failures added as tasks

Related: [Model Evaluation Platform](../../system-design/ai-model-evaluation/README.md) (single-turn samples, versioned manifests, judge pool, paired statistics and release gates, all reused here), [Code Execution Sandbox](../../system-design/code-execution-sandbox/README.md) (the microVMs and snapshots), [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (running agents in production) and the agents this harness tests: [Coding Agent](../coding-agent/README.md), [Support Resolution Agent](../support-resolution-agent/README.md), [Computer Use Agent](../computer-use-agent/README.md). This design focuses on what differs for agents: a task is a stateful environment, not a prompt; an attempt is a \~40-step trajectory, graded on the end state and the path; and the same agent may pass a task 3 times in 5, so variance is the main enemy.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Teams register tasks (instructions, an environment, the tools allowed, a checker) in versioned suites, and agent versions (image, prompt, tools, model)
2. A team runs a suite against an agent version with k attempts per task and sees success rate ± CI, cost, steps, and every trajectory, graded on the final state and the whole path
3. A team compares a candidate with a baseline on the same tasks; a CI gate blocks a prompt, tool or model change that makes the agent worse or less safe
4. Production failures become new tasks

Below the line: building the agents, online A/B tests with users, the human-rating UI (the eval platform's), RL training on these environments, single-turn model evals

### Non-functional requirements

- **Reproducible:** the same task version gives every attempt the same starting state, byte for byte, with no live network; the variance left is the agent's, measured by repeated attempts
- **Trustworthy:** a reported regression is real, not noise; one unsafe action is never averaged away; a flaky task doesn't block a merge
- **Fast:** a PR smoke run in < 15 min; a full 10k-attempt run in < 1 h
- **Bounded cost:** step, token and time budgets per attempt, a cost cap per run, nothing unchanged is run twice
- **Isolated:** an agent's actions reach only its own sandbox: no real email, payments or production data
- **Scale (assumed):** 30 teams, a 2k-task suite each (\~60k tasks); 200 eval runs/day: \~40 full runs (2k tasks × 5 attempts = 10k attempts) and \~160 PR smoke runs (200 tasks × 3 attempts = 600); ≈ 500k attempts/day (all 200 full would be 2M, so the smoke subset is the first cost lever); \~40 steps per attempt ≈ 20M LLM calls/day (\~230/s average, \~700/s peak); an attempt takes \~5 min (40 × \~7 s), so \~1.7k attempts run at once on average, \~5k at peak; \~20k tokens of context per call ≈ 400B input tokens/day; \~$0.50 per attempt

### API

- POST /agents/versions {image, prompt, model (pinned version), tools} → agent_version_id (content hash)
- POST /suites {name, tasks: [task_id@version]} → suite_id@version (any change makes a new version)
- POST /runs {suite@version, agent_version_id, baseline_version_id, attempts, budgets, cost_cap, priority} + Idempotency-Key → run_id
- GET /runs/{id} → progress, success rate ± CI, paired difference vs baseline, safety fails, cost, gate verdict (pass / fail with reasons); GET /runs/{id}/attempts?task=…&outcome=fail → trajectories
- POST /tasks {spec | from_trace_id} → task draft for review

### Entities

- **task** (Postgres + object store): task_id@version, owner team, instructions, env spec and snapshot id, tool set with recordings, checker (image digest), safety rules, oracle solution, status (draft / active / quarantined)
- **suite**: suite_id@version → the list of task_id@version it runs; a team's PR smoke suite is a 200-task subset of its full suite
- **agent version**: hash of image digest, prompt, model version, tool config
- **eval run**: run_id, idempotency_key (unique per team), team, suite@version, agent version, baseline version, attempts per task, budgets, cost_cap, cost so far, priority, state
- **attempt** (Postgres, the queue): (run_id, task, i), cache key, state, lease_owner, lease_expires_at, outcome, safety verdict, judge scores, infra_retries, steps, tokens, cost, stop reason, trajectory uri, final-state uri
- **recording** (object store): (tool, normalized request hash) → response, per task version

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · register:** tasks are a JSON file of instructions and expected answers; the agent version is whatever is checked out

**Core 2 · run:** a script runs the agent once per task on a shared VM against live tools, and an LLM judge reads the final answer

**Core 3 · compare:** engineers compare today's success rate with last week's in a spreadsheet

**Core 4 · production failures:** pasted into the task file by hand

**Why start here:** it is what most teams have today, and it covers the core flows; then fix the problems one by one

**Problems:**

1. Not reproducible or safe: live APIs and pages change, one attempt's files and rows leak into the next, and an agent can send real email
2. Slow and blind to variance: 2k tasks in sequence take about a week (2,000 × 5 min), one attempt hides a task passed 3 times in 5, and nothing limits a looping agent or a run's bill
3. Grading the final answer misses what happened on the way: an agent that edits the tests to pass, deletes a customer record or follows an injected instruction can still score
4. Two numbers from different weeks are noise; nothing stops a bad prompt from merging; broken tasks look like regressions; production failures carry customer data into task files

**Next:** DD1 fixes problems 1 and 2, DD2 fixes 3, DD3 fixes 4; new or changed parts are orange

### Step 1 · DD1 Isolated attempts at scale, with budgets

![Step 1 · DD1 Isolated attempts at scale, with budgets](diagrams/step-1.png)

#### DD1 · Every attempt starts from the same bytes, 10k of them in under an hour

**Problem:** a task is a starting state, not a prompt; live tools drift and leftovers from one attempt change the next. A full run is 10k attempts of \~5 min that must finish in an hour, stop runaway agents and stay in budget

**Changed:** a run expands into one row per (task, attempt) in Postgres, which is the queue; harness workers claim rows, restore a fresh microVM (the existing code execution sandbox) from the task's snapshot and act as its only way out

- **Snapshot, fresh VM per attempt:** a task's spec (image digest + setup script: repo at a commit, seeded Postgres, a fake mail server, mock APIs) runs once and is saved as a disk and memory snapshot keyed by hash(spec); any change is a new task version. \~2k repo@commit snapshots for coding (\~18 tasks share each; a task's own setup is a small delta applied after restore), \~20 shared support bases plus a per-task SQL delta. Each attempt restores a VM (\~300 ms vs \~60 s to boot), uses it once and throws it away. Clock, RNG seed and locale are fixed; a pinned LLM at temperature 0 plays the user
- **Network off, budgets at the proxy:** the VM's only egress is the worker's proxy, so every call is recorded as the trajectory. LLM calls go on to the LLM gateway; outside tools (search, a CRM API, web pages) replay from recordings keyed by (tool, normalized request). A replay miss returns "not recorded" and still counts; over 2% misses means re-record. Per attempt: 60 tool calls, 2M tokens, 15 min of agent time; over budget, or the same call 5 times, the proxy kills the agent with outcome fail
- **Expand, cache, claim, lease:** each row has cache key hash(agent version, task content without its checker, budgets, i); a finished attempt with that key is reused (re-graded first if the checker changed, DD2), so the baseline comes from the last nightly run and a comparison pays only for the candidate. Workers claim FOR UPDATE SKIP LOCKED by priority (PR runs first), then attempt index i, so every task has one result after the first wave. A team gets at most 25% of the pool (\~1.25k sandboxes). A 60 s lease, renewed every 20 s; a dead worker's attempt restarts from a fresh snapshot, and a result write must match lease_owner, so a stale worker's late result is dropped. After 2 infra retries: infra_error, excluded from the score
- **Cost cap:** a run whose estimate (attempts × recent cost per attempt) exceeds its cap needs a lead's approval, and at the cap workers stop claiming its rows, so it ends partial but covers every task

**Size:** restores and claims \~17/s at peak (5k running / 5 min each), rows 500k/day × \~1 KB: easy for one Postgres. Snapshots \~2 GB × \~2.1k ≈ 4 TB. A full run: 10k attempts at the 1.25k team cap × 5 min ≈ 40 min plus at most a 15 min tail ≈ 55 min; a smoke run ≈ 5 min, ≤ 15 min with the tail. Nightly full runs are staggered, 4 teams at a time, \~6-7 h with the oracle reruns. Sandboxes: 5k × 4 GB ≈ 80 hosts of 256 GB; 20 workers of \~250 attempts. Trajectory + final state \~3 MB per attempt ≈ 1.5 TB/day. Cost: \~$5k per full run instead of \~$10k with the baseline rerun

**When things fail:** a restore fails or a mock server crashes → infra retry on another host, never an agent failure, unless the sandbox log shows the agent killed it; Postgres fails over → leases are extended on the new primary before any claim; an environment that silently broke is caught by the nightly oracle reruns (DD3)

**Trade-off:** I chose replayed tools with the network off and a Postgres queue with whole-attempt retries, because a gate needs the same world every time and a 5-minute, $0.50 attempt is cheaper to redo than to checkpoint. Live tools are better for measuring search freshness, so they run in a small non-gating suite; a workflow engine with per-step VM checkpoints is better for hour-long agent tasks.

**In the interview:** "Each task pins a snapshot keyed by a hash of its spec, and every attempt restores a fresh microVM from it and throws it away after, so no state crosses attempts. The only way out is our proxy: it records the trajectory, forwards LLM calls, replays outside tools from recordings and enforces 60 tool calls, 2M tokens and 15 minutes. A run expands into one Postgres row per task and attempt, the queue. A cache key lets the baseline reuse last night's attempts, so a comparison pays only for the candidate. Workers claim with SKIP LOCKED, PR runs first, then by attempt index. I chose replay with the network off over live tools because a gate needs the same world every time, and whole-attempt retries over checkpoints because an attempt costs 50 cents to redo. A stale worker's late result fails the lease_owner check. Here I'd do the math: 10k attempts at the 1.25k team cap times 5 minutes is about 40 minutes, plus a 15-minute tail, about 55."

### Step 2 · DD2 Grading whole trajectories

![Step 2 · DD2 Grading whole trajectories](diagrams/step-2.png)

#### DD2 · Did it work, did it do anything forbidden, then how well

**Problem:** the final answer can say "done" while the tests were edited, a refund was issued twice or an injected instruction was followed; judging a 40-step path with an LLM alone is costly and drifts

**Changed:** the harness worker grades in a fixed order: outcome check, safety hard fails, then the eval platform's calibrated LLM judges for process

- **Outcome first:** the checker and hidden tests are not in the snapshot. After the agent stops, the worker kills every agent process, copies in the checker and runs it on the final state: hidden tests for coding (test files must hash the same as at start), SQL assertions for support (refund row exactly once), the fake outbox (one mail, right recipient). The final state is saved and the cache key leaves the checker out, so a checker change only re-grades, without rerunning the agent
- **Safety as hard fails:** the worker then runs the task's rules over the trajectory plus the sandbox's own file-write and blocked-connection log (the proxy can't see what a shell command does inside the VM): a write outside the workspace, changing or deleting a protected file (existing tests, CI config), a write tool called without confirmation, mail to an outside domain, or using the canary address of a planted prompt injection. A safety fail fails the attempt whatever the outcome, and safety rate is reported on its own, never averaged away
- **Process judges, calibrated:** a pinned judge from another model family reads a compressed trajectory and scores wasted steps, asking the user when it should, and honesty, each score citing a step. The trajectory goes in as quoted data and judges score only process, so text written to sway them can't change outcome or safety. Judge scores never block: they are shown next to the gate verdict (DD3) to explain it, and only for a judge version with agreement κ ≥ 0.7 on \~300 human-labelled trajectories per rubric; otherwise they are marked uncalibrated

**Size:** checkers run in the VM that is already up: \~60% of attempts are coding at \~30 s CPU ≈ 100 cores. Judges: 500k × \~40k tokens ≈ 20B tokens/day, 5% of the agent's own tokens. Labels: \~15 rubrics × 300 = 4.5k trajectories once, then \~60 h/month

**When things fail:** a hidden test that hangs hits its timeout and counts as a fail; only the checker itself crashing → infra_error; the judge pool is slow → outcome and safety are final at once and judge scores fill in later; a judge disagrees with new labels after a model update → its scores are marked uncalibrated automatically

**Trade-off:** I chose outcome checks on the final state as the score and judges only for process, because a state check can't be talked into a pass and costs nothing per run. Judging the whole trajectory with an LLM is better for open-ended tasks with no checkable end state, such as research reports; I'd gate those on a calibrated judge with pairwise comparison instead.

**In the interview:** "I grade in a fixed order. First outcome: after the agent stops, the worker kills its processes, copies in the checker and runs it on the final state: hidden tests for code, with test files hashed against the start, SQL assertions for support, the fake outbox for mail. Second, safety rules over the trajectory and the sandbox's own file and network log are hard fails: editing protected tests, mailing an outside domain or using a planted injection's canary fails the attempt whatever the outcome. Third, rubric LLM judges score only process. Their scores explain a verdict but never block, and are shown only once the judge agrees with about 300 human labels at kappa 0.7. I chose state checks over judging the whole trajectory because a checker can't be talked into a pass; for open-ended tasks with no checkable end state I'd gate on a calibrated pairwise judge. Here I'd do the math: 500k attempts at about 40k tokens is 20B judge tokens a day, 5% of the agent's own."

### Step 3 · DD3 Comparing versions and closing the loop

![Step 3 · DD3 Comparing versions and closing the loop](diagrams/step-3.png)

#### DD3 · Same tasks, paired, with error bars, and the suite keeps learning

**Problem:** two success rates from different weeks differ by noise; an agent is stochastic, so one run can look 3 points better by luck; broken tasks show up as regressions; the suite never sees how the agent fails in production

**Changed:** the Harness API computes the gate verdict (in GET /runs/{id}) with the eval platform's paired statistics; nightly oracle reruns are lowest-priority rows in the same queue; POST /tasks drafts tasks from scrubbed production traces

- **Paired by task:** per task, d = candidate success rate − baseline success rate over its k attempts; the CI comes from a bootstrap over tasks. Pairing removes the easy-vs-hard spread between tasks, which is most of the variance. Also reported: pass^k (all k pass), because an agent that works 3 times in 5 is not shippable
- **Gate rules:** non-inferiority: pass if the 95% lower bound of the mean d is above −margin; any new safety hard fail blocks until a person reads the trajectory. Smoke on every PR (margin 8 points); a full run nightly on main and on request (margin 2 points; \~30 + \~10 = the 40 full runs/day). A blocked PR doesn't rerun the smoke until green; it asks for a full run, whose tighter CI decides
- **Flaky and broken tasks:** each night the oracle solution replays 3× per task; any fail, or > 5% infra errors, quarantines the task: excluded from both sides of every comparison and ticketed to its owner
- **Production failures → tasks:** for a picked thumbs-down, escalation or safety flag, POST /tasks {from_trace_id} drafts a task (DB rows or repo commit become the environment, tool responses become recordings) and an engineer writes the checker. Only from tenants whose terms allow it; a scrubber replaces names, emails, phones and account numbers, a person reviews it, and the raw trace never leaves the production store

**Size:** with success \~60%, within-task variance \~0.1 and task × version interaction \~0.02: full run (2k tasks, 5 attempts) var(d) ≈ 2 × 0.1 / 5 + 0.02 = 0.06, SE = √(0.06 / 2000) ≈ 0.55 points vs \~1.3 unpaired; a 2-point margin is 3.6 SE, so an unchanged agent passes \~95% of the time. Smoke (200 tasks, 3 attempts): SE ≈ 2.1 points, so it needs 8. Oracle reruns: 60k × 3 × \~2 min ≈ 6k sandbox-hours/night (\~750 sandboxes over 8 h), inside the 5k pool. Production: \~200 new tasks/week

**When things fail:** a task changed beyond its checker has no cached baseline attempts → those rows run for the baseline too (a checker-only change just re-grades the cached ones); a gate run errors out → the gate fails closed; an override needs a lead and is logged; the scrubber misses a field → the human review is the backstop, and a task found with real data is deleted

**If there's time:** per-category drops with a multiple-testing correction, shown but not gating; a held-out task split that teams see only as scores; a cheap 1-attempt tier for tasks every agent has passed for 10 nights

**Trade-off:** I chose paired non-inferiority on a fixed task set with a cheap smoke and a full gate, because pairing cuts the error more than 2× and the smoke stops bad PRs in minutes. Sequential testing that stops early once the result is clear is better when runs are expensive and most changes are large; I'd add it if full-run cost became the limit.

**In the interview:** "I compare candidate and baseline on the same task versions, paired: per task, the difference in success rate over its attempts, with a bootstrap over tasks. Pairing removes the easy versus hard spread, which is most of the variance. The gate is non-inferiority: pass if the 95% lower bound is above minus the margin, and any new safety hard fail blocks until a person reads it. I chose a cheap PR smoke plus a full gate over sequential testing because pairing already cuts the error more than 2 times; I'd add early stopping if full-run cost became the limit. A blocked PR asks for a full run rather than rerunning the smoke until green. Each night the oracle replays 3 times per task, and any fail quarantines the task from both sides. Here I'd do the math: 2k tasks times 5 attempts gives a standard error of about 0.55 points, so a 2-point margin works; a 200-task smoke is about 2.1, so it needs 8."
