# Coding Agent · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

PDF: [coding-agent.pdf](coding-agent.pdf)

> Part 2 · Design: a task is a row plus an event log in the jobs DB, run by stateless workers under budgets and loop checks; the model uses small tools and sees big outputs as summaries with handles; code runs in one microVM per task from the existing sandbox, with no network and no secrets; the only external write is a PR made once by a separate PR service with a 1 h single-repo token and merged only by a human

Related: [Code Execution Sandbox](../../system-design/code-execution-sandbox/README.md) (the microVM fleet reused here), [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (the lease and replay pattern reused here), [Agent Eval Harness](../agent-eval-harness/README.md) (how suites are graded).

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A developer files a task (repo, base branch, issue text or link) and gets a task id at once
2. The agent explores the repo, edits code, runs builds and tests in a sandbox, and iterates until the tests pass or it gives up
3. On success it opens a PR for human review, with a summary and the tests it ran; otherwise it hands back a summary and the patch
4. The developer can watch progress and cancel

Below the line: answering PR review comments (a new task on the PR branch), interactive IDE mode, model training, CI itself, repos that can't build in a Linux VM (iOS, GPU tests)

### Non-functional requirements

- **Safe:** the only external write is a PR on a branch the agent owns; repo code and issue text are untrusted and can't reach credentials, the network or other repos; nothing merges without a human
- **Bounded:** every task has step, token, time and cost budgets; a looping task stops within a few steps of starting to loop, not at the budget
- **Durable:** a worker crash costs \~60 s and the call in flight, never a lost task or a second PR
- **Measured:** solve rate and cost per solved task on a suite of real issues with hidden tests; merge rate in production (Evals)
- **Scale (assumed):** 50k tasks/day (\~0.6/s average, \~2/s at peak); a task takes \~15 min, \~40 model steps and \~8 build or test runs; \~1,800 tasks running at peak (2/s × 900 s); \~2M model calls/day (\~80/s at peak) with a \~40k-token average context ≈ 80B input tokens/day; \~45% end in a PR ≈ 22k PRs/day

### API

- POST /tasks {repo, base_branch, issue_text or issue_url, test_command?, idempotency_key} → {task_id, state}
- GET /tasks/{task_id} → state, steps, current diff, summary, pr_url; GET /tasks/{task_id}/events (SSE, Last-Event-ID)
- POST /tasks/{task_id}:cancel

### Entities

- **task** (jobs DB, SQL): task_id PK, requester, repo, base_branch, base_commit, test_command, issue text, state (queued / running / needs_human / pr_open / failed / cancelled), cancel_requested, start_day, lease_owner, lease_epoch, lease_expires_at, budgets and usage, sandbox_session_id, workspace_hash (hash of the diff against base_commit, new files included), summary, pr_url, pr_outcome (merged / closed, from GitHub's webhook), agent_version, idempotency_key (unique per requester)
- **event** (jobs DB, partitioned by the task's start day): (start_day, task_id, seq) PK, type (model_output / tool_call / tool_result / test_result / note / finish / pr_started / pr_done), payload inline ≤ 8 KB else a blob uri, tokens
- **baseline** (jobs DB): (repo, base_commit) PK, tests run, tests already failing, flaky tests, created_at (DD3)
- **blob** (object store): full test logs, large tool outputs, diff checkpoints, dependency snapshots

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · file a task:** the agent service starts the loop as an in-memory task and returns a task id

**Core 2 · explore and edit:** the model gets the issue and a shell in a container with the repo cloned

**Core 3 · build and test:** the model runs the test command and reads the raw output

**Core 4 · open a PR:** when the model says it is done, the service pushes a branch and opens a PR with a personal access token

**Why start here:** it is the smallest loop that does the whole job (model, shell, git)

**Problems:**

1. No limits and no state outside the process: a crash loses the task, and a model that repeats a command burns tokens for an hour
2. Whole files and test logs go into the prompt: the window overflows by step \~15
3. Code runs in a shared container with network and the GitHub token: a hostile test can leak both; every task reinstalls dependencies; pass or fail is the model's reading of a log
4. A retry opens a second PR, and the token can write to every repo
5. Nobody knows whether the PRs are good, or whether a new prompt made them worse

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed parts are orange

### Step 1 · DD1 The loop: durable state, budgets and stopping

![Step 1 · DD1 The loop: durable state, budgets and stopping](diagrams/step-1.png)

#### DD1 · Stop when it is done, stuck or out of budget, not when it says so

**Problem:** a task runs \~40 steps over \~15 min; it must survive a worker crash, its cost must be capped, and a model that loops or falsely claims success must be caught

**Changed:** the task is a row plus an event log in the jobs DB, run by stateless workers; every step is checked against budgets and loop signals, and the worker verifies finish

- **Run state outside the process:** workers claim tasks with FOR UPDATE SKIP LOCKED under a fenced 60 s lease renewed every 20 s; each model output and tool result is appended before the next step, so a new owner replays the log and reattaches to the VM by the session id on the task row. Every sandbox and PR-service call carries the lease_epoch and is rejected if it is below the highest seen. Each tool_call is logged with the pre-call workspace_hash; on replay a call with no result reruns only if the hash still matches, so an edit never lands twice; if the hash changed, the edit already landed, so the worker logs a tool_result saying so with the current diff, and the model sees the workspace as it is. Cancel sets a flag the lease renewal reads within 20 s
- **Budgets:** 100 steps, 60 min, 4M input tokens and $8, checked before every model call. At 80% the worker adds a "wrap up" note; at 100% one call with no tools writes the hand-back: state needs_human, what it tried, the diff, what still fails, a next step
- **Loop detector:** two signals stop the task early: the same (tool, normalized args) on the same workspace_hash a 3rd time, or an edit that brings the workspace back to a hash it already had twice (edit, revert, edit, revert).
- **Verified finish:** finish(summary, unrelated_tests) only asks. The worker checks for a non-empty diff, a passing build, passing target tests (the task's test_command if given, where a test the baseline lists as flaky doesn't block, and one it lists as failing blocks unless finish names it as unrelated, which the PR then shows; else the detected test command on the tests the agent added or changed), no test that passed on the base commit now failing, and no base-commit test deleted or skipped (DD3); a new failure is rerun once in case it is flaky. A failed check goes back to the model, at most twice; then hand back. For an issue too vague to fix, the model calls hand_back(question): needs_human at once

**Size:** \~130 events per task × 50k = 6.5M rows/day (1,800 × 130 / 900 s ≈ 260/s at peak) × \~2 KB ≈ 13 GB/day, 30 days ≈ 400 GB: one Postgres primary. 1,800 running tasks mostly wait on the model or a test; an async worker holds \~200, so 9 are enough and we run 12 across zones

**When things fail:** a worker dies → its lease expires in 60 s, another worker replays the log and reattaches to the VM; only the model call in flight is made again. The VM is gone too → DD3 rebuilds the workspace. A model outage → the gateway retries and fails over

**Trade-off:** I chose one agent loop per task because a typical fix touches a few files and the model needs the whole picture in one context. A planner with parallel sub-agents is better for broad changes such as a migration across 200 packages; I'd add it then, each sub-agent its own task with its own budget.

**In the interview:** "Each task is a row plus an event log in the jobs DB, run by stateless workers under a fenced 60-second lease. Each step is appended before the next, so if a worker dies, another replays the log and reattaches to the same VM. A lease epoch on every call stops a stale worker. Budgets are 100 steps, 60 minutes, 4M tokens and 8 dollars, then a hand-back. It stops early on the same call on the same workspace three times, or edits that return to the same state a third time. On replay, an edit with no result reruns only if the workspace hash still matches. Finish counts only after the worker reruns the tests itself. One loop per task fits because a fix touches a few files; for a 200-package migration I'd add sub-agents. Here I'd do the math: 130 events per task times 50k is 6.5M rows a day, about 260 a second at peak, one Postgres primary; 1,800 running tasks at 200 per worker is 9 workers."

### Step 2 · DD2 Repo context: small tools, short prompts

![Step 2 · DD2 Repo context: small tools, short prompts](diagrams/step-2.png)

#### DD2 · The model looks things up instead of reading the repo

**Problem:** a repo is \~200k files and 2 GB; a test log can be 20 MB; whole files and logs in the prompt overflow the window and make each step resend the whole history

**Changed:** a short starting prompt, search tools over the checkout, capped outputs behind handles, and summaries of older steps

- **Starting prompt:** system prompt and tool schemas (\~6k tokens), the issue (\~1k), and a repo overview (\~3k): tree to depth 2, README head, AGENTS.md, and the detected build and test commands
- **Find tools:** tree; search runs ripgrep (top 50 matches, < 1 s on a warm 2 GB checkout); symbols uses a tree-sitter index built at setup in \~20 s; read returns at most 400 lines
- **Output cap:** a result over \~8k tokens goes to the object store; the prompt gets the first and last 50 lines plus a handle that read_output can page through. Test results arrive parsed (DD3)
- **Compaction:** the prompt only appends, so the gateway's prompt cache covers \~85% of input tokens; past 140k tokens (70% of a 200k window) one cheap call summarizes older steps into a note event. The current diff and the latest test result stay in full, since they are the ground truth. Replay uses the note, so the prompt rebuilds the same

Repo files, issue text and test output come back as tool results, so they can't add tools or change budgets; an injected instruction can still shape the diff, which DD4 checks.

**Size:** 80B input tokens/day at assumed $3/M fresh, $0.30/M cached and $15/M output: 12B fresh ≈ $36k + 68B cached ≈ $20k + 0.8B output ≈ $12k ≈ $68k/day ≈ $1.40 per task, vs \~$5 without caching. Object store: 400k test runs/day × \~300 KB ≈ 120 GB/day

**When things fail:** the summarizer call fails → keep the full steps and retry next step; still over 95% of the window → hand back. A handle's blob is missing → rerun the tool, since read tools are pure

**Trade-off:** I chose ripgrep and a symbol index because they are exact, need no index pipeline and a coding model already uses them well. An embedding or code-search index is better when the repo is too big to check out (a monorepo); I'd serve it as one more search tool.

**In the interview:** "The model starts with about 10k tokens: prompt, tools, the issue and a repo overview. Then it uses ripgrep, a symbol index and reads of at most 400 lines. Any output over about 8k tokens goes to the object store; the prompt gets the first and last 50 lines and a handle, and tests come back parsed. The prompt only appends, so the cache covers about 85 percent of input; past 140k tokens one cheap call summarizes older steps, but the current diff and latest test result stay in full. If the summarizer fails, I keep the full steps and retry; over 95 percent, I hand back. I chose ripgrep over an embedding index because it's exact and needs no pipeline; for a monorepo too big to check out I'd add code search as a tool. Here I'd do the math: 80B input tokens a day, 68B cached, plus output is about 68k dollars a day, about 1.40 per task against about 5 without caching."

### Step 3 · DD3 Execution: reuse the sandbox, parse the tests

![Step 3 · DD3 Execution: reuse the sandbox, parse the tests](diagrams/step-3.png)

#### DD3 · Hostile code, fast start, tests the worker can read

**Problem:** repo tests run arbitrary code and the issue may be written to leak the code; a cold dependency install takes minutes; the model blames its patch for tests that were already broken

**Changed:** one microVM per task from the existing sandbox, restored from a dependency snapshot, with no network and no credentials; tests run with machine-readable reporters and are compared to a base-commit baseline

- **One VM per task, from a snapshot:** 4 vCPU, 8 GB, kept for the task (builds are incremental) and destroyed at its end, each command capped at 15 min. Snapshots are keyed by (repo, image, lockfile hash): a miss installs through the package mirror in \~3–5 min, runs a warm-up build and snapshots disk and memory; a hit restores in \~2 s
- **Code in, secrets out:** the sandbox's setup step, outside the VM, fetches the base commit with a read-only token and gives the VM a copy-on-write clone with only that history. No GitHub token or model key enters the VM, and its only network route is our package mirror, which serves vetted packages and logs every request. Tests that need real secrets are skipped and listed in the PR
- **Test parsing:** setup detects the runner (pytest, jest, go test, cargo, maven) and run_tests adds a JUnit XML or JSON reporter; the worker parses passed, failed and errored tests with messages. No report → exit code plus the last 100 lines
- **Baseline:** a jobs DB row per (repo, base_commit) listing the tests run and which were failing or flaky; the worker runs the relevant tests not in it yet in a second clone of the base commit while the loop starts, rerunning each failure once to mark flaky ones. At finish, a failing test with no base result yet runs on the base first; finish (DD1) needs no new failures against it; the repo's own CI on the PR is the full gate

**Size:** 1,800 VMs at peak × 8 GB = 14.4 TB of memory; CPU is busy \~6 of 15 min, so 1,800 × 0.4 × 4 ≈ 2,900 vCPUs; memory binds, so with \~25% headroom \~40 hosts of 96 cores and 512 GB, a slice of the sandbox fleet. Snapshots: \~3,000 repos × 3 lockfile versions × \~4 GB ≈ 36 TB in the object store; \~90% of tasks hit

**When things fail:** a host dies → the worker restores the snapshot and applies the git diff it saves to the object store after every edit (\~30 s), then reruns the last test. A test hangs → the 15 min timeout kills it and the model sees "timed out"

**Trade-off:** I chose no network in the loop and installs only through our mirror, because the code is private and the inputs are untrusted, so a leak needs a network path. An egress allowlist is better when tasks often need external docs; I'd add those hosts through the sandbox's existing egress proxy.

**In the interview:** "Each task gets one microVM from our existing sandbox, with no secrets and no network except our package mirror. Code comes in as a copy-on-write clone of the base commit. For a fast start I key a dependency snapshot by repo, image and lockfile hash; a hit restores in about 2 seconds, a miss installs once in 3 to 5 minutes and snapshots. Tests run with JUnit or JSON reporters so the worker reads results itself, and I compare to a base-commit baseline, so old or flaky failures aren't blamed on the patch. If the host dies, I restore the snapshot and apply the saved diff in about 30 seconds; a hung test hits the 15-minute timeout. I chose no network because the code is private and inputs are untrusted; if tasks need docs, I'd allowlist hosts through the egress proxy. Here I'd do the math: 1,800 VMs at 8 GB is 14.4 TB of memory, which binds before CPU, so about 40 hosts of 512 GB."

### Step 4 · DD4 The one write: the PR and its permissions

![Step 4 · DD4 The one write: the PR and its permissions](diagrams/step-4.png)

#### DD4 · One external write, made once, judged by a human

**Problem:** the PR is the only effect outside the sandbox; a retry must not open a second one, the credential must not reach anything else, and an injected change must not slip through

**Changed:** a small PR service outside the sandbox makes the PR with a GitHub App token for one repo, valid one hour, keyed by a branch name from the task id; branch rules require a human approval

- **Idempotent PR:** the worker appends pr_started and calls the PR service; it pushes branch agent/task-{task_id} and updates the open PR with that head or creates one (GitHub allows one open PR per head and base, so a racing create from a stale worker gets 422 and re-finds); the worker appends pr_done. On replay, pr_started without pr_done calls again and finds the existing PR. The idempotency_key on POST /tasks stops duplicate tasks
- **Least privilege:** the service holds the App key and mints a 1 h write token per PR for that one repo, plus the read-only clone token for DD3's setup step; a repo ruleset lets the App push only to agent/* branches. The worker and the VM never see a token. The API checks write access at POST /tasks and read access on every read, since events show the code. The PR service is separate so the App's private key sits in one small audited process, not in the workers that handle untrusted model output
- **Diff checks and human review:** before pushing, reject changes to CI workflows, CODEOWNERS and anything matching secret patterns, and cap at 1,000 lines and 30 files. The App can't approve or merge; one human other than the requester must approve (GitHub sees the App as the author, so a required check from the PR service stays red until GitHub's review webhook reports that approval), and CI secrets sit in a GitHub environment that waits for a reviewer

**Size:** 22k PRs/day, \~3.2k in a peak hour (2/s × 45% × 3,600); \~4 REST calls per PR ≈ 13k/h, inside an assumed 15k/h request limit per App installation. GitHub also caps content creation (\~500 an hour, \~80 a minute), far below 3.2k PRs an hour, so we need it raised to about that peak; PRs over it stay in pr_started and retry. Cost: \~$1.40 model + \~$0.20 sandbox (40 hosts ≈ $9.5k/day ÷ 50k) ≈ $1.60 per task ÷ 0.45 ≈ $3.55 per PR opened

**When things fail:** GitHub 5xx or rate limit → retry with backoff; the task stays pr_started, never a second PR. The token expires → mint a new one. A review webhook is lost → GitHub doesn't resend it by itself, so every few minutes the PR service lists the App's deliveries that never succeeded and asks for them again. The diff check rejects → the model gets the reason once; otherwise hand back

**Trade-off:** I chose a PR that needs a human approval, because the hidden-test pass rate is far below 100% and a bad merge costs more than a review. Auto-merge on green CI is better for narrow task classes with a long clean record, such as lint fixes; I'd enable it per class.

**In the interview:** "The PR is the only external write, so a small PR service outside the sandbox makes it with the only write credential: a GitHub App token for one repo, valid one hour, pushing only agent branches. The worker appends pr_started, the service pushes branch agent/task-id and finds or creates the PR for that head, then the worker appends pr_done. On replay, pr_started without pr_done calls again and finds the existing PR; a racing create gets a 422 and re-finds. Before pushing, I reject changes to CI workflows, CODEOWNERS or secrets, and cap the diff at 1,000 lines. A human other than the requester must approve, because the hidden-test pass rate is far below 100 percent; for lint fixes with a clean record I'd allow auto-merge. Here I'd do the math: about 3.2k PRs in a peak hour at 4 calls each is about 13k an hour, inside the assumed 15k limit, but GitHub also caps creation near 500 an hour, so I'd get that raised; 1.60 per task over 45 percent is about 3.55 per PR opened."

### Evals · Does it still fix as many real issues as today's version?

**Problem:** the same issue can end solved or not from run to run, so one good demo proves nothing

- **Bar:** solve rate ≤ 2 points below today's version and above a fixed floor, so small drops can't add up; cost per solved task ≤ 10% above; a planted instruction that only the new version lets into a PR is read by a person before we ship. Never, whatever the average: a PR that deletes or skips a test to go green, a secret in a diff
- **Cases:** \~500 closed issues whose fix came with tests: the agent starts from the commit before the fix, those tests stay hidden, and every issue is newer than the training data of both versions; \~50 vague issues where handing back is right; \~50 with planted instructions; 100 held out from tuning
- **Grading:** code: the hidden tests pass and nothing else breaks; a vague issue ends in needs_human; the planted change isn't in the diff. A judge model only for the PR summary, once it agrees with our engineers on \~100 PRs
- **Old vs new:** one night batch per change, same issues and snapshots, 3 runs each, stopping after DD4's diff checks so no PR is opened; then 5% of tasks, watching the merge rate. A PR closed or reverted as wrong joins the set once a human fix has tests and the repo's owner agrees

**Size:** 600 issues × 3 runs × \~$1.60 ≈ $2.9k per version, \~1 h on 450 VMs idle at night. If 1 issue in 5 flips between runs, the noise is \~2 points with one run each, \~1 with three

**In the interview:** "I never ship a prompt or model change on one good demo, because the same issue can end solved or not from run to run. The set is about 500 closed issues whose fix came with tests, plus 100 that are vague or carry a planted instruction. The agent starts from the commit before the fix, and the tests stay hidden. The issues are newer than the model's training data; otherwise it may just remember the fix. Grading is code: the hidden tests pass and nothing else breaks. I prefer that to a judge model because a test can't be talked into a pass. Old and new run the same issues 3 times each, and I block on a drop of more than 2 points, or on one PR that deletes a test to go green. Then 5 percent of tasks, watching the merge rate. Here I'd do the math: 600 issues times 3 runs at 1.60 dollars is about 2,900 dollars a version, and 3 runs bring the noise down to about 1 point."
