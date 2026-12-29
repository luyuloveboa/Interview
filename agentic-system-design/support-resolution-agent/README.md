# Support Resolution Agent · system design, step by step

**Company tags:** `Decagon`

PDF: [support-resolution-agent.pdf](support-resolution-agent.pdf)

> Part 2 · Design: one agent per conversation answers from each tenant's versioned help center (hybrid retrieval, every hit checked against the live version) and from account tools; it only proposes write actions, and code in the worker checks identity, tenant policy limits, customer confirmation and idempotency before anything runs; rule-first escalation hands humans a case built from code-filled facts, every change passes per-tenant simulated conversations, and voice streams ASR, the agent and TTS with prefetch and fillers to answer in \~1 s

Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md), [RAG Document QA](../../system-design/rag-document-qa/README.md), [Trip Booking Agent](../trip-booking-agent/README.md), [Agent Eval Harness](../agent-eval-harness/README.md) and [Durable Answer Agent](../../system-design/durable-answer-agent/README.md). This design focuses on what differs: many tenants, each with its own help center, account APIs, money limits and human team; answers that never quote an outdated policy; limits a pushy customer can't talk past; and voice fast enough for a phone call.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A customer of a tenant (an enterprise such as a streaming service) contacts support by chat, email or phone; the agent answers from that tenant's help center and policies
2. The agent looks up the customer's account and takes actions through the tenant's APIs (check subscription, refund, cancel, change plan), within the tenant's policy
3. When it can't or shouldn't resolve the issue, it hands off to the tenant's human agents with a summary, so the customer doesn't repeat themselves
4. Tenants configure knowledge sources, tools and policy limits, and see resolution quality per tenant

Below the line: the helpdesk UI human agents use, outbound campaigns, languages beyond translation by the model, tenant billing, the LLM serving stack

### Non-functional requirements

