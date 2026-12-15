# Incident Investigation Agent · system design, step by step

**Company tags:** `Google`

PDF: [incident-investigation-agent.pdf](incident-investigation-agent.pdf)

> Part 2 · Design: each incident gets one investigation, keyed by incident id in a SQL jobs DB; a fixed code first pass checks recent deploys and config changes, error change points, dependency health, similar past incidents and the runbook, and posts cited findings in \~2 min; only sev2+ incidents, or on request, go on to a budgeted agent loop that tests hypotheses with read-only, time-bounded, size-capped tools under the owning team's scopes; memory is an index of closed incidents with human-confirmed root causes; mitigations are proposals that a human approves and the existing deploy tool runs; changes ship only after a replay of past incidents

Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (general agent runs, tool gateway, approvals), [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (jobs DB as queue and step log, replay after a crash), [Agent Eval Harness](../agent-eval-harness/README.md) (trajectory replay and graders), [Security Triage Agent](../security-triage-agent/README.md) (the same alert-to-investigation shape for security alerts) and [Telemetry Ingestion](../../system-design/telemetry-ingestion/README.md) (where the metrics and logs come from). This design focuses on what differs: deciding how much of the investigation is plain workflow and how much is agent, reading huge observability data safely, learning from past incidents, and never touching prod without a human.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. When an incident opens (from alerts or a filed on-call ticket), the agent investigates it on its own: metrics, logs, recent deploys and config changes, dependency health, similar past incidents, runbooks
2. It posts a findings summary to the incident ticket and channel: ranked hypotheses, each claim with a link to the query that shows it, and updates it as it learns more
3. It may propose a mitigation (roll back a deploy, revert a config, turn off a flag); a human approves it, and only then does it run
4. Responders can ask it to dig deeper or rerun, and mark findings right or wrong

Below the line: alert rules and paging, the observability stores themselves, writing the postmortem, chat Q&A with the agent, auto-remediation without a human

### Non-functional requirements

- **Fast:** first findings in the ticket within 2 min of the incident opening (p95); a deep investigation ends within 15 min
- **Grounded:** every claim cites evidence that a responder can open in one click; with too little evidence it says "unknown" instead of guessing
- **Safe:** the agent only reads, with the owning team's scopes; nothing changes prod until a human with deploy rights approves it
- **No harm under load:** an outage that fires thousands of alerts must not start thousands of investigations or overload the metrics and log stores while engineers need them
- **Bounded cost:** fixed budgets per investigation; cheap for the many small incidents, deeper only where it pays
- **Scale (assumed):** 5k services; \~60k alerts/day (storms up to \~2k alerts in 5 min) grouped into \~3k incidents/day (\~2/min on average, \~10/min business-hours peak); 200 sev2+ per day. Every incident gets the first pass (\~8 queries, 1 LLM call, \~25k tokens); \~500/day go deep (the 200 sev2+ plus \~300 sev3 on request), \~30 tool calls and \~300k tokens each; total \~225M tokens/day

### API

- POST /investigations {incident_id, trigger: alert | ticket | manual} → investigation_id (called by the incident service's webhook; one per incident)
- GET /investigations/{id} → phase, hypotheses with evidence links, proposals
- POST /investigations/{id}:deepen, POST /investigations/{id}:rerun
- POST /investigations/{id}/feedback {hypothesis_id, label: right | wrong | helpful | not_helpful, note}
- POST /proposals/{id}:approve | :reject (the caller's identity is the approver)

### Entities

- **investigation** (jobs DB, SQL): investigation_id PK, incident_id + run_no unique, service_id, sev, phase (first_pass / deep / done), state, lease fields, budget used, ticket comment_id, linked_to (the incident that explains this one)
- **step** (jobs DB): (investigation_id, seq) → tool or LLM call, args hash, evidence_id; replayed after a crash
- **evidence**: evidence_id, investigation_id, tool, args, time range, summary (≤ 2k tokens), artifact uri (full result in the object store), deep link to the same query in the observability UI
- **hypothesis**: id, text, status (possible / likely / rejected), evidence_ids, rank
- **proposal**: proposal_id, action (rollback / config revert / flag off), target id, precondition (current version), state (proposed / approved / rejected / expired / done / failed), approver, expires_at
- **past incident** (jobs DB with a vector column): incident_id, service, alert, confirmed root cause, mitigation, embedding; **feedback**: run, hypothesis, label, user

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · investigate:** each alert webhook starts an LLM loop that may call any observability API with a shared admin account until the model stops

**Core 2 · findings:** the model writes a summary and the service posts it as a ticket comment

**Core 3 · mitigate:** the model can call the deploy API to roll back

**Core 4 · feedback:** none; a rerun starts from scratch

**Why start here:** it is the demo most teams build first; it meets every requirement on a quiet day, then we fix the problems one by one

**Problems:**

1. An outage fires 2k alerts and starts 2k runs; each run wanders with no budget, takes minutes before it says anything, and checks the obvious things (a deploy an hour ago) only by luck
2. Raw query results flood the context (one log query returns 50 MB), open time ranges hammer the stores during the outage, the admin account lets anyone see any team's data through the agent, and claims have no evidence
3. Every incident starts from zero: the agent doesn't know that this alert was caused by the same upstream quota last month, and responders' corrections are lost
4. The model can roll back prod on its own, a log line can carry instructions, and nobody knows if the findings are right

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 One investigation per incident, workflow first

![Step 1 · DD1 One investigation per incident, workflow first](diagrams/step-1.png)

#### DD1 · The obvious checks in 2 minutes, the agent only where judgment pays

**Problem:** alerts come in storms, most incidents are explained by the same few checks, and a free-form loop is slow, costly and unpredictable for those checks

**Changed:** the incident service's existing grouping turns alerts into incidents; our API makes one investigation per incident and links incidents that one outage explains; a worker runs a fixed code first pass, and only sev2+ incidents, or ones a responder asks to deepen, enter a budgeted agent loop

- **Dedupe:** the incident service groups alerts by (service, alert rule) within 30 min, so a flapping alert is one incident. Our insert has incident_id + run_no unique, so a retried webhook returns the existing investigation
- **Storm linking:** when an incident opens, the API looks for an open investigation from the last 15 min on a service this one depends on within 2 hops (dependency graph from the service catalog); if found, it sets linked_to and posts "likely part of INC-123" with that investigation's link. Links point upstream only: if the new incident is itself upstream of open ones, they are re-linked to it, so the likely cause is never queued behind its symptoms. The claim query takes sev2+ first (linked or not), then unlinked, then linked incidents, at most 50 first passes at once
- **First pass (code, no tool choice by the model):** in parallel: deploys and config changes to the service and its direct dependencies in the last 2 h; error rate, latency and traffic from 2 h before the alert, with change-point detection; dependency SLO status; top new log patterns against the same window yesterday; similar past incidents and the alert's runbook (DD3). Then one LLM call ranks hypotheses from that evidence pack; findings are posted in \~1 min
- **Deep phase (agent):** the loop gets the evidence pack and the DD2 tools; each step must name the hypothesis it tests. A hypothesis can be "likely" only with ≥ 2 evidence items from different tools (e.g. a deploy at 14:02, an error change point at 14:04 and a new error signature from that version); otherwise "possible"
- **Budgets and stopping:** deep phase 40 tool calls, 15 LLM turns, 400k tokens, 15 min (a run averages \~30 calls in \~10 turns). A repeated call (same tool and args, times rounded to the minute) returns the earlier evidence id with "already run"; 3 steps in a row with no new evidence, or any budget hit, stops the loop and posts what it has, marked unconfirmed
- **One agent:** the checks are cheap reads and the hypotheses share evidence, so one agent with parallel tool calls is enough; separate sub-agents per hypothesis would repeat the same queries
- **Durable and posted once:** state lives in the jobs DB as a run row plus a step log, as in the Durable Answer Agent; a worker that takes over replays the log. Tool steps are reads, so redoing one is safe; posts are the only side effects. The ticket comment is created with the investigation id as its idempotency key and its id stored, then edited in place; the channel gets two messages, first pass and final, each keyed by investigation id + message kind, so a takeover never posts twice; each edit is sent only after its step commits under the current lease epoch, with the stored comment version as an If-Match precondition, so a stale worker's late edit fails instead of overwriting a newer one

**Size:** alerts 60k/day (storm peak \~7/s) are for the incident service; we see \~3k incidents/day. Running at once: business peak 10/min × 1.5 min ≈ 15 first passes plus \~60 deep runs/hour × 10 min ≈ 10 deep runs; storms are capped at 50 first passes. An async worker holds 50 runs, so 2 are enough; we run 3 across zones. Tokens: 3k × 25k = 75M plus 500 × 300k = 150M ≈ 225M/day. Jobs DB: \~10 steps per first pass and \~40 per deep run ≈ 50k rows/day, nothing for a SQL primary

**When things fail:** a worker dies → its 30 s lease expires and another replays the steps; the comment is edited, not posted twice. The LLM gateway is down → the first pass is code, so it still posts the evidence pack (deploys, change points, dependency status) without ranked hypotheses. A store is down during the outage → that check returns "unavailable" as evidence and the findings say so

**Trade-off:** I chose a code first pass with the agent only for the deep phase, because the same 8 checks explain most incidents and code does them in a minute with no model choices to go wrong. Starting with a free-form agent is better for vague tickets with no alert or service to anchor the checks; there I'd add one triage step that picks the service, then run the same first pass.

**In the interview:** "I give each incident one investigation and run the obvious checks as code before any agent. Incident_id plus run_no is unique, so a retried webhook gets the same investigation, and a new incident within 2 hops of an open one is linked to it. The first pass checks deploys, config changes, error change points, dependency health and past incidents, then one LLM call ranks hypotheses. Only sev2+ or a responder's request enters the agent loop, capped at 40 tool calls and 15 minutes. I chose code first because the same 8 checks explain most incidents; a free-form agent fits vague tickets with no service to anchor on. If a worker dies, its lease expires and another replays the step log and edits the same comment. Here I'd do the math: 3k incidents at 25k tokens plus 500 deep runs at 300k is about 225M tokens a day, and peak is about 25 runs at once, so 2 workers suffice."

### Step 2 · DD2 Read-only tools over observability data

![Step 2 · DD2 Read-only tools over observability data](diagrams/step-2.png)

#### DD2 · Small, cited answers from huge data

**Problem:** observability data is huge, the stores are under stress exactly when incidents happen, teams' data has different access rules, and a summary without evidence is useless to an on-call engineer at 3 am

**Changed:** the agent calls \~10 read-only tools through a library in the worker; the library validates each call, bounds it in time and cost, summarizes the result to at most 2k tokens (\~1k on average), keeps the full result in the object store behind a handle, and records an evidence row with a deep link

- **Tools:** metrics_query, log_patterns, log_search, trace_exemplars, deploys, config_changes, dependencies, similar_incidents, runbook, read_artifact(handle, filter, page). No tool writes anything
- **Malformed calls:** arguments are checked against each tool's JSON schema; a bad call goes back to the model with the validation error once, a second bad call of the same tool counts as a failed step. Timeouts and 5xx are retried twice with backoff; a 403 is not retried and becomes evidence ("no access to X")
- **Time bounds:** every query needs start and end; the library clamps them to 6 h around the incident start (24 h for deploys and config), plus the same window a day earlier for baselines, and says so in the result
- **Size caps:** metrics come back as numbers computed in code (baseline vs now, change points, top 5 series by change), never raw points; logs as the top 20 patterns with counts and 3 sample lines of ≤ 300 characters; anything else is cut at 2k tokens. The model reads more with read_artifact, one filtered page at a time, so big outputs stay out of the context; once the context passes \~40k tokens, the oldest results shrink to their one-line summary and evidence id
- **Protect the stores:** per-store limits of 20 concurrent agent queries, log scans capped at 30 s and 1 TB, and the stores' low-priority query class, so humans' dashboards win during an outage
- **Permissions:** the worker's own identity reads only company-wide data (deploys, config history, the service catalog, SLO metrics); for an alert-triggered run, the library exchanges it for a 20-min token with the owning team's read scopes; for a run a person starts, it gets an on-behalf-of token that is the intersection with that person's own access. The stores enforce their usual ACLs; posts carry claims, templated samples and deep links that open with the viewer's own access, and the API serves raw artifacts only to callers with the owning team's read access, so nobody sees raw data they couldn't query themselves; another team's logs stay closed, and the finding says "suspect dependency X" with a link their on-call can open
- **Citations:** every result gets an evidence_id and a deep link to the same query and time range in the UI. Findings must cite evidence ids; a code check drops a bullet with no citation or with an id not in this run, and flags numbers that don't appear in the cited evidence summary

**Size:** queries: 3k × 8 = 24k first-pass plus 500 × 30 = 15k deep ≈ 40k/day, a small share of what engineers run; at most 20 at a time per store. Artifacts: \~500 KB per call × 40k ≈ 20 GB/day, kept 30 days (\~600 GB); sev2+ artifacts (200 × \~38 calls × 500 KB ≈ 4 GB/day) kept 1 year for eval replay (DD4), \~1.4 TB. Context per deep run: \~12k tokens of evidence pack, plus \~3k per LLM turn (3 results of \~1k), so \~12k growing to \~42k over 10 turns ≈ 270k input tokens, \~300k with outputs; the 400k budget stops longer runs

**When things fail:** a query times out → the tool returns a partial result marked partial, or "timed out", and the model may narrow the time range once. The identity service can't issue a token → the run waits up to 1 min, then posts the first pass from company-wide data only. A 50 MB log result → only the summary and handle reach the model

**Trade-off:** I chose a library in the worker that uses the stores' own ACLs, because one service calls these tools and the stores already enforce access. A shared tool gateway, or MCP servers per store, is better once several agents (security triage, support) use the same tools; then caps and scopes live in one place, as in the AI Agent Platform.

**In the interview:** "The agent gets about ten read-only tools as a library in the worker. Every query is clamped to 6 hours around the incident and returns numbers computed in code or the top 20 log patterns, at most 2k tokens, with the full result behind a handle the model can page through. Each result gets a deep link, and a code check drops findings without a valid citation. Alert runs get a 20-minute token with the owning team's read scopes, so the stores' own ACLs apply. Each store allows 20 concurrent agent queries at low priority, so humans' dashboards win during an outage. I chose a library over a shared gateway because only one service calls these tools; once other agents share them, I'd move to a gateway. Here I'd do the math: 3k incidents times 8 queries plus 500 deep runs times 30 is about 40k queries a day; at 500 KB each that's 20 GB of artifacts a day."

### Step 3 · DD3 Memory of past incidents and responder feedback

![Step 3 · DD3 Memory of past incidents and responder feedback](diagrams/step-3.png)

#### DD3 · Last month's root cause, today's first hypothesis

**Problem:** many incidents repeat (the same upstream quota, the same bad flag pattern), but the agent forgets everything, and responders know the answer but have nowhere to tell it

**Changed:** closed incidents with a human-confirmed root cause go into a past-incidents table with a vector column in the jobs DB; runbooks come from the alert's own link; responder feedback is stored and used for memory and for evaluation

- **Past incidents index:** when an incident closes, an indexer job writes title, service, alert rule, root cause, mitigation, top log signatures and postmortem link, with an embedding of the text; an edited postmortem re-indexes its row. Search filters to the service and its dependencies within 2 hops, then ranks by vector similarity of the alert text and new log patterns plus exact match on error signatures; top 5 go into the evidence pack
- **Memory is a lead, not evidence:** a past incident appears as "INC-881 had the same alert, root cause: upstream quota; check X"; the hypothesis it suggests still needs current evidence to become likely (DD1)
- **Runbooks:** the alert definition links its runbook; we read that page directly. Without a link, the enterprise search we already have finds runbook pages for the service. The agent maps runbook checks to its own tools; it never runs commands copied from a page
- **Feedback:** the findings comment has helpful / not helpful and, per hypothesis, right / wrong with an optional note; at close the incident service asks for the root cause. All of it lands in the feedback table with user and time
- **Only humans write memory:** the index takes the responder's root cause, never the agent's guess, so a wrong guess can't come back as "history". A responder's correction note ("alert Y on this service is almost always the cache cluster") becomes a service note shown in future runs for that service, at most 20 per service, expiring after 180 days unless confirmed again

**Size:** \~1k closed incidents/day have a root cause filled in, \~365k/year; 3 years ≈ 1.1M rows × (\~4 KB for a 1,024-dim embedding + \~2 KB text) ≈ 7 GB with an HNSW index, fine in the jobs DB. Searches: \~3.5k/day. Runbooks: 5k services × \~3 ≈ 15k pages, already in enterprise search. Feedback: \~40% of sev2+ runs get a label, \~80/day, which also grows the eval set (DD4)

**When things fail:** the vector search is slow → the first pass waits at most 5 s, then posts without similar incidents and adds them on the next edit. A wrong root cause was entered at close → a later correction overwrites it and the row is re-indexed; a service note can be deleted by its team

**Trade-off:** I chose retrieval over human-confirmed incidents in the SQL DB we already run, because 1M rows fit and every memory has a link a responder can check. Letting the agent write its own memories is better only after a review step; fine-tuning on incidents is better only if retrieval stops improving top-3 accuracy, and it can't cite its source.

**In the interview:** "Memory is an index of closed incidents with a human-confirmed root cause, in the jobs DB with a vector column. Search filters to the service and its dependencies within 2 hops, ranks by similarity plus exact error signatures, and puts the top 5 in the evidence pack. A past incident is a lead, not evidence: its hypothesis still needs current evidence to become likely. Runbooks come from the alert's link. Only humans write memory: the index takes the responder's root cause, never the agent's guess, so a wrong guess can't come back as history. I chose retrieval over agent-written memories or fine-tuning because every memory links to something a responder can check. If vector search is slow, the first pass waits 5 seconds and adds similar incidents on the next edit. Here I'd do the math: about 1k closed incidents a day is 1.1M rows over 3 years, about 7 GB with an HNSW index, fine in the jobs DB."

### Step 4 · DD4 Mitigations, untrusted content and evaluation

![Step 4 · DD4 Mitigations, untrusted content and evaluation](diagrams/step-4.png)

#### DD4 · It proposes, a human approves, the deploy tool acts

**Problem:** a wrong rollback during an outage makes things worse; logs and tickets contain text from anyone; and without measurement, a new prompt or model can quietly get worse

**Changed:** mitigations are proposals that the on-call approves and the existing deploy, config and flag tools run under the approver's identity; tool results are handled as data; every change ships only after a replay of past incidents with known root causes

- **Allowlisted proposals:** rollback a deploy, revert a config change, turn off a flag; each target must be an id that the deploys or config tool returned in this run, with a precondition (the service still runs that version) and a 30-min expiry
- **One-click approve:** the button calls our API, which checks the proposal is still open and the precondition holds, then calls the deploy tool with the approver's token and proposal_id as the idempotency key; the deploy tool checks the approver's deploy rights and runs its usual staged rollback, and a double click or retry runs once. The agent holds no write credentials, so nothing runs in prod without a person
- **Untrusted text:** log lines, ticket descriptions, alert annotations and commit messages can contain text from users or attackers. Tool results go into the prompt marked as data; log samples are templated (ids and numbers replaced) and cut at 300 characters; a classifier flags instruction-like text and lowers that evidence's weight
- **Limit the damage:** with no write tools, injected text can at most mislead a finding or a proposal that a human still reviews, and each claim shows its evidence; a proposal can't name a deploy that the deploy log didn't return; posted text keeps only our own tool deep links, with other URLs, images and @mentions stripped so findings can't leak data or page people; secrets and personal data are redacted before the model and before posting
- **Replay set:** \~1,000 past sev2+ incidents with confirmed root causes from DD3, refreshed monthly. Replays use the recorded tool results from the object store; a call the new version makes that wasn't recorded is re-queried live if still in retention (metrics 13 months), clamped to before the original first finding, else returns "unavailable"; memory search excludes the incident itself and anything created after it started, so the answer can't leak in
- **Graders:** top-3 hit rate (an LLM judge compares the hypotheses to the human root cause, calibrated on 200 human-judged pairs to ≥ 90% agreement), citation support (each claim against its cited evidence), false-confident rate (marked likely but wrong) and time to first useful finding (steps and minutes until the right hypothesis enters the top 3)
- **Gate and production signals:** a release may not drop top-3 by more than 2 points, raise false-confident at all, or raise cost per run by more than 20%. In production we track helpful rate, agreement between the top hypothesis and the root cause at close, time from open to the first finding marked helpful, and proposals approved, rejected and later reverted

**Size:** \~40% of sev2+ are caused by a change, so \~80 proposals/day. A full replay: 1,000 × \~300k tokens = 300M tokens, about 1.3 days of production use, run on each prompt or model change (\~weekly); a nightly 100-incident sample costs 30M

**When things fail:** the deploy tool rejects the rollback (a newer deploy, a frozen release) → the proposal is marked failed with the reason and the on-call acts by hand. The approver lacks deploy rights → the deploy tool refuses, and the ticket asks someone who has them. The judge drifts → the 200 human-judged pairs are rerun monthly, and a drop below 90% blocks the gate

**Trade-off:** I chose human-approved proposals, because a rollback in prod during an outage needs judgment about blast radius, and the approval costs a minute or two. Automatic action is better for narrow, tested cases like a canary that fails its own metrics; that rollback belongs in the deploy system, which already does it, not in the agent.

**In the interview:** "The agent holds no write credentials, so a mitigation is only a proposal: a rollback, config revert or flag off, targeting an id the deploy or config tool returned in this run, with a 30-minute expiry. The on-call's click makes our API recheck that the service still runs that version and call the existing deploy tool with the approver's token, keyed by proposal id, so a double click runs once. I chose human approval because a rollback during an outage needs judgment about blast radius; automatic rollback for a failing canary belongs in the deploy system. Log lines and tickets are untrusted: they enter the prompt marked as data. If the deploy tool rejects the rollback, the proposal is marked failed and the on-call acts by hand. Every release replays about 1,000 past sev2+ incidents and can't drop top-3 accuracy by more than 2 points. Here I'd do the math: a full replay is 1,000 times 300k tokens, 300M, about 1.3 days of production, so weekly."
