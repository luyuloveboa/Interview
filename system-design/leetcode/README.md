# LeetCode (online judge) · system design, step by step

**Company tags:** `Microsoft` `Salesforce` `Whatnot`

PDF: [leetcode.pdf](leetcode.pdf)

> Part 2 · Design: a submission is a row in Postgres that judge workers claim with SKIP LOCKED and run in a fresh microVM, comparing output outside the VM; contests are on a calendar, so judge capacity is added before the start, contest jobs go first and each user has one job in flight; scores are kept per user in Postgres, and each API instance re-reads them sorted every 2 s and serves the live leaderboard from memory

Isolating hostile code (Firecracker microVMs from a warm pool, no network, hard limits) works as in [Code Execution Sandbox](../code-execution-sandbox/README.md). This design focuses on what differs: each submission is a short, one-shot job with no session; it runs against hidden tests whose answers it must never see; and a contest makes 100k people press Submit in the same hour and watch one ranking.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to list problems (filter by difficulty and tag) and open a problem: statement, examples, starter code per language
2. Users should be able to submit a solution in one of several languages and get the result in a few seconds: tests passed, the first failing test, runtime and memory
3. Users should be able to take part in a timed contest (90 minutes, up to 100k users) and have their submissions scored
4. Users should see a live contest leaderboard: the top ranks and their own rank, under \~10 s behind

Below the line: "Run" with custom input (the same path with a few tests), problem authoring, discussions and editorials, contest ratings, plagiarism checks

### Non-functional requirements

- **Safe:** all submitted code is hostile; it must not reach the network, other submissions, the hidden answers or our hosts
- **Fast:** a result in < 5 s at p95 outside contests; during a contest, < 10 s, and time in the queue never counts against a submission
- **Correct and fair:** a submission accepted with a 202 is never lost and is scored exactly once; scoring uses the time the API received it, not when it was judged
- **Availability over consistency:** problem pages and the leaderboard may be a few seconds stale; submitting must keep working
- **Scale (assumed):** \~4k problems; 3M judge jobs/day (runs + submits) → \~35/s average, \~150/s peak; a contest of 100k users, each running or submitting about once per 100 s at the busiest → 1k jobs/s, \~7× the normal peak; a job takes \~2 vCPU-seconds (VM start, compile, \~100 tests)

### API

**Core**

