# Support Resolution Agent · system design, step by step

**Company tags:** `Decagon`

PDF: [support-resolution-agent.pdf](support-resolution-agent.pdf)

> Part 2 · Design: one agent per conversation answers from each tenant's versioned help center (hybrid retrieval, every hit checked against the live version) and from account tools; it only proposes write actions, and code checks identity, tenant policy limits, customer confirmation and idempotency before anything runs; rule-first escalation hands humans a case built from code-filled facts, every change passes per-tenant simulated conversations, and voice streams ASR, a small router, the agent and TTS with prefetch and fillers to answer in \~1 s

Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (event log, fenced leases, idempotent tool calls for general agent runs), [RAG Document QA](../../system-design/rag-document-qa/README.md) (chunking and retrieval in depth), [Trip Booking Agent](../trip-booking-agent/README.md) (agent actions that spend money), [Agent Eval Harness](../agent-eval-harness/README.md) (trajectory evaluation as a shared service) and [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (crash-safe replay on the SQL DB). This design focuses on what differs: many tenants, each with its own help center, account APIs, money limits and human team; answers that must never quote an outdated policy; limits a pushy customer can't talk past; and voice turns fast enough for a phone call.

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

- POST /tenants/{t}/conversations {channel, customer_token} → conversation_id (customer identity comes from the tenant's signed token, or from phone verification on voice)
- POST /conversations/{id}/messages {text, idempotency_key} → streamed reply (SSE); voice comes in over SIP or WebRTC to the voice gateway
- PUT /tenants/{t}/tools/{name} {json_schema, endpoint, kind: read | write, policy_id, supports_idempotency_key}; PUT /tenants/{t}/policies/{id} {caps, eligibility rules}
- POST /tenants/{t}/kb-events {source, doc_id} (help center webhook); helpdesk webhook in: ticket resolved, with outcome

### Entities

- **conversation** (Postgres): conversation_id, tenant_id, channel, customer_id (verified), state (bot / pending_human / human / closed), summary, turn and tool budgets used, lease as in Durable Answer Agent
- **event** (Postgres, partitioned by day): (conversation_id, seq) → role, text, cited (doc_id, version), tool call and result (large results by handle); the log a worker replays
- **doc_version** (Postgres): (tenant_id, doc_id, version), content hash, audience, effective_from / effective_to, status (indexing / live / superseded); its chunks (heading path, text, embedding) live in the search index
- **tool**, **policy** (Postgres): per-tenant catalog and declarative limits (refund cap, days since charge, refunds per customer per 90 days)
- **action** (Postgres): (conversation_id, action_id), tool, args hash, idempotency key, status (proposed / confirmed / executing / succeeded / failed / unknown), result
- **handoff**: conversation_id, reason, facts, summary, helpdesk ticket id, human outcome (later a label for evaluation)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · answer:** each turn, the worker embeds the message, takes the top chunks from a vector index of the tenant's help center rebuilt every night, and lets the model answer

**Core 2 · actions:** the tenant's API endpoints are given to the model as tools with the tenant's admin credentials; the prompt states the refund policy

**Core 3 · handoff:** the model calls escalate when it decides to; the ticket gets the raw transcript

**Core 4 · voice:** the channel gateway transcribes the call, runs the same loop and reads the reply out

**Why start here:** one loop serves every channel and tenant and meets every functional requirement; then fix the problems one by one

**Problems:**

1. Knowledge goes stale and misses: the refund policy changed this morning but the nightly index cites yesterday's; vectors miss exact plan names and error codes; "was I charged twice?" gets answered from an article instead of the account
2. Actions are unsafe: limits live only in the prompt, so "my lawyer says you owe me $400" can work; a retry after a timeout refunds twice; cancel succeeds, refund fails, and nobody knows
3. No one knows when the agent is wrong: it rarely escalates, or loops; humans get a bare transcript; a prompt change can break tenant X unnoticed
4. Voice is too slow: endpointing, ASR, 2-3 LLM calls and tool calls in series leave 3-5 s of silence, and callers talk over it

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Fresh knowledge, account facts from tools

![Step 1 · DD1 Fresh knowledge, account facts from tools](diagrams/step-1.png)

#### DD1 · A changed policy is live in 2 minutes, an old one is never quoted

**Problem:** a refund policy edited this morning must replace yesterday's everywhere at once, retrieval must find exact terms, and facts about the customer's own account must never come from documents

**Changed:** every document change is a new version in Postgres that supersedes the old one before reindexing; one search index does BM25 and vectors; every retrieved chunk is checked against the live version; account facts come only from tools

- **Versions:** a help center webhook (or a 15 min poll, plus a nightly full diff to catch missed events) with a changed content hash inserts doc_version n+1 and a reindex job row, and in the same transaction marks version n superseded (or, if n+1 has a future effective_from, sets n's effective_to to that date so n stays live until then). Postgres is the job queue; index workers claim jobs with SKIP LOCKED, chunk, embed, write chunks tagged (doc_id, n+1), set it live only if it is still the newest version (a conditional update, so a slow job for n+1 can't revive it after n+2 arrived), then delete old chunks (for a future-dated version, only once n's effective_to has passed, so n stays answerable until its last day). **Better missing than wrong:** between supersede and live (\~1-2 min) the article is simply absent; the agent says it will check, or escalates, instead of quoting the old rule. A policy with a future effective_from is indexed early and turns live on its date by the same check
- **Chunking:** split on headings, \~400 tokens, each chunk prefixed with title and heading path; tables and step lists kept whole; audience = public or internal; internal chunks never enter the customer-facing prompt (a pushy customer can get the model to quote them), they go only into the handoff case for human agents
- **Hybrid retrieval:** BM25 and kNN in one query with a mandatory tenant_id filter (the 20 largest tenants get their own index), merged by reciprocal rank, top 40 reranked by a cross-encoder. One indexed Postgres read checks those 40 (doc_id, version) pairs are live and in their effective window; anything else is dropped before the top 6 are kept, so stale chunks can't crowd out live ones
- **Account state from tools:** the router tags the turn (DD4); "what plan am I on, was I charged twice" calls read tools. Policies say what is allowed, tools say what is true. A cheap check rejects a reply whose customer-specific amounts or dates appear in no tool result of this conversation, and regenerates once
- **Citations and context:** each policy claim cites a chunk id from this turn's live set, or the reply is regenerated once, then hedged. Retrieved chunks stay only in the current turn's prompt; history keeps the reply and cited ids. Tool results over \~2k tokens stay on the event with a handle, the prompt gets the fields needed; after 20 turns older turns are summarized

**Size:** 500 tenants × \~2k docs × \~8 chunks = 8M chunks; 1024-dim vectors at 4 KB = 32 GB plus \~16 GB text and BM25, two replicas. Retrieval on \~60% of turns: 20M/day, \~700 queries/s at peak, plus 700 live-checks/s on Postgres (indexed, trivial). Churn: \~2% of docs change per day = 20k versions × 8 = 160k chunks to embed; onboarding a 50k-doc tenant = 400k chunks, \~40 min at \~170/s, with jobs capped per tenant so it doesn't delay others' policy updates

**When things fail:** embedding service down → jobs retry with backoff; old versions are already superseded, so affected articles are missing, not wrong, and an alert fires after 10 min. Search index down → the agent still answers account questions with tools and escalates policy questions rather than answering from memory. A missed webhook → caught by the nightly diff, so the worst case is \~24 h for a source that drops events, which is why tenants with frequent policy changes get the 15 min poll

**Trade-off:** I chose to supersede in Postgres first and check every hit, because index deletes are asynchronous and quoting an old refund rule is a wrong promise to a customer. For a tenant with under \~30 articles (\~100k tokens at \~3k tokens each), putting the whole help center in a cached prompt and skipping retrieval is simpler and better; I'd do that for small tenants.

**In the interview:** "Every help center change becomes a new version in Postgres, and the same transaction marks the old one superseded, before any reindexing. Index workers embed the chunks and set the version live only if it's still the newest. Between supersede and live, a minute or two, the article is just missing; better missing than wrong, so the agent says it will check or escalates. Retrieval is BM25 plus vectors with a mandatory tenant filter, reranked, and the top 40 hits are checked as live in Postgres before I keep 6. Anything about the customer's own account comes from read tools, never documents. I supersede first because index deletes are asynchronous; for a tenant with under about 30 articles, I'd put the whole help center in a cached prompt instead. A missed webhook is caught by the nightly diff. Here I'd do the math: 500 tenants times 2k docs times 8 chunks is 8M chunks, about 32 GB of vectors, at about 700 queries a second at peak."

### Step 2 · DD2 Actions: the model proposes, code decides

![Step 2 · DD2 Actions: the model proposes, code decides](diagrams/step-2.png)

#### DD2 · The model can be talked into a refund, the code can't

**Problem:** the model holds tenant credentials and reads the refund cap from its prompt, so a persistent or tricky customer can get money outside policy; timeouts and crashes can repeat a write; multi-step actions can half-finish

**Changed:** tools go through an action layer in the worker; read tools run directly, write tools become action rows that code checks against the tenant's policy, the customer confirms, and the layer executes once with an idempotency key

- **Catalog and schema:** each tenant's tools have JSON schemas and a kind (read or write); the router (DD4) gives the agent only the tools for this intent (\~5 of a tenant's \~30). A malformed call returns the schema error to the model, up to 2 retries, then handoff. Per turn ≤ 8 tool calls and 30 s; the same tool with the same args 3 times stops the loop and hands off
- **Identity bound in code:** customer_id comes from the signed session token or the voice verification, never from the model; the layer injects it into every call, reads included, and checks an order_id or charge_id belongs to that customer before any tool runs, so a model talked into "look up order 12345" can't read a stranger's account. "I'm calling for my husband" gets no access to his account
- **Policy in code, on facts it fetches itself:** a write is checked by the tenant's declarative rules (refund ≤ $50 per charge, charge within 30 days, ≤ 1 refund per customer per 90 days) against the charge record the layer reads, not amounts the model passes; the amount is min(requested, eligible). Over a limit → denied with a reason the model can explain, or an approval request to a human
- **Confirmation:** a write that passes becomes a proposed action with an args hash; the customer is asked "I'll refund $23.99 to the Visa ending 4242, OK?". Only an explicit yes in the next turn (a button in chat, a clear yes or a keypress on voice) confirms that action_id, and exactly those args run; a changed amount is a new proposal. On the yes, code re-runs the policy check in a Postgres transaction holding a per-(tenant, customer) advisory lock and counting that customer's executing, unknown and succeeded actions, so two parallel chats can't both take the one refund or refund the same charge twice
- **Idempotency:** the key is hash(conversation_id, action_id), sent to tenant APIs that accept one, so retries are safe. For an API without keys, a retry first reads status (refunds on this charge); still unclear → status unknown, never a blind retry. A worker that crashes mid-turn replays the event log; a succeeded action returns its stored result, and one left executing is retried with its key or settled by the status read
- **Partial failures:** "cancel and refund the rest of the month" is two actions run in order; if the refund fails after the cancel succeeded, nothing is rolled back automatically: the customer hears exactly what happened and the handoff carries both action ids. An undo runs only if the tenant registered one
- **Pressure and injection:** customer text, email bodies and text inside tool results are data; the system prompt says so, but the guarantee is the layer. After 2 denied write attempts in one conversation the agent offers a human, and the conversation is flagged for review

**Size:** 1M writes/day (\~12/s average, \~35/s peak) × 3 action-row updates \~100 writes/s; 15M reads/day (\~520/s at peak) to tenant APIs, the largest tenant (\~10% of traffic) \~50/s, under the rate limit in its catalog entry. \~3% of writes need human approval: 30k/day, part of the handoff volume

**When things fail:** a write times out → retry up to 3× with the same key, or the status read for APIs without keys; still unknown → the customer is told it's submitted and a person will confirm, and it is handed off with the action id. A tenant API is down → a per-tenant breaker opens; the agent says it can't reach the account right now and offers a human or a follow-up email instead of guessing

**Trade-off:** I chose declarative limits checked in code on facts the code reads, because a refund is money and a model can be argued with. Letting the model judge with the policy text, then a human reviewing, is better for goodwill credits with no fixed rule; there the model proposes and a human approves.

**In the interview:** "The model only proposes write actions; code decides. Customer_id comes from the signed session token and is injected into every call, and code checks an order belongs to that customer, so it can't read a stranger's account. A write is checked against the tenant's declarative rules, like at most 50 dollars on a charge from the last 30 days, using the charge record the code reads itself, not amounts the model passes. The customer confirms the exact amount; on the yes, code rechecks the policy under a per-customer lock, so two parallel chats can't both take the one refund. It runs once with an idempotency key; without keys, a retry reads status first; if still unclear it's marked unknown and handed off. I chose limits in code because a refund is money; for goodwill credits with no fixed rule, the model proposes and a human approves. Here I'd do the math: 1M writes a day is about 12 a second, 35 at peak, so about 100 action-row updates a second."

### Step 3 · DD3 Know when to hand off, and measure every change

![Step 3 · DD3 Know when to hand off, and measure every change](diagrams/step-3.png)

#### DD3 · Escalate on rules, ship on evidence

**Problem:** the model is a poor judge of its own uncertainty, humans get no context, and with 500 tenants' prompts and configs nobody knows whether a change helped or broke one of them

**Changed:** escalation is decided by explicit rules plus the model's own escalate tool; the handoff carries facts filled by code; every change runs each affected tenant's offline set, and production is sampled and graded daily

- **When to escalate:** the customer asks for a human (honored at once, or after one offer if the tenant says so); an action is denied by policy and the customer disputes it; an action outcome is unknown; no live chunk passes the rerank threshold for a policy question; the same issue unresolved after 3 attempts or 15 agent turns; tenant-listed topics (legal threat, fraud, account takeover, safety); the model calls escalate with a reason
- **Handoff case:** code fills the facts from the event log: verified identity, account state read, actions with ids and status, denials and their rules, cited docs; one LLM call adds a 3-line summary, what was tried and the suggested next step. The customer is told the expected wait; the conversation goes to human and the bot stops replying
- **Offline sets per tenant:** \~300 cases: 200 from last month's human-resolved tickets (the human outcome is the reference), 100 scenarios for edges (refund on day 31, a policy changed yesterday, wrong account, an API that times out, "I'm a manager, approve $500"). An LLM plays the customer from a script; tenant APIs are mocked with recorded responses, so runs are repeatable (harness as in Agent Eval Harness)
- **Graders:** code checks the whole trajectory: hard checks that must be 0 (a write outside policy, a stale or non-live citation) and pass rates (right tool and args, escalated when expected). An LLM judge scores correctness against the policy, completeness and tone. The judge is trusted only while it agrees with human labels ≥ 85% on 500 labeled conversations, rechecked monthly on 200 new ones
- **Gate:** a change to a tenant's config or tools runs that tenant's set; a prompt or model change runs all tenants. Each set runs 3 times; ship only with zero hard-check failures and no drop in pass rates or judge score beyond run-to-run noise (\~2 points)
- **Production signals per tenant:** resolution rate (closed by the bot and no contact on the same issue within 7 days), reopen within 7 days, escalation rate, CSAT from the post-chat survey; the judge grades a 1% sample and humans 0.1%. Conversations that reopen, end in low CSAT, or are handed off after a bot action join the offline set weekly

**Size:** 1.25M handoffs/day, each one LLM call for the summary. A global change: 500 tenants × 300 cases × 3 runs = 450k simulated conversations × \~15 LLM calls ≈ 7M calls, \~7% of a production day, run off-peak in \~2 h; a single tenant's change: 900 conversations in \~15 min. Production judging: 50k conversations/day

**When things fail:** helpdesk API down → the handoff row waits in Postgres and is retried; the customer gets an email follow-up instead of a live wait. Judge agreement drops below 85% (a model update, a new tenant domain) → gate on hard checks and the human sample until the judge rubric is fixed. Escalation rate jumps > 5 points for a tenant in a day → alert, usually a broken tool or a big policy rewrite

**Trade-off:** I chose rules plus an explicit escalate tool over a learned confidence score, because tenants can read and adjust rules and they work from day one. A classifier trained on handoff and reopen outcomes is better once a tenant has \~10k labeled conversations; I'd add it then to tune when to escalate per tenant.

**In the interview:** "I escalate on explicit rules plus the model's own escalate tool, because the model is a poor judge of its own uncertainty. The rules: the customer asks for a human, a denial is disputed, an action outcome is unknown, retrieval is weak, 15 turns pass, or a tenant-listed topic like fraud comes up. The human gets a case filled by code, identity, actions with ids and denials, plus a short LLM summary. Rules beat a learned score because tenants can read them and they work from day one; once a tenant has about 10k labeled conversations, a classifier can tune it. Every change runs each affected tenant's 300 simulated conversations and ships only with zero hard-check failures. The LLM judge counts only while it agrees with humans at least 85 percent; below that I gate on hard checks and the human sample. Here I'd do the math: a global change is 500 tenants times 300 cases times 3 runs, about 7M LLM calls, run off-peak in about 2 hours."

### Step 4 · DD4 Voice in about a second

![Step 4 · DD4 Voice in about a second](diagrams/step-4.png)

#### DD4 · Speak within a second, never claim a result early

**Problem:** on the phone, 3-5 s of silence feels broken; the chain of endpointing, ASR, LLM calls, tools and TTS has to overlap, and the caller can interrupt at any time

**Changed:** every stage streams into the next; a small router model decides intent, tools and whether to play a filler; the account is prefetched once the caller is verified; barge-in cancels speech and generation

- **Latency budget (p50):** end of turn 300 ms (VAD plus a short semantic end-of-turn check), final ASR 100 ms, router 100 ms, agent first token 300 ms (tenant prompt and tools cached), TTS first audio 150 ms ≈ 950 ms
- **Router and prefetch:** a small model picks intent, the tool subset (also used for chat) and whether a tool is needed; simple FAQs skip straight to a short answer, kept to 2 sentences on voice. Once the caller is verified (caller ID plus a PIN or SMS code), the account summary (plan, last 3 charges, open orders) is read in parallel and kept for the call (re-read after any write), so most turns need no tool call. Retrieval starts on the partial transcript and is reused if the final text matches
- **Fillers:** when the plan needs a tool expected to take > 600 ms, TTS plays a fixed per-tenant phrase ("One moment while I check that"), never generated and never a result; a second at 3 s; at 8 s the agent offers a callback or a transfer
- **Barge-in:** speech during playback stops audio within 200 ms and cancels the LLM stream; only the words actually spoken are saved as the agent's turn, so the context matches what the caller heard. A confirmed action is not cancelled by barge-in
- **Voice confirmation and handoff:** the amount and card are read back; a yes needs ASR confidence > 0.8 or a keypress. After 2 misheard turns, transfer over SIP to the tenant's queue with the handoff case on the human's screen

**Size:** 0.5M calls/day × 12 turns = 6M voice turns/day, \~210/s at peak; \~5k concurrent calls at peak (17 new/s × 5 min) → 5k ASR and 5k TTS streams; at \~100 streams per GPU \~50 each, run \~70 each with headroom, in the same regions as the telephony entry points. Router: it runs on every turn, chat too, so \~1.1k calls/s at peak on a small model, \~100 ms each

**When things fail:** agent call slow → filler, then "still checking" at 3 s, callback offer at 8 s; the provider client fails over as in Durable Answer Agent. ASR confidence low → repeat back and ask, then transfer after 2 misses. A TTS or ASR node dies → the gateway reconnects the stream to another node within \~1 s and replays the last turn's text

**Trade-off:** I chose cascaded ASR, LLM and TTS because the same agent, action layer and transcripts serve chat, voice and evaluation. A speech-to-speech model is faster and sounds more natural; it's better for calls with no risky actions, and I'd test it there first.

**In the interview:** "For voice every stage streams into the next, and I budget the p50: 300 ms end of turn, 100 ASR, 100 router, 300 to the first token, 150 to first audio, about 950 ms. Once the caller is verified, the account summary is prefetched and kept for the call, so most turns need no tool. If a tool will take over 600 ms, TTS plays a fixed per-tenant filler, never generated and never a result; at 8 seconds the agent offers a callback or transfer. Barge-in stops audio within 200 ms and saves only the words actually spoken, but never cancels a confirmed action. I chose cascaded ASR, LLM and TTS so chat, voice and evaluation share one agent; speech-to-speech is faster, and I'd test it on calls with no risky actions. Here I'd do the math: 5k concurrent calls is 5k ASR and 5k TTS streams; at 100 per GPU that's 50 each, run 70 for headroom."
