# Incident Investigation Agent · system design, step by step

**Company tags:** `Google`

PDF: [incident-investigation-agent.pdf](incident-investigation-agent.pdf)

> Part 2 · Design: one investigation per incident in a SQL jobs DB; a code first pass posts cited findings in \~2 min; only sev2+ or on request, a budgeted agent loop tests hypotheses with read-only, bounded tools under the owning team's scopes, using an index of human-confirmed past incidents; mitigations are proposals a human approves and the existing deploy tool runs; changes ship only after a replay of past incidents

Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (general agent runs, tool gateway, approvals), [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (jobs DB as queue and step log, replay after a crash), [Agent Eval Harness](../agent-eval-harness/README.md) (trajectory replay and graders), [Security Triage Agent](../security-triage-agent/README.md) (the same alert-to-investigation shape for security alerts) and [Telemetry Ingestion](../../system-design/telemetry-ingestion/README.md) (where the metrics and logs come from). This design focuses on what differs: workflow versus agent, reading huge observability data safely, learning from past incidents, and never touching prod without a human.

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
- GET /investigations/{id} → phase, hypotheses with evidence links, proposals; GET /investigations/{id}/steps/{seq}/artifact (owning team's readers only)
- POST /investigations/{id}:run {mode: deepen | rerun}
- POST /investigations/{id}/feedback {hypothesis_id, label: right | wrong | helpful | not_helpful} (right / wrong sets correct, the others set helpful)
- POST /proposals/{id}:approve | :reject (the caller's identity is the approver)

### Entities

- **investigation** (jobs DB, SQL): investigation_id PK, incident_id + run_no unique, service_id, sev, started_by (empty for an alert run), phase (queued / first_pass / deep / done / failed), lease fields, budget used (DD1 adds linked_to and the ticket comment_id)
- **step** (jobs DB; a tool step's result is its evidence): (investigation_id, seq) PK = evidence_id, tool or LLM call, args, args hash, time range, summary (≤ 2k tokens), artifact uri (full result in the object store), deep link to the same query in the observability UI; replayed after a crash
- **hypothesis**: id, text, status (possible / likely / rejected), evidence_ids, rank, correct (right / wrong), helpful (helpful / not_helpful), labeled_by, investigation_id
- **proposal**: proposal_id, action (rollback / config revert / flag off), target id, precondition (current version), state (proposed / approved / rejected / expired / done / failed), approver, expires_at, investigation_id
- **past incident** (jobs DB with a vector column): incident_id, service, alert, confirmed root cause, mitigation, log signatures, postmortem link, embedding

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · investigate:** each alert webhook starts an LLM loop that may call any observability API with a shared admin account until the model stops

**Core 2 · findings:** the model writes a summary and the service posts it as a ticket comment

**Core 3 · mitigate:** the model can call the deploy API to roll back

**Core 4 · feedback:** none; a rerun starts from scratch

**Why start here:** it is the demo most teams build first and works on a quiet day

**Problems:**

1. An outage fires 2k alerts and starts 2k runs; each run wanders with no budget, takes minutes before it says anything, and checks the obvious things (a deploy an hour ago) only by luck
2. Raw query results flood the context (one log query returns 50 MB), open time ranges hammer the stores during the outage, the admin account lets anyone see any team's data through the agent, and claims have no evidence
3. Every incident starts from zero: the agent doesn't know that this alert was caused by the same upstream quota last month, and responders' corrections are lost
4. The model can roll back prod on its own, and a log line can carry instructions
5. Nobody knows if the findings are right

**Next:** DD1 fixes problem 1, DD2 fixes 2 and 3, DD3 fixes 4, Evals fixes 5; new or changed parts are orange

### Step 1 · DD1 One investigation per incident, workflow first

![Step 1 · DD1 One investigation per incident, workflow first](diagrams/step-1.png)

#### DD1 · The obvious checks in 2 minutes, the agent only where judgment pays

**Problem:** alerts come in storms, most incidents are explained by the same few checks, and a free-form loop is slow, costly and unpredictable for those checks

**Changed:** the incident service's existing grouping turns alerts into incidents; our API makes one investigation per incident; a worker runs a fixed code first pass, and only sev2+ incidents, or ones a responder asks to deepen, enter a budgeted agent loop

- **Dedupe and storm linking:** the incident service groups alerts by (service, alert rule) within 30 min. Our insert has incident_id + run_no unique, so a retried webhook returns the existing investigation; an update that raises it to sev2+ queues the deep phase on it. If an open investigation from the last 15 min is on a service this one depends on within 2 hops (service catalog graph), the API sets linked_to and posts "likely part of INC-123". Workers claim sev2+ first, then unlinked, then linked incidents, at most 50 first passes at once
- **First pass (code, no tool choice by the model):** in parallel: deploys and config changes to the service and its direct dependencies in the last 2 h; error, latency and traffic change points; dependency SLO status; new log patterns against the same window yesterday; similar past incidents and the alert's runbook (DD2). One LLM call ranks hypotheses from that evidence pack; findings post in \~1 min
- **Deep phase (one budgeted agent):** each step must name the hypothesis it tests, and a hypothesis is "likely" only with ≥ 2 evidence items from different tools, otherwise "possible". Budget: 40 tool calls, 15 LLM turns, 400k tokens, 15 min. A repeated call returns the earlier evidence id; 3 steps with no new evidence, or any budget hit, stops the loop and posts what it has, marked unconfirmed
- **Durable and posted once:** a run row plus a step log in the jobs DB; a worker that takes over replays the log (tool steps are reads). The ticket comment is created with the investigation id as its idempotency key, then edited in place (the channel's first-pass and final messages are keyed by investigation id + kind), each edit fenced by the lease epoch and an If-Match on the comment version, so a stale worker can't overwrite a newer edit

**Size:** we see \~3k incidents/day. At business peak, 10/min × 1.5 min ≈ 15 first passes plus \~60 deep runs/hour × 10 min ≈ 10 deep runs at once; storms are capped at 50 first passes. An async worker holds 50 runs, so 2 are enough; we run 3 across zones. Tokens: 3k × 25k = 75M plus 500 × 300k = 150M ≈ 225M/day

**When things fail:** a worker dies → its 30 s lease expires and another replays the steps. The LLM gateway is down → the code first pass still posts the evidence pack, unranked. A store is down → that check returns "unavailable" as evidence

**Trade-off:** I chose a code first pass with the agent only for the deep phase, because the same 8 checks explain most incidents and code does them in a minute. A free-form agent is better for vague tickets with no service to anchor the checks; there I'd add one triage step that picks the service, then run the same first pass.

**In the interview:** "I give each incident one investigation and run the obvious checks as code before any agent. Incident_id plus run_no is unique, so a retried webhook gets the same investigation, and a new incident within 2 hops of an open one is linked to it. The first pass checks deploys, config changes, error change points, dependency health and past incidents, then one LLM call ranks hypotheses. Only sev2+ or a responder's request enters the agent loop, capped at 40 tool calls and 15 minutes. I chose code first because the same 8 checks explain most incidents; a free-form agent fits vague tickets with no service to anchor on. If a worker dies, its lease expires and another replays the step log and edits the same comment. Here I'd do the math: 3k incidents at 25k tokens plus 500 deep runs at 300k is about 225M tokens a day, and peak is about 25 runs at once, so 2 workers suffice."

### Step 2 · DD2 Read-only tools and memory of past incidents

![Step 2 · DD2 Read-only tools and memory of past incidents](diagrams/step-2.png)

#### DD2 · Small, cited answers from huge data, and last month's root cause as a lead

**Problem:** observability data is huge, the stores are stressed exactly during incidents, teams' data has different access rules, an uncited claim is useless at 3 am, and incidents repeat but the agent forgets them

**Changed:** the agent calls \~10 read-only tools through a library in the worker that validates, bounds and summarizes each call, keeps the full result in the object store behind a handle, and records the evidence on the step row with a deep link; closed incidents with a human-confirmed root cause go into a past-incidents table with a vector column in the jobs DB

- **Tools and citations:** metrics_query, log_patterns, log_search, trace_exemplars, deploys, config_changes, dependencies, similar_incidents, runbook, read_artifact; no tool writes anything. Arguments are checked against each tool's JSON schema; a 403 becomes evidence ("no access to X"). Every result gets an evidence_id and a deep link to the same query in the UI; a code check drops a finding with no valid citation
- **Bounded queries, small results:** every query is clamped to 6 h around the incident start (24 h for deploys and config), plus the same window a day earlier. Metrics come back as numbers computed in code (baseline vs now, change points, top 5 series), logs as the top 20 patterns with 3 sample lines, anything else cut at 2k tokens; the model pages through the full result with read_artifact. Each store allows 20 concurrent agent queries in its low-priority class, so humans' dashboards win during an outage
- **Permissions:** the worker's own identity reads only company-wide data (deploys, config history, catalog, SLOs). For an alert-triggered run, the library exchanges it for a 20-min token with the owning team's read scopes; for a run a person starts, the same team scopes cut to what that person can also read. The stores enforce their usual ACLs; deep links open with the viewer's own access, and the API serves raw artifacts only to callers with the owning team's read access
- **Past incidents, written by humans only:** at close, an indexer job on the workers writes service, alert rule, root cause, mitigation, log signatures and postmortem link with an embedding. It takes the responder's root cause, never the agent's guess. Search filters to the service and its dependencies within 2 hops, ranks by similarity plus exact error signatures, and returns the top 5 as leads that still need current evidence to become likely. Runbooks come from the alert's own link

**Size:** queries: 3k × 8 = 24k first-pass plus 500 × 30 = 15k deep ≈ 40k/day, at most 20 at a time per store. Artifacts: \~500 KB × 40k ≈ 20 GB/day, kept 30 days; sev2+ artifacts kept 1 year for replay (Evals). Past incidents: \~1k/day with a root cause, 3 years ≈ 1.1M rows × \~6 KB ≈ 7 GB with an HNSW index, fine in the jobs DB

**When things fail:** a query times out → the tool returns a partial result marked partial, and the model may narrow the range once. No token → the run waits up to 1 min, then posts from company-wide data only. The vector search is slow → the first pass waits at most 5 s and adds similar incidents on the next edit

**Trade-off:** I chose a library in the worker that uses the stores' own ACLs, and retrieval in the SQL DB we already run, because one service calls these tools and 1M rows fit. A shared tool gateway is better once several agents use the same tools, as in the AI Agent Platform; fine-tuning on incidents is better only if retrieval stops improving top-3 accuracy, and it can't cite its source.

**In the interview:** "The agent gets about ten read-only tools as a library in the worker, because only this service calls them. Every query is clamped to 6 hours around the incident and returns numbers computed in code or the top 20 log patterns, at most 2k tokens, with the full result behind a handle the model can page through. Each result gets a deep link, and a code check drops findings without a valid citation. Alert runs get a 20-minute token with the owning team's read scopes, so the stores' own ACLs apply, and each store allows 20 concurrent agent queries at low priority; one that times out comes back marked partial. Memory is an index of closed incidents with the responder's root cause, never the agent's guess, in the jobs DB with a vector column; the top 5 are leads that still need current evidence. I'd move to a shared gateway once other agents use these tools. Here I'd do the math: about 40k queries a day at 500 KB is 20 GB of artifacts, and 1.1M past incidents is about 7 GB."

### Step 3 · DD3 Mitigations and untrusted content

![Step 3 · DD3 Mitigations and untrusted content](diagrams/step-3.png)

#### DD3 · It proposes, a human approves, the deploy tool acts

**Problem:** a wrong rollback during an outage makes things worse, and logs and tickets contain text from anyone

**Changed:** mitigations are proposals that the on-call approves and the existing deploy, config and flag tools run under the approver's identity; tool results are handled as data; responders' marks are stored on each hypothesis

- **Allowlisted proposals:** rollback a deploy, revert a config change, turn off a flag; each target must be an id that the deploys or config tool returned in this run, with a precondition (the version the service runs now) and a 30-min expiry
- **One-click approve:** our API checks the proposal is still open, then calls the deploy tool with the approver's token, proposal_id as the idempotency key and the expected current version. The deploy tool checks the approver's rights and that version itself as it starts its staged rollback, so a deploy that lands in between fails the rollback instead of undoing the wrong thing. The agent holds no write credentials
- **Untrusted text:** tool results enter the prompt marked as data, and log samples are templated and cut at 300 characters. With no write tools, injected text can at most mislead a finding that a human reviews; posts strip URLs other than our deep links, @mentions and secrets. Posts carry conclusions and links that open with the viewer's own access, never raw log lines
- **Feedback:** helpful / not helpful and right / wrong buttons set helpful or correct, and labeled_by, on that hypothesis

**Size:** \~40% of the 200 sev2+ a day are caused by a change, so \~80 proposals/day; at \~2 min each, people can check every one

**When things fail:** the deploy tool rejects the rollback (a newer deploy, a frozen release) → the proposal is marked failed with the reason and the on-call acts by hand. The approver lacks deploy rights → the deploy tool refuses, and the ticket asks someone who has them

**Trade-off:** I chose human-approved proposals, because a rollback in prod during an outage needs judgment about blast radius, and the approval costs a minute or two. Automatic action is better for narrow, tested cases like a canary that fails its own metrics; that rollback belongs in the deploy system, which already does it, not in the agent.

**In the interview:** "The agent holds no write credentials, so a mitigation is only a proposal: a rollback, config revert or flag off, targeting an id the deploy or config tool returned in this run, with a 30-minute expiry. The on-call's click makes our API call the existing deploy tool with the approver's token, keyed by proposal id so a double click runs once, plus the expected current version. The deploy tool checks that version itself, so a deploy that lands in between fails the rollback instead of undoing the wrong thing. I chose human approval because a rollback during an outage needs judgment about blast radius; automatic rollback for a failing canary belongs in the deploy system. Log lines and tickets are untrusted and enter the prompt marked as data; with no write tools, injected text can at most mislead a finding that a person reads. Here I'd do the math: 200 sev2+ a day, about 40% of them caused by a change, is about 80 proposals a day, and at 2 minutes each, people can check every one."

### Evals · Would it have found last quarter's root causes?

**Problem:** a wrong hypothesis sounds as sure as a right one, and few responders press the feedback buttons

- **Bar:** the confirmed cause is in the top 3 at most 2 points less often than today, and above a fixed floor; a wrong cause is marked likely at most 2 points more often; cost per run ≤ 20% higher. Never, whatever the average: a finding posted without a valid evidence link
- **Cases:** \~1,000 past sev2+ incidents: most with a root cause a responder confirmed, some where nobody found one and "unknown" is right, \~50 with an instruction planted in a log line; 200 held out from tuning. Memory search hides the incident itself and anything newer, or it would look the answer up
- **Grading:** code checks the links; a judge model, calibrated on 200 pairs that people judged, decides whether a hypothesis names the confirmed cause
- **Old vs new:** a weekly batch job on the workers replays both from recorded tool results. A query nobody recorded runs on the real store, cut off at the original time so it can't see the fix, or returns "not recorded" if the data is gone; an incident where over 10% of steps end that way is left out for both, and the number is shown. After release: top hypothesis against the cause at close, right / wrong marks, proposals later reverted; misses join the set

**Size:** 1,000 × \~300k tokens = 300M per version, 600M for both ≈ 2.7 days of production use, so one run each and one replay for all of a week's changes. If 1 incident in 10 flips between runs, the noise is \~1 point

**In the interview:** "A wrong hypothesis sounds as sure as a right one, so no prompt or model change ships before it replays about 1,000 past sev2+ incidents, most with a confirmed root cause. Memory search hides the incident itself and anything newer, or the agent would just look the answer up. The score is how often the confirmed cause is in the top 3; I block on a drop of more than 2 points, on being confidently wrong 2 points more often, or on any finding without evidence. Code checks the links, and a judge model matches causes, calibrated on 200 pairs people judged. Old and new replay the same recorded tool results; a query we never recorded goes to the real store, cut off at the original time so it can't see the fix. I replay the past rather than wait for feedback, because few responders press the button. Here I'd do the math: 1,000 times 300k tokens is 300M per version, 600M for both, almost 3 days of production, so one weekly replay covers the week's changes."

### If there's time

- Service notes from responders' corrections, shown in future runs for that service
- A classifier that flags instruction-like text in tool results and lowers that evidence's weight