- GET /problems?difficulty=&tag=&cursor= → id, title, difficulty · GET /problems/{slug} → statement, examples, starter code per language, limits (both show only problems past visible_at)
- POST /submissions {problem_id, language, code, kind (run / submit), contest_id?} + Idempotency-Key → 202 {submission_id} (404 if the problem isn't past visible_at, 429 if the user already has one in flight, DD2)
- GET /submissions/{id} → status, verdict, tests passed / total, first failing case, runtime, memory (polled every 1 s until done)
- POST /contests/{id}/register → inserts the user's contest_entry (points 0); a contest submit needs it, and must arrive between start_at and end_at (403 otherwise) · GET /contests/{id}/problems → problems (403 before start) · GET /contests/{id}/leaderboard?page= → top rows, my rank (polled every 5 s)

**Below the line**

- Submission history · custom-input runs

Auth: session cookie or OAuth token; every submission belongs to one user

### Entities

**Core**

- **problem** (Postgres): problem_id, slug, title, difficulty, tags, statement, starter code per language, time and memory limits, test_version, visible_at (publish time; the contest's start_at for a contest problem)
- **test bundle** (S3): tests/{problem_id}/{test_version}: inputs and expected outputs in one standard format, checker type (exact, float tolerance, any order)
- **submission** (Postgres): submission_id PK, user_id, problem_id, language, code, kind (submit / run: "Run" uses the example tests and never scores), contest_id, submitted_at (set by the API), status (queued / running / done), verdict (accepted / wrong answer / time limit / memory limit / runtime error / compile error / system error), tests_passed, tests_total, first failing input / expected / actual, runtime_ms, memory_kb, idempotency_key (unique per user)
- **contest** (Postgres): contest_id, start_at, end_at, problems with points, final standings (set once its queue is empty, DD3)

**Used by the deep dives**

- **job fields on submission** (DD1, DD2): priority, attempt, lease_until, rejudge
- **contest_entry** (DD3, Postgres): (contest_id, user_id) PK, created by register, points, finish_secs, updated_at; index (contest_id, points DESC, finish_secs); per problem: first AC time and wrong tries before it
- **leaderboard snapshot** (DD3, API memory): per contest, rows sorted by points then finish_secs, and user_id → rank

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · browse:** Web app → API service → Postgres for the problem list and a problem page

**Core 2 · submit:** the API saves the submission, pulls the tests from S3, runs the code in a Docker container on its own host, compares the output, saves the verdict and returns it on the same request

**Core 3 · contest:** the same submit path with contest_id; the contest page lists the contest's problems after start_at

**Core 4 · leaderboard:** each request runs one SQL query that groups the contest's submissions by user, counts solved problems and sorts

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. Hostile code runs next to the API with a shared kernel; one infinite loop holds a request thread, and a crash loses the submission
2. A contest needs \~7× the normal judge capacity within minutes of its start; the queue grows and results take minutes
3. 100k users polling a GROUP BY over every contest submission, and verdicts finishing out of order, give a slow and sometimes wrong ranking

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Judging: a queue in Postgres, a fresh microVM per submission

![Step 1 · DD1 Judging: a queue in Postgres, a fresh microVM per submission](diagrams/step-1.png)

#### DD1 · Run hostile code safely, and never lose a submission

**Problem:** code must run away from the API, against hidden tests it can't read; a host can die mid-run; the client needs the result in a few seconds

**Changed:** the API only inserts a queued row and returns 202; Judge workers claim rows from the submissions table and run each in a fresh microVM; the client polls

- **Submit:** INSERT the submission (status queued, submitted_at = now()) ON CONFLICT (user_id, idempotency_key) DO NOTHING; a conflict returns the existing id, so a retried submit is one submission
- **Claim:** UPDATE … SET status = running, attempt = attempt + 1, lease_until = now() + 60 s WHERE id IN (SELECT id WHERE status = queued ORDER BY priority, submitted_at LIMIT 10 FOR UPDATE SKIP LOCKED), using a partial index on queued rows, so workers never take the same row
- **Run:** the worker takes a VM for the language from its host's warm pool (as in the sandbox design): no network, read-only root, 1 vCPU, the problem's memory limit. Only the test inputs are mounted. It compiles once (a compile error ends the job), then a per-language harness reads each input, calls the user's function and prints the result. Each test has a CPU limit, the whole job a 10 s wall limit and 64 KB of output; the VM is destroyed after the job
- **Judge outside the VM:** expected outputs never enter the VM, so code can't read them; the worker compares (exact, float tolerance or any order), stops at the first failing test like LeetCode, and records tests passed, the failing case and the summed runtime. A time limit within 10% of the limit is re-run once on another host, so a noisy neighbor can't fail a correct answer
- **Verdict:** UPDATE … SET status = done, verdict … WHERE id = s AND status = running AND attempt = a; 0 rows means the lease expired and another worker owns it, so this result is dropped. Judging is deterministic, so a re-run gives the same verdict
- **Result:** the client polls GET /submissions/{id} every 1 s, every 3 s once queued > 10 s (a read by primary key, on a replica); a result comes in \~2–5 s, so polling is stateless and enough

**Size:** peak 150 jobs/s × \~2 vCPU-s = 300 vCPUs, \~5 hosts of 64 vCPUs (\~8 with headroom). Postgres: insert + claim + verdict = 3 writes per job → \~450 writes/s; \~3 polls per job → \~450 reads/s. Rows: 3M/day × \~2 KB ≈ 6 GB/day, moved to S3 after 90 days, so \~540 GB in one plain table (no monthly partitions: a Postgres unique index can't span them, and DD1 and DD2 need two). Test bundles: 4k × \~5 MB ≈ 20 GB, cached on each host's disk, fetched from S3 on first use (a contest's are preloaded, DD2). Latency: claim \~0.1 s + VM from pool \~0.05 s + \~2 s run + ≤ 1 s poll ≈ 3 s

**When things fail:** a worker host dies → its leases expire after 60 s; a sweeper (one worker holding an advisory lock, every 10 s) sets them back to queued; after 3 attempts the verdict is system error, shown as "please resubmit" and not counted. Infinite loops and fork bombs hit the CPU, wall and memory limits, and the VM is killed. The Postgres primary fails → its sync standby takes over in \~30 s; submits get 503 and the client retries with the same Idempotency-Key

**Trade-off:** I chose the submissions table as the queue because 150 jobs/s (1k in a contest) is an easy load for Postgres, and status, lease and verdict live in one row, so nothing is written twice. SQS or Kafka is better past \~10k jobs/s or with many kinds of consumers; I'd switch if claim latency grew under load.

**In the interview:** "The API never runs code. It inserts the submission as a queued row, keyed by the user's Idempotency-Key so a retry is one submission, and returns 202. Judge workers claim rows with SKIP LOCKED and a 60-second lease. Each job runs in a fresh microVM from a warm pool, as in the sandbox design: no network, a memory limit, a CPU limit per test and a 10-second wall limit. Only the inputs go into the VM; the worker compares outputs outside, so code can't read the answers. It stops at the first failing test. The verdict write checks the attempt number, so a worker whose lease expired can't overwrite a newer run. A dead host's jobs are re-queued after the lease; after three tries the result is 'system error, resubmit' and doesn't count. The client polls every second, since results come in a few seconds. The queue is Postgres because status, lease and verdict share one row; I'd move to SQS past about 10k jobs a second. Here I'd do the math: 150 jobs a second at about 2 vCPU-seconds each is 300 vCPUs, about 5 hosts."

### Step 2 · DD2 Contest start: scale before the start, contest jobs first

![Step 2 · DD2 Contest start: scale before the start, contest jobs first](diagrams/step-2.png)

#### DD2 · 100k users submit in the same hour

**Problem:** a contest of 100k users makes \~1k jobs/s, \~7× the normal peak, within minutes of the start; new hosts take minutes to boot; 100k people also load the problems in the same few seconds

**Changed:** a contest loop in the API scales the judge fleet before the start; contest jobs are claimed first; each user has one job in flight; statements and test bundles are loaded before the start

- **Scale before the start:** contests are on a calendar, so at T − 15 min the loop sets the worker group's desired size: registered users (contest_entry rows) ÷ 100 s × 2 vCPU-s × 1.3 headroom; warm pools per language follow the last contest's language mix. The group shrinks 15 min after the end. The autoscaler also adds hosts when the oldest queued job is older than 5 s, for an unscheduled spike
- **Contest jobs first:** priority 0 for contest jobs, 1 for practice; claims order by (priority, submitted_at), so practice waits ("pending") before a contest does
- **One job in flight per user:** a partial unique index on user_id WHERE status IN (queued, running) AND NOT rejudge makes a second insert fail at once → 429 "wait for your previous submission", with no race. The API looks up the Idempotency-Key first, so a retried submit still gets its id, not a 429. Rejudge rows have rejudge = true, so they are left out of this index. This caps the contest backlog at 100k jobs and stops scripts from flooding the queue
- **Fair under backlog:** penalty uses submitted_at, set by the API, so queue time adds no penalty; the price of one job in flight is that the next submit waits for this verdict, a few seconds in a pre-scaled fleet. Submissions received before end_at are judged and counted after the end; final standings come out when the contest's queue is empty
- **Problems at the start:** each API instance loads the contest's statements at T − 1 min and returns them only when now ≥ start_at (403 before), so there is no database read at the spike; workers fetch the contest's test bundles from S3 at T − 10 min
- **Rejudge:** a wrong test found mid-contest → fix the bundle (new test_version), re-queue that problem's submits at priority 0 with rejudge = true; scores recompute through DD3

**Size:** 100k users × 1 job / 100 s = 1k jobs/s × 2 vCPU-s = 2k vCPUs × 1.3 ≈ 2.6k vCPUs ≈ 41 hosts, for about 2 hours, against \~5–8 normally. Reactive scaling alone: 300 vCPUs serve 150 jobs/s, so the backlog grows \~850/s and reaches the 100k cap in \~2 min, while hosts take \~3 min; at 150/s alone, draining 100k takes \~11 min, so results lag by minutes until new hosts catch up. Postgres: 3k job writes/s, fine for one primary; result polls \~3k/s steady (1k jobs/s × \~3 s in flight), but up to 100k users in flight during a backlog, so the app slows to every 3 s after 10 s queued → \~33k/s primary-key reads, spread over the replicas. Problem pages: 100k loads in \~10 s = 10k/s, \~1k/s per API instance (10 instances) from memory

**When things fail:** some hosts fail to launch → queue-age scaling adds more, contest jobs still go first, practice waits; queue time still adds no penalty because scoring uses submitted_at, though each user's next submit waits for the verdict. An API instance with a wrong clock → start_at, end_at and submitted_at use the database clock, read once a minute

**Trade-off:** I chose scheduled scaling plus priority because contests are known ahead and a 2-hour burst of 41 hosts is cheap next to idle capacity all week. Reactive autoscaling is better for unscheduled spikes; a standing pool is better once contests overlap or run daily, and I'd switch when the fleet is up more than half the week.

**In the interview:** "Contests are scheduled, so I don't wait for autoscaling. Fifteen minutes before the start, a loop in the API sets the judge fleet's size from the number of registered users. Autoscaling on queue age stays on for surprises. Contest jobs have priority over practice, so practice users see 'pending' first. Each user can have only one job in flight, enforced by a partial unique index, so a second submit gets a 429 with no race, and the backlog can never pass 100k jobs. Ranking uses the time the API received a submission, so queue time never counts against it; submissions sent before the end still count. Statements are cached in each API instance a minute before the start and served only after start_at. I'd keep a standing pool if contests ran most days. Here I'd do the math: 100k users, one job per 100 seconds, is 1k jobs a second at 2 vCPU-seconds, so 2k vCPUs, about 41 hosts with headroom; scaling only reactively, the backlog hits the 100k cap in about 2 minutes, before new hosts boot in about 3, so results lag by minutes."

### Step 3 · DD3 Live leaderboard: scores in Postgres, a sorted snapshot in API memory

![Step 3 · DD3 Live leaderboard: scores in Postgres, a sorted snapshot in API memory](diagrams/step-3.png)

#### DD3 · Rank 100k users within seconds, and get it right

**Problem:** 100k users poll the ranking every 5 s; a rejudge can change an old verdict and lower a score, and a re-run after a lease expiry or a retry can write the same verdict twice

**Changed:** the judge worker updates the user's contest_entry in the same transaction as the verdict; every 2 s each API instance reads the contest's entries sorted from a replica and answers ranks from memory

- **Rules (LeetCode style):** points for solved problems; ties broken by finish time = last accepted submitted_at − start_at + 5 min × wrong tries before the accept on solved problems; compile errors and tries on unsolved problems cost nothing
- **Truth in Postgres:** with a contest submit's verdict (kind = submit; runs never touch it), the worker locks the user's contest_entry row, recomputes that problem from the user's submits for it with start_at ≤ submitted_at < end_at (first accept by submitted_at, wrong tries before it, a handful of rows) then sums points and sets finish_secs = latest first accept − start_at + 5 min × wrong tries on solved problems. Recomputing, not adding, makes rejudges, re-runs and repeated writes come out right
- **Snapshot:** every 2 s each API instance runs SELECT user_id, points, finish_secs FROM contest_entry WHERE contest_id = c ORDER BY points DESC, finish_secs ASC on a replica (an index scan, \~2 MB) and builds a sorted array plus a user_id → rank map; a row equal to the one before it gets the same rank, so ties share a rank
- **Reads:** the top page is a slice of the array; my rank is one map lookup, both from memory. The leaderboard is at most \~8 s behind (5 s poll + 2 s snapshot + replica lag under 1 s)
- **End:** at end_at the board says "judging"; once the contest's queue is empty, final standings are one ORDER BY points DESC, finish_secs ASC over contest_entry, stored with the contest

**Size:** \~1/3 of contest jobs are submits → \~330 score transactions/s, each locking only its own user's row; snapshots: 10 API instances ÷ 2 s = 5 sorted reads/s of 100k rows × \~100 ms ≈ half a replica core, \~10 MB/s; reads: 100k users ÷ 5 s = 20k polls/s, \~2k/s per instance from memory; memory \~10 MB per contest per instance

**When things fail:** the worker dies before commit → the verdict and score roll back together and the lease re-runs the job. A replica is down or lagging → the read goes to another replica; if all fail, each instance keeps serving its last snapshot with its time shown while submissions keep being judged. An API instance restarts → it has a snapshot within 2 s

**Trade-off:** I chose an in-memory snapshot of contest_entry in each API instance over a Redis sorted set because a sorted read of 100k rows every 2 s is light for a replica, Postgres stays the only copy of scores, and there is no second write to keep in step. A Redis sorted set is better past \~1M users or for sub-second updates; I'd add it then.

**In the interview:** "The score lives in Postgres. When a contest submit gets its verdict, the worker locks that user's contest_entry row in the same transaction and recomputes the problem from the user's own submits inside the contest window: the first accept by received time, and the wrong tries before it. Recomputing, not adding, handles rejudges and repeated writes. Every 2 seconds each API instance reads the contest's entries from a replica, sorted by points, then finish time, and keeps a sorted array and a user-to-rank map in memory. The top page is a slice, my rank is one lookup, and equal rows share a rank. If the replica read fails, the instance keeps serving its last snapshot. The board is at most about 8 seconds behind. I chose the snapshot over a Redis sorted set because 100k rows is small and Postgres stays the only copy; I'd add Redis past about a million users. Here I'd do the math: 100k users polling every 5 seconds is 20k reads a second from memory; 10 instances re-reading every 2 seconds is 5 sorted scans a second of 100k rows, about half a replica core."