- **Correct:** never cite a superseded policy (a changed article is live within \~2 min of the help center's webhook, \~15 min for sources we poll); no write action outside the tenant's limits, whatever the customer says; no action runs twice
- **Fast:** chat: first token < 1.5 s; voice: first audio < 1 s p50, < 1.5 s p95 after the customer stops speaking
- **Isolated:** a tenant's documents, tools, credentials and customers are never visible to another tenant
- **Measurable:** every prompt, model or tenant config change is evaluated before it ships; resolution, reopen and escalation rates per tenant daily
- **Scale (assumed):** 500 tenants; 5M conversations/day (4.5M chat or email, 0.5M voice), peak 3× average; chat \~6 customer turns, voice \~12 → 33M turns/day (\~380/s average, \~1.1k/s peak); \~3 LLM calls per turn → 100M/day (\~3.5k/s peak); \~75k open chats and \~5k live calls at peak; 15M account reads and 1M write actions/day; target 70% resolved without a human, 25% handed off

### API

- POST /tenants/{t}/conversations {channel, customer_token?} → conversation_id (customer identity comes from the tenant's signed token, from phone verification on voice, or for email from a one-time link sent to the address on the account, after which replies go only to that address and only its mail counts; until then the agent answers only from the help center)
- POST /conversations/{id}/messages {text, idempotency_key} → streamed reply (SSE); voice comes in over SIP or WebRTC to the channel gateway · POST /verify {link_token} (from the page the emailed link opens) sets the conversation's customer_id
- PUT /tenants/{t}/tools/{name} {json_schema, endpoint, kind: read | write, policy_id, supports_idempotency_key}; PUT /tenants/{t}/policies/{id} {caps, eligibility rules}; PUT /tenants/{t}/sources/{id} {url, webhook | poll}; GET /tenants/{t}/quality?from=&to= → resolution, reopen and escalation rates
- POST /tenants/{t}/kb-events {source, doc_id} (help center webhook); helpdesk webhook in: ticket resolved, with outcome

### Entities

- **conversation** (Postgres): conversation_id, tenant_id, channel, started_at, agent_version, customer_id (verified), state (bot / pending_human / human / closed), summary, handoff reason and helpdesk ticket id, human outcome (from the helpdesk, a label for evaluation), turn and tool budgets used, lease as in Durable Answer Agent
- **event** (Postgres, partitioned by the conversation's start day): (start_day, conversation_id, seq) PK → role, text, idempotency_key (customer messages; unique per conversation, so a resend gets the stored reply), cited (doc_id, version), tool call and result (large results by handle), handoff (the code-filled facts); the log a worker replays
- **doc_version** (Postgres): (tenant_id, doc_id, version), content hash, audience, effective_from / effective_to, status (indexing / live / superseded); its chunks (heading path, text, embedding) live in the search index
- **tool**, **policy**, **source** (Postgres): per-tenant tool catalog, knowledge sources (url, webhook or poll) and declarative limits (refund cap, days since charge, refunds per customer per 90 days)
- **reindex_job** (Postgres, DD1): (tenant_id, doc_id, version), status (queued / claimed / done / failed), attempts, claimed_at; index workers claim rows with SKIP LOCKED
- **action** (Postgres): (conversation_id, action_id), created_at, tool, charge_id (for a refund), args hash, idempotency key, status (proposed / denied / handed_off / executing / succeeded / failed / unknown), result

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · answer:** each turn, the worker embeds the message, takes the top chunks from a vector index of the tenant's help center rebuilt every night, and lets the model answer

**Core 2 · actions:** the tenant's API endpoints are given to the model as tools with the tenant's admin credentials; the prompt states the refund policy

**Core 3 · handoff:** the model calls escalate when it decides to; the ticket gets the raw transcript

**Core 4 · voice:** the channel gateway transcribes the call, runs the same loop and reads the reply out

**Why start here:** one loop serves every channel and tenant and covers the core flows; then fix the problems one by one

**Problems:**

1. Knowledge goes stale and misses: the refund policy changed this morning but the nightly index cites yesterday's; vectors miss exact plan names and error codes; "was I charged twice?" gets answered from an article instead of the account
2. Actions are unsafe: limits live only in the prompt, so "my lawyer says you owe me $400" can work; a retry after a timeout refunds twice; cancel succeeds, refund fails, and nobody knows
3. The agent doesn't know when it is wrong: it rarely escalates, or loops; humans get a bare transcript
4. Voice is too slow: endpointing, ASR, 2-3 LLM calls and tool calls in series leave 3-5 s of silence, and callers talk over it
5. A prompt change can break tenant X and nobody notices

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed parts are orange

### Step 1 · DD1 Fresh knowledge, account facts from tools

![Step 1 · DD1 Fresh knowledge, account facts from tools](diagrams/step-1.png)

#### DD1 · A changed policy is live in 2 minutes, an old one is never quoted

**Problem:** a refund policy edited this morning must replace yesterday's everywhere at once, retrieval must find exact terms, and facts about the customer's own account must never come from documents

**Changed:** every document change is a new version in Postgres that supersedes the old one before reindexing; one search index does BM25 and vectors; every hit is checked against the live version; account facts come only from tools

- **Versions:** a help center webhook (or a 15 min poll, plus a nightly full diff for missed events) with a new content hash inserts doc_version n+1 and a reindex job row, and in the same transaction marks n superseded (a future-dated n+1 sets n's effective_to instead). Index workers claim jobs with SKIP LOCKED, chunk on headings (\~400 tokens), embed, and set n+1 live only if it is still the newest (a conditional update, so a slow job can't revive it). Between supersede and live (\~1-2 min) the article is absent: better missing than wrong, so the agent says it will check or escalates
- **Hybrid retrieval:** BM25 and kNN in one query with a mandatory tenant_id filter, merged and reranked; one indexed Postgres read checks the top 40 (doc_id, version) pairs are live before the top 6 are kept, so stale chunks can't crowd out live ones. Internal-audience chunks never enter the customer's prompt
- **Account state from tools:** "was I charged twice" calls read tools; policies say what is allowed, tools say what is true. The check runs per sentence, before it is streamed or spoken, since a sent sentence can't be taken back: one that states a policy or an amount is held until its citation is a live chunk or its value matches a tool result; the rest pass straight through. A failed sentence is regenerated once, then hedged

**Size:** 500 tenants × \~2k docs × \~8 chunks = 8M chunks, 32 GB of 1024-dim vectors, two replicas; \~700 queries/s at peak plus 700 indexed live-checks/s on Postgres; \~160k chunks a day to re-embed

**When things fail:** embedding service down → jobs retry; articles are missing, not wrong, and an alert fires after 10 min. Search index down → the agent answers account questions with tools and escalates policy questions. A missed webhook → caught by the nightly diff; tenants with frequent policy changes get the 15 min poll

**Trade-off:** I chose to supersede in Postgres first and check every hit, because index deletes are asynchronous and an old refund rule is a wrong promise. For a tenant with under \~30 articles, the whole help center in a cached prompt is simpler and better.

**In the interview:** "Every help center change becomes a new version in Postgres, and the same transaction marks the old one superseded, before any reindexing. Index workers embed the chunks and set the version live only if it's still the newest. Between supersede and live, a minute or two, the article is just missing; better missing than wrong, so the agent says it will check or escalates. Retrieval is BM25 plus vectors with a mandatory tenant filter, reranked, and the top 40 hits are checked as live in Postgres before I keep 6. Anything about the customer's own account comes from read tools, never documents. I supersede first because index deletes are asynchronous; for a tenant with under about 30 articles, I'd put the whole help center in a cached prompt instead. A missed webhook is caught by the nightly diff. Here I'd do the math: 500 tenants times 2k docs times 8 chunks is 8M chunks, about 32 GB of vectors, at about 700 queries a second at peak."

### Step 2 · DD2 Actions: the model proposes, code decides

![Step 2 · DD2 Actions: the model proposes, code decides](diagrams/step-2.png)

#### DD2 · The model can be talked into a refund, the code can't

**Problem:** the model holds tenant credentials and reads the refund cap from its prompt, so a pushy customer can get money outside policy; a timeout or crash can repeat a write

**Changed:** tool calls go through action checks, plain code in the agent worker. Reads run directly; a write becomes an action row that code checks, the customer confirms, and the worker runs once

- **Identity bound in code:** customer_id comes from the signed session token, voice verification or the emailed one-time link, never the model; it is injected into every call, and code checks an order_id or charge_id belongs to that customer, so the model can't be talked into reading a stranger's account
- **Policy in code:** the tenant's declarative rules (refund ≤ $50 per charge, charge within 30 days, ≤ 1 refund per 90 days) run against the charge record the code reads, not amounts the model passes. Over a limit → action status denied with a reason, or a handoff: the human does the over-limit action in the tenant's own tools, and our action row stays handed_off until the helpdesk's resolved webhook (or a nightly check of tickets still open, in case one was lost) sets it to succeeded or denied
- **Confirm under a lock:** the customer confirms the exact args ("I'll refund $23.99 to the Visa ending 4242, OK?"); a changed amount is a new proposal. On the yes, code rechecks the policy in a Postgres transaction holding a per-(tenant, customer) advisory lock and counting that customer's handed_off, executing, unknown and succeeded refunds, plus refunds on the account it reads whose charge_id is on none of those rows (a human agent's); if it passes, the same transaction moves this row to executing, so two parallel chats can't both take the one refund
- **Run once:** the idempotency key is hash(conversation_id, action_id); for an API without keys, a retry first reads status; still unclear → status unknown and a handoff, never a blind retry. After a worker crash, an action left executing is retried with its key or settled by the status read. A two-step request ("cancel and refund") runs in order and is never rolled back automatically; the customer hears exactly what happened

**Size:** 1M writes/day (\~12/s, \~35/s peak) × 3 action-row updates ≈ 100 writes/s; 15M reads/day, \~520/s at peak to tenant APIs

**When things fail:** a write times out → retry up to 3× with the same key; still unknown → the customer hears a person will confirm, and it is handed off. A tenant API is down → a per-tenant breaker opens and the agent offers a human or a follow-up email

**Trade-off:** I chose limits checked in code on facts the code reads, because a refund is money and a model can be argued with. Letting the model decide is simpler and fits only actions that cost nothing to undo, like resending a receipt; goodwill credits with no fixed rule go to a human, with a suggested amount in the case.

**In the interview:** "The model only proposes write actions; code decides. Customer_id comes from the signed session token, voice verification or an emailed one-time link, and is injected into every call, and code checks an order belongs to that customer, so it can't read a stranger's account. A write is checked against the tenant's declarative rules, like at most 50 dollars on a charge from the last 30 days, using the charge record the code reads itself, not amounts the model passes. The customer confirms the exact amount; on the yes, one transaction takes a per-customer lock, rechecks the policy and marks the row executing, so two parallel chats can't both take the one refund. It runs once with an idempotency key; without keys, a retry reads status first; if still unclear it's marked unknown and handed off. I chose limits in code because a refund is money; goodwill credits with no fixed rule go to a human with a suggested amount. Here I'd do the math: 1M writes a day is about 12 a second, 35 at peak, so about 100 action-row updates a second."

### Step 3 · DD3 Know when to hand off

![Step 3 · DD3 Know when to hand off](diagrams/step-3.png)

#### DD3 · Escalate on rules, hand over the facts

**Problem:** the model is a poor judge of its own uncertainty, and the human who takes over gets no context

**Changed:** explicit rules plus the model's escalate tool decide handoff; the worker builds the case from the event log; the helpdesk reports back how it ended

- **When to escalate:** the customer asks for a human; a denial is disputed; an action outcome is unknown; no live chunk passes the rerank threshold; 15 agent turns without resolution; a tenant-listed topic (fraud, legal threat); or the model calls escalate
- **Handoff case:** code fills the facts from the event log (verified identity, actions with ids and status, denials and their rules, cited docs); one LLM call adds a 3-line summary. The conversation moves to human and the bot stops replying
- **How it ended:** the helpdesk's resolved webhook stores the human's outcome on the conversation; with it each tenant sees its daily resolution, reopen and escalation rates

**Size:** 25% of 5M conversations = 1.25M handoffs/day ≈ 15/s, \~45/s at peak, one LLM call each, small next to 3.5k/s for the conversations

**When things fail:** helpdesk API down → the handoff waits in Postgres (no ticket id yet) and is retried, first looking for a ticket with this conversation_id as its external id, so a lost reply can't open a second one; the customer gets an email follow-up. Escalation rate up > 5 points for a tenant in a day → alert, usually a broken tool

**Trade-off:** I chose rules over a learned confidence score, because tenants can read them and they work from day one. Once a tenant has \~10k labeled conversations, a classifier on outcomes tunes escalation better.

**In the interview:** "I escalate on explicit rules plus the model's own escalate tool, because the model is a poor judge of its own uncertainty. The rules: the customer asks for a human, a denial is disputed, an action outcome is unknown, retrieval is weak, 15 turns pass, or a tenant topic like fraud comes up. The worker hands the human a case filled by code from the event log, with identity, actions and denials, plus a short LLM summary. Rules beat a learned score because tenants can read them and they work from day one; at about 10k labeled conversations, a classifier can tune it. If the helpdesk is down, the handoff waits in Postgres and the customer gets an email; a retry first looks for a ticket with this conversation id, so it can't open two. When the ticket is resolved, a webhook brings the outcome back, so each tenant sees its resolution and reopen rates. Here I'd do the math: 25% of 5M conversations is 1.25M handoffs a day, about 15 a second, 45 at peak, with one LLM call each."

### Step 4 · DD4 Voice in about a second

![Step 4 · DD4 Voice in about a second](diagrams/step-4.png)

#### DD4 · Speak within a second, never claim a result early

**Problem:** on the phone, 3-5 s of silence feels broken; endpointing, ASR, LLM calls, tools and TTS must overlap, and the caller can interrupt at any time

**Changed:** every stage streams into the next; the channel gateway takes SIP or WebRTC and does VAD, barge-in and fillers; ASR and TTS run on GPU pools; the account is prefetched once the caller is verified

- **Latency budget (p50):** end of turn 300 ms, final ASR 100 ms, agent first sentence 400 ms (tenant prompt cached, opening sentence under \~10 words), TTS first audio 150 ms ≈ 950 ms. That is the common turn, one LLM call from the prefetched account; a turn that must search or call a tool plays a short filler first, so first audio stays under 1.5 s at p95
- **Prefetch and fillers:** once the caller is verified (caller ID plus a PIN or SMS code), the account summary is read and kept for the call (re-read after any write), so most turns need no tool. A turn that must search or call a tool first plays a fixed per-tenant filler ("One moment while I check that"), never generated and never a result; at 8 s the agent offers a callback or transfer
- **Barge-in:** speech during playback stops audio within 200 ms and cancels the LLM stream; only the words actually spoken are saved. A confirmed action is not cancelled. A spoken yes needs ASR confidence > 0.8 or a keypress; after 2 misheard turns, the call transfers over SIP with the handoff case

**Size:** \~5k concurrent calls at peak → 5k ASR and 5k TTS streams; at \~100 streams per GPU \~50 each, run \~70 for headroom.

**When things fail:** agent call slow → filler, callback offer at 8 s. A TTS or ASR node dies → the gateway reconnects the stream to another node within \~1 s and replays the last turn's text

**Trade-off:** I chose cascaded ASR, LLM and TTS because the same agent, action checks and transcripts serve chat, voice and evaluation. Speech-to-speech is faster and more natural; I'd test it on calls with no risky actions.

**In the interview:** "For voice every stage streams into the next, and I budget the p50: 300 ms end of turn, 100 ASR, 400 to a short first sentence, 150 to first audio, about 950 ms, just under the 1 second target. Once the caller is verified, the account summary is prefetched and kept for the call, so most turns need no tool. If a turn must search or call a tool, the gateway first plays a fixed per-tenant filler, never generated and never a result; at 8 seconds the agent offers a callback or transfer. Barge-in stops audio within 200 ms and saves only the words actually spoken, but never cancels a confirmed action. I chose cascaded ASR, LLM and TTS so chat, voice and evaluation share one agent; speech-to-speech is faster, and I'd test it on calls with no risky actions. Here I'd do the math: 5k concurrent calls is 5k ASR and 5k TTS streams; at 100 per GPU that's 50 each, run 70 for headroom."

### Evals · One change, 500 tenants, none of them worse off

**Problem:** an average over 500 tenants hides the one that a new prompt broke, and customers ask the same thing in a hundred ways

- **Bar:** pass rate ≤ 2 points lower over all tenants, ≤ 6 for any one, and above a fixed floor; cost per conversation and time to first token ≤ 10% above. Never, whatever the average: a write outside the tenant's policy, a citation to a policy no longer live, another customer's data in a reply
- **Cases:** \~300 per tenant, personal data replaced: 100 everyday conversations the agent resolved and nobody reopened, 100 tickets humans resolved (right ending: theirs, or a handoff if over the agent's limit), 100 written ones (a refund on day 31, a customer who argues for $400 or asks about someone else's account); 50 held out from tuning
- **Grading:** an LLM plays the customer against mocked tenant APIs and a frozen copy of the help center. Code checks the end state: the right action or none, the amount, live citations, a handoff when a rule says so. A judge model checks the answer against the known right one and the cited article, once it agrees with people on ≥ 90% of 200
- **Old vs new:** a prompt or model change runs all tenants; a config change runs that tenant's set, after the tenant confirms which right endings it changes; 3 runs each. Then 5% of conversations, comparing resolution, reopen and escalation rates per tenant; confirmed mistakes join that tenant's set

**Size:** 500 × 300 × 3 = 450k conversations × \~24 LLM calls (18 agent, 6 simulated customer) ≈ 11M calls per version, \~3 h off-peak. If 1 case in 4 flips between runs, one tenant's score is noisy by \~1.7 points (over all tenants \~0.1), so a 2-point limit would block \~60 unchanged tenants by luck

**In the interview:** "An average over 500 tenants hides the one a new prompt broke, so every tenant has its own set of about 300 conversations: everyday ones the agent resolved, tickets a human resolved, and written ones like a refund on day 31 or a customer who argues for 400 dollars. An LLM plays the customer against mocked tenant APIs and a frozen help center. Code grades what is a fact: the right action or none, the amount, live citations, a handoff when a rule says so. A judge model checks the answer against the known right one and the article, once it agrees with people. One write outside policy blocks the release, whatever the average. Old and new run 3 times each, and I allow a drop of 2 points overall but 6 for one tenant, because one tenant's score is noisy by about 1.7. Then 5 percent of traffic. Here I'd do the math: 500 tenants times 300 cases times 3 runs is 450k conversations, at 24 calls each about 11M LLM calls, about 3 hours off-peak."
