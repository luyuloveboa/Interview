# Coding Agent · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

> Part 2 · Design: a task is a row plus an event log in the jobs DB; stateless workers run one agent loop per task under step, token, time and cost budgets, stop early on repeated calls or no progress, and hand back a summary when stuck; the model works through small tools (tree, ripgrep, symbols, ranged reads, exact edits) and sees big outputs only as parsed summaries with handles; code runs in one microVM per task from the existing sandbox, restored from a per-repo dependency snapshot, with no network and no secrets; the only external write is a PR made by a separate PR service with a 1 h single-repo token, found-or-created by branch name, and merged only by a human

Diagrams are Mermaid. Orange = new or changed in that step. Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (general event log, tool gateway, approvals), [Code Execution Sandbox](../../system-design/code-execution-sandbox/README.md) (the microVM fleet reused here), [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (the jobs-DB lease and replay pattern reused here), [Agent Eval Harness](../agent-eval-harness/README.md) and [AI Model Evaluation](../../system-design/ai-model-evaluation/README.md) (how suites are run and graded), [Untrusted Content Assistant](../untrusted-content-assistant/README.md) (prompt injection in depth). This design focuses on what differs: the agent's workspace is a whole repository, success is checkable by running tests, and the one side effect is a pull request.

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
- **Measured:** solve rate and cost per solved task on a suite of real issues with hidden tests; merge rate in production
- **Scale (assumed):** 50k tasks/day (\~0.6/s average, \~2/s at peak); a task takes \~15 min, \~40 model steps and \~8 build or test runs; \~1,800 tasks running at peak (2/s × 900 s); \~2M model calls/day (\~80/s at peak) with a \~40k-token average context ≈ 80B input tokens/day; \~45% end in a PR ≈ 22k PRs/day

### API

- POST /tasks {repo, base_branch, issue_text or issue_url, test_command?, idempotency_key} → {task_id, state}
- GET /tasks/{task_id} → state, steps, current diff, summary, pr_url; GET /tasks/{task_id}/events (SSE, Last-Event-ID)
- POST /tasks/{task_id}:cancel; POST /tasks/{task_id}:open-pr (a handed-back patch as a draft PR); POST /tasks/{task_id}:continue {guidance} → new task from the diff and summary

### Entities

- **task** (jobs DB, SQL): task_id PK, requester, repo, base_commit, issue text, state (queued / running / needs_human / pr_open / failed / cancelled), lease_owner, lease_epoch, lease_expires_at, budgets and usage, sandbox_session_id, workspace_hash (hash of the diff against base_commit, new files included), summary, pr_url, parent_task_id
- **event** (jobs DB, partitioned by day): (task_id, seq) PK, type (model_output / tool_call / tool_result / test_result / note / finish / pr_started / pr_done), payload inline ≤ 8 KB else a blob uri, tokens
- **blob** (object store): full test logs, large tool outputs, diff checkpoints
- **dependency snapshot** (sandbox service, DD3): (repo, image, lockfile hash) → snapshot id
- **test baseline** (DD3): (repo, base_commit) → tests already failing or flaky on the base commit

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  DEV[Developer] -- "POST task: issue + repo" --> AS[Agent service: loop in memory]
  AS -- "model calls" --> GW[LLM gateway]
  AS -- "git clone, shell commands" --> CT[Shared container with network and GitHub token]
  AS -- "push, create PR with a personal token" --> GH[GitHub]
```

#### Step 0: works, but has problems

**Core 1 · file a task:** the agent service starts the loop as an in-memory task and returns a task id

**Core 2 · explore and edit:** the model gets the issue and a shell; it runs cat, find and sed in a container with the repo cloned

**Core 3 · build and test:** the model runs the test command and reads the raw output

**Core 4 · open a PR:** when the model says it is done, the service pushes a branch and opens a PR with a personal access token

**Why start here:** it is the smallest loop that does the whole job (model, shell, git); then fix the problems one by one

**Problems:**

1. The loop has no limits and no memory outside the process: a crash loses the task, a model that keeps rerunning the same command burns tokens for an hour, and nothing decides when to stop
2. Whole files and full test logs go into the prompt: the window overflows by step \~15 and every step resends it all
3. Repo code and tests run in a shared container with network and the GitHub token in its environment: one hostile test or injected issue can leak the code or the token; every task reinstalls dependencies for minutes; pass or fail is the model's reading of a log
4. A retry opens a second PR, the token can write to every repo, and nobody knows whether the PRs are any good

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 The loop: durable state, budgets and stopping

```mermaid
flowchart LR
  DEV[Developer] -- "POST /tasks" --> API[API servers]
  API -- "insert task: queued" --> DB[(Jobs DB: tasks, event log)]:::new
  W[Agent workers: lease, replay, loop with budgets and progress checks]:::new -- "claim with SKIP LOCKED, fenced appends" --> DB
  W -- "model calls" --> GW[LLM gateway]
  W -- "validated tool calls" --> CT[Container]
  W -- "finish verified, or hand back summary" --> DB
  classDef new stroke:#f60,stroke-width:3px
  class DB,W new
```

#### DD1 · Stop when it is done, stuck or out of budget, not when it says so

**Problem:** a task runs \~40 steps over \~15 min; it must survive a worker crash, its cost must be capped, and a model that loops or claims success falsely must be caught

**Changed:** the task is a row plus an event log in the jobs DB, run by stateless workers; every tool call is validated, every step is checked against budgets and progress signals, and finish is verified by the worker, not trusted

- **Run state outside the process:** same pattern as the Durable Answer Agent: workers claim tasks with FOR UPDATE SKIP LOCKED under a fenced 60 s lease renewed every 20 s; each model output and tool result is appended before the next step. A new owner replays the log, so finished model calls are never paid twice. The sandbox VM lives outside the worker; its session id is on the task row, so the new worker reattaches to the same workspace. Every sandbox and PR-service call carries the lease_epoch and is rejected if the epoch is below the highest seen, so a stale worker that lost its lease can't keep editing the workspace or push an older diff over the new owner's
- **Tools are safe to redo:** read tools and run_tests are pure; edit takes (path, old_text, new_text) and fails if old_text isn't found exactly once. The worker appends each tool_call with the pre-call workspace_hash before running it; on replay, an edit or shell command with no result reruns only if the VM's hash still matches, else it already landed and its result is recorded (exact-match alone isn't enough: a new_text containing old_text would apply twice). The PR is the one non-repeatable call (DD4)
- **Malformed calls:** arguments are checked against the tool's JSON schema before running; an unknown tool or bad arguments return an error naming the field as the tool result and count as a step; 3 malformed calls in a row stop the task as a model error
- **Budgets:** 100 steps, 60 min, 4M input tokens and $8 per task, checked before every model call. At 80% of any budget the worker adds a note ("20 steps left, wrap up"); at 100% it calls the model once with no tools for a hand-back summary
- **Repeated calls:** the same (tool, normalized args) on the same workspace_hash, counting only steps not yet compacted (DD2) so a re-read after a summary isn't flagged: the 2nd time the result says "same as step N", the 3rd stops the task. **Oscillation:** a workspace_hash seen for the 3rd time (edit, revert, edit) stops it. **No progress:** the failing-test signature (failing test names + first error line) unchanged over 6 test runs that each followed an edit stops it
- **Verified finish:** the model calls finish(summary); the worker checks the diff is non-empty, the build passes, the target tests (the test_command or tests named in the issue, plus tests the agent added) pass and no test that passed on the base commit now fails (DD3; a new failure is rerun once so a flaky test doesn't reject a good patch); a base test that is now deleted or skipped counts as failing, and edits to existing test assertions are listed in the PR for the reviewer, so the model can't pass by weakening tests. A failed check goes back to the model as the tool result, at most twice; then hand back
- **Hand back:** state needs_human with a summary (what it found, what it tried, the current diff, what still fails, a suggested next step) and the patch; the developer can open it as a draft PR or :continue with guidance. Cancel sets a flag the lease renewal reads within 20 s

**Size:** \~130 events per task (40 steps × \~3, plus setup and finish) × 50k = 6.5M rows/day (\~75/s average, 1,800 × 130 / 900 s ≈ 260/s at peak) × \~2 KB ≈ 13 GB/day, 30 days kept ≈ 400 GB: one Postgres primary. Workers: 1,800 running tasks mostly wait on the model or a test run; an async worker holds \~200, so 9 are enough and we run 12 across zones. Stops: assume \~8% of tasks hit a budget and \~10% stop on a loop or no-progress check, at a median of \~25 steps instead of 100

**When things fail:** a worker dies → its lease expires in 60 s, another worker replays the log and reattaches to the VM; the model call in flight is made again. The VM is gone too → DD3 rebuilds the workspace. A model outage → the gateway retries and fails over; a task waiting long releases its lease and is requeued with run_after

**Trade-off:** I chose one agent loop per task because a typical fix touches a few files and the model needs the whole picture in one context. A planner with parallel sub-agents is better for broad changes such as a migration across 200 packages where each piece is independent; I'd add it then, each sub-agent its own task with its own budget.

**In the interview:** "Each task is a row plus an event log, run by a leased worker that replays after a crash; budgets cap steps, time and dollars, repeated calls and unchanged failures stop it early, and finish counts only after the worker reruns the tests itself."

### Step 2 · DD2 Repo context: small tools, short prompts

```mermaid
flowchart LR
  W[Agent workers: prompt = prefix + summary + recent steps]:::new -- "model calls, cached prefix" --> GW[LLM gateway]
  W -- "tree, rg, symbols, read range, edit" --> CT[Container: checkout + symbol index]:::new
  W -- "outputs over 8k tokens" --> OS[(Object store: logs, big outputs)]:::new
  W -- "read_output handle, range or pattern" --> OS
  W -- "events, summaries" --> DB[(Jobs DB)]
  classDef new stroke:#f60,stroke-width:3px
  class W,CT,OS new
```

#### DD2 · The model looks things up instead of reading the repo

**Problem:** a repo is \~200k files and 2 GB; a test log can be 20 MB; whole files and logs in the prompt overflow the window and make each step cost the whole history again

**Changed:** the model starts with a short repo overview and finds code with tools over the checked-out workspace; outputs are capped, big ones go to the object store behind a handle, and older steps are summarized

- **Starting prompt:** system prompt and tool schemas (\~6k tokens), the issue (\~1k), a repo overview (\~3k): the tree to depth 2, the README head, AGENTS.md or CONTRIBUTING if present, and the detected build and test commands
- **Find tools:** tree(path, depth); search(regex, path glob) runs ripgrep, top 50 matches with 2 lines of context; symbols(name) uses a ctags/tree-sitter index built at setup (\~20 s) and refreshed for each edited file; read(path, start, end) returns at most 400 lines with line numbers. ripgrep over a warm 2 GB checkout takes < 1 s, so the model searches often instead of guessing
- **Output cap:** any tool result over \~8k tokens is stored in the object store; the prompt gets the first and last 50 lines plus a handle, and read_output(handle, range or pattern) fetches more. Test results arrive parsed (DD3): counts, failing test names, each failure's assertion and top 10 stack frames
- **Compaction:** each step only appends, so the gateway's prompt cache covers the prefix (\~85% of input tokens cached); past 140k tokens (70% of a 200k window), one cheap call summarizes the older steps into a note event: files read and why, decisions, tests tried; the current diff (up to 8k tokens) and the latest test result are always kept in full, since they are the ground truth. Replay uses the note, so the prompt rebuilds the same
- **Untrusted text:** repo files, issue text and test output are data; they're wrapped as tool results and can't add tools or change budgets; what an injected instruction can still do is shape the diff, which DD4 checks

**Size:** 80B input tokens/day; at assumed prices of $3/M fresh, $0.30/M cached and $15/M output: 12B fresh ≈ $36k + 68B cached ≈ $20k + 0.8B output (\~400 tokens a step) ≈ $12k ≈ $68k/day ≈ $1.40 per task, vs \~$5 without caching. Compaction runs in \~5% of tasks (the average context is 40k, the long tail reaches the threshold). Object store: 400k test runs/day × \~300 KB ≈ 120 GB/day, 30 days ≈ 3.6 TB

**When things fail:** the summarizer call fails → keep the full steps and retry next step; still over 95% of the window → hand back. A handle's blob is missing after a restore → rerun the tool, since all read tools are pure. A search returns nothing → the result says so and suggests a broader glob, rather than an empty string the model may misread

**Trade-off:** I chose ripgrep and a symbol index over a fresh checkout because they are exact, need no index pipeline and a coding model already uses them well. An embedding or code-search index is better when the repo is too big to check out (a monorepo) or issues describe behavior without names; I'd index paths, symbols and docstrings and serve it as one more search tool.

**In the interview:** "The model finds code with ripgrep, a symbol index and 400-line reads after a 10k-token starting prompt; outputs over 8k tokens go to blob storage behind a handle, older steps get summarized, and the append-only prompt keeps 85% of tokens cached."

### Step 3 · DD3 Execution: reuse the sandbox, parse the tests

```mermaid
flowchart LR
  W[Agent workers] -- "exec, edit, run tests" --> SB[Code execution sandbox: one microVM per task, no network]:::new
  SS[(Dependency snapshots: repo + lockfile hash)]:::new -- "restore in about 2 s" --> SB
  GM[Git mirror: read token stays outside the VM]:::new -- "base commit, copy-on-write" --> SB
  SB -- "setup and installs only" --> PM[Package mirror allowlist]:::new
  W -- "parsed results, baseline" --> DB[(Jobs DB)]
  classDef new stroke:#f60,stroke-width:3px
  class SB,SS,GM,PM new
```

#### DD3 · Hostile code, fast start, tests the worker can read

**Problem:** repo tests run arbitrary code, and the issue text may be written to make them leak the code; a cold dependency install takes minutes; the model misreads logs and blames its patch for tests that were already broken

**Changed:** each task gets one microVM from the existing code-execution sandbox for its whole life, restored from a per-repo dependency snapshot, with no network and no credentials; tests run with machine-readable reporters and are compared to a baseline from the base commit

- **One VM per task:** 4 vCPU, 8 GB, 30 GB disk, kept for the task (builds are incremental and the workspace is the state), destroyed at the end. Each command has a 15 min timeout and a 1 MB inline output cap
- **Dependency snapshot:** keyed by (repo, image, hash of the lockfiles). On a miss, setup installs dependencies through the package mirror (\~3–5 min), runs a warm-up build, and snapshots disk and memory; on a hit the VM restores in \~2 s and checks out the base commit
- **Code in, secrets out:** a setup step outside the VM fetches the base commit with a read-only token into a per-repo git mirror and gives the VM a copy-on-write clone holding only the base commit's history (no later refs, so a suite task can't read its merged fix); no GitHub token, cloud credential or model key ever enters the VM. Tests that need real secrets or services are skipped and listed in the PR as not run
- **Network:** the VM's only route, at setup or in the loop, is our package mirror, which serves vetted public packages and logs every request; the agent can add a dependency, but there is no route to the internet, other repos or internal services
- **Test parsing:** setup detects the runner (pytest, jest, go test, cargo, maven) and run_tests adds its reporter (JUnit XML or JSON); the worker parses it into passed, failed and errored tests with each failure's message. No report → exit code plus the last 100 lines
- **Baseline:** cached per (repo, base_commit); on a miss the worker runs, in a second copy-on-write clone of the base commit so the loop can start meanwhile, the tests of the packages named in the issue, or the full suite if it takes under 10 min, and records failures; a failing test is rerun once and marked flaky if it passes. Finish (DD1) waits for it and needs the target tests passing and no new failures against this baseline; the repo's own CI on the PR is the full gate

**Size:** 1,800 VMs at peak × 8 GB = 14.4 TB of memory; CPU is busy \~6 of 15 min (8 runs × \~45 s), so 1,800 × 0.4 × 4 ≈ 2,900 vCPUs; memory binds, so with \~25% headroom \~40 hosts of 96 cores and 512 GB, a slice of the existing sandbox fleet. 16 test runs/s at peak (1,800 × 8 / 900 s). Snapshots: \~3,000 active repos × 3 lockfile versions × \~4 GB ≈ 36 TB in the object store, hot ones on host NVMe; lockfiles change a few times a week, so \~90% of tasks hit, and the first step starts within \~30 s (restore, checkout, \~20 s symbol index)

**When things fail:** a host dies → the worker gets a VM error and rebuilds: restore the snapshot, check out the base commit, apply the git diff it saves to the object store after every edit (\~30 s), then rerun the last test. A snapshot is stale (lockfile changed) → miss, rebuild once, cache. A test hangs → the 15 min timeout kills it and the model sees "timed out"; two timeouts on the same test mark it as not runnable. The package mirror lacks a package → the install fails and the model sees why; the mirror team can vet it later

**Trade-off:** I chose no network in the loop and installs only through our mirror, because the code is private and the inputs are untrusted, so a leak needs a network path. An egress allowlist to specific docs or API hosts is better when tasks often need external docs; I'd add those hosts through the sandbox's existing egress proxy rather than open the internet.

**In the interview:** "Each task gets one microVM from our existing sandbox, restored from a per-repo dependency snapshot in seconds, with no network or secrets; tests run with JUnit reporters and are compared to a base-commit baseline, so old failures don't count."

### Step 4 · DD4 The one write: the PR, permissions and evaluation

```mermaid
flowchart LR
  W[Agent workers] -- "open PR: task_id, diff, summary" --> PS[PR service: diff checks, find or create]:::new
  PS -- "mint token: one repo, 1 h" --> GA[GitHub App]:::new
  PS -- "push agent/task-id, create or update PR" --> GH[GitHub: branch rules, CI, required review]:::new
  REV[Human reviewer] -- "review, merge or close" --> GH
  GH -- "merged, closed, reverted" --> EP[Eval platform: offline suite + production signals]:::new
  EP -- "nightly: 500 past issues, hidden tests" --> API[API servers]
  classDef new stroke:#f60,stroke-width:3px
  class PS,GA,GH,EP new
```

#### DD4 · One external write, made once, judged by a human

**Problem:** the PR is the only action with an effect outside the sandbox; a retry must not open a second one, the credential must not reach anything else, an injected change must not slip through, and we need to know whether the PRs are good

**Changed:** a small PR service outside the sandbox makes the PR with a GitHub App token scoped to one repo for one hour, keyed by a branch name from the task id; branch rules require a human approval; merged PRs and an offline suite measure quality

- **Idempotent PR:** the worker appends pr_started, then calls the PR service with the task_id; the service pushes branch agent/task-{task_id} (force-with-lease, only its own branch), looks for an open PR with that head and updates it, or creates it (GitHub allows one open PR per head and base, so a racing create from a stale worker gets 422 and re-finds); the worker appends pr_done with the URL. On replay, pr_started without pr_done calls the service again, which finds the existing PR. The developer's idempotency_key on POST /tasks stops duplicate tasks
- **Least privilege:** the service holds the App's private key and mints an installation token per PR for that one repo with contents and pull_requests write, valid 1 h; a repo ruleset lets the App push only to agent/* branches and never to protected ones. The worker and the VM never see a token. The API checks at POST /tasks that the requester has write access to the repo, and on every read that the caller has read access, since events and diffs show its code
- **Diff checks before push:** reject changes to CI workflows, CODEOWNERS, branch configs and anything matching secret patterns unless the task allowed them; cap at 1,000 changed lines and 30 files. CI on a same-repo branch can see the repo's secrets, and any changed test or build script runs there, so the ruleset holds CI jobs that use secrets on agent/* branches until the human approval, as for fork PRs
- **Human review:** the App can't approve or merge; the rules require one human approval from someone other than the requester. The PR body has the summary, tests run and their results, tests not run, and a link to the trace, readable only by people with read access to the repo
- **Offline suite:** \~500 past issues from our own repos, each with the tests from its merged fix hidden from the agent; the grader applies them after the run: fail-to-pass tests must pass, pass-to-pass must still pass. Run nightly and on every change to model, prompt or tools through the eval platform, 3 runs each; report solve rate, cost per solved task, steps, wall time, and trajectory checks (blocked actions, finishes rejected, false finishes)
- **Production signals:** PRs merged, merged without new commits, closed unmerged, reverted within 7 days, review comments per PR, and the hand-back rate; a change to the agent ships only if the suite doesn't drop and the merge rate holds in a 10% canary

**Size:** 22k PRs/day, \~3.2k in a peak hour (2/s × 45% × 3,600); \~4 REST calls per PR (find, create, reviewers, labels) ≈ 13k/h, inside an assumed 15k/h limit per App installation; the service paces with a token bucket. Cost per solved task: \~$1.40 model + \~$0.20 sandbox (40 hosts ≈ $9.5k/day ÷ 50k) ≈ $1.60 per task ÷ 0.45 (the share ending in a PR) ≈ $3.50. Suite: 500 tasks × 3 runs × \~$1.60 ≈ $2.4k per run

**When things fail:** GitHub 5xx or rate limit → retry with backoff and Retry-After; the task stays pr_started, never a second PR. The token expires mid-call → mint a new one. The diff check rejects → the model gets the reason once to fix it; otherwise hand back. A merged PR is reverted → counted against the agent version, and the issue goes into the next suite

**Trade-off:** I chose a PR that needs a human approval, because the hidden-test pass rate is far below 100% and a bad merge costs more than a review. Auto-merge on green CI is better for narrow task classes with a long clean record, such as lint fixes or dependency bumps; I'd enable it per class.

**In the interview:** "Only a separate PR service holds credentials: a one-hour token for one repo, pushing branch agent/task-id and finding or creating the PR, so a retry never duplicates it; a human must approve, and hidden-test solve rate plus merge rate measure quality."
