# Contract Review Agent · system design, step by step

**Company tags:** `Harvey`

PDF: [contract-review-agent.pdf](contract-review-agent.pdf)

> Part 2 · Design: the contract is parsed once into numbered clauses with exact offsets; each playbook rule becomes its own small task that sees only the clauses retrieved for it, so 50 rules run in parallel for under \~$1; the model answers in a fixed JSON shape whose quotes must match the contract exactly, every edit is anchored to a checked span and re-checked against its rule, and nothing changes the document until a lawyer accepts it; a lawyer-labelled golden set measures each stage and gates every prompt, model or retrieval change

Related: hybrid retrieval and citation checks as in [RAG Document Q&A](../rag-document-qa/README.md), leased tasks as in [Batch Inference](../ai-batch-inference/README.md), per-tenant token quotas as in [LLM API Gateway](../llm-api-gateway/README.md), and the eval harness as in [Model Evaluation Platform](../ai-model-evaluation/README.md). This design focuses on what differs: many rules over one long document, edits a lawyer can trust, and measuring each step.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A lawyer uploads a contract and picks the firm's playbook (\~50 rules, each with a standard position and approved fallback wording)
2. For each rule the system finds the relevant clauses and decides: satisfied, violated, missing, or needs a human, with an explanation that cites the exact contract text
3. For each violation it proposes a redline (a delete, replace or insert on an exact span) with its reason
4. The lawyer accepts, rejects or edits each redline; the export contains the accepted ones as tracked changes

Below the line: negotiating with the counterparty, drafting contracts from scratch, scanned documents (assume text can be extracted), editing the playbook itself (assume a versioned rule list), training models

### Non-functional requirements

- **Safe and traceable:** every finding cites text that exists in the contract; an edit touches only the span it names; nothing is applied without a lawyer; every step is in an audit log
- **High recall:** missing a bad clause is worse than a false flag; a rule that could not run shows as "not reviewed", never as "satisfied"
- **Fast and cheap enough:** results in \~2 min at p95, first findings in \~30 s; under \~$1 of model calls per contract
- **Confidential:** each firm's contracts and playbooks are isolated and never used to train models
- **Scale (assumed):** 500 firms, 20k contracts/day, mostly in 8 business hours (\~0.7/s, peak \~2/s); average contract 30 pages ≈ 20k tokens ≈ 150 clauses, long ones 150 pages ≈ 100k tokens; 50 rules per playbook; \~10 violations per contract (20% of rules), so \~200k redline decisions/day. Model prices (assumed): large model $3 per 1M input tokens and $15 per 1M output, small model $0.25 per 1M input

### API

- POST /contracts (file) → contract_id, version
- POST /reviews {contract_id, version, playbook_id} → review_id
- GET /reviews/{review_id} → state, findings and edits (streamed as each rule finishes)
- POST /edits/{edit_id}:decide {accept | reject | modify, new_text?, reason?}
- GET /reviews/{review_id}/export → document with accepted edits as tracked changes and comments

### Entities

- **clause** (relational DB): contract_id, version, clause_id, section number, heading, text, start/end offsets in the extracted text, text hash, embedding
- **rule**: rule_id, playbook_version, instruction, keywords, standard wording, fallback wordings with variables (e.g. {months} ≤ 12), severity
- **review**: review_id, contract version, playbook_version, model and prompt version, state; **rule_task**: review_id, rule_id, state, lease, attempts
- **finding**: review_id, rule_id, verdict, explanation, citations [(clause_id, start, end)]
- **edit**: edit_id, finding_id, clause_id, start, end, old_text hash, new_text, source (fallback id or drafted), state (proposed / accepted / rejected / modified / stale), decided_by, decided_at
- **audit_event** (append-only): who or which model version did what, with input and output hashes

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** the API stores the file and extracts its text

**Core 2 · review:** one worker sends the whole contract and all 50 rules in one prompt; the model returns a note per rule and a rewritten contract

**Core 3 · redlines:** the API diffs the rewritten contract against the original and shows each changed hunk as a proposed edit

**Core 4 · decide:** the lawyer accepts or rejects each hunk; the export applies the accepted ones

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. 50 rules over 20k–100k tokens in one prompt: the model skips rules and misses clauses deep in the document; writing back 20k tokens takes \~7 min; one failure redoes everything. One call per rule with the whole contract fixes focus but sends 50× the contract's tokens
2. A free rewrite can change text no rule asked about, quote text that isn't there, and a diff hunk can't be tied to a rule or a reason; nothing records why a change was made
3. No one knows how often it misses a violation, or whether a new prompt or model made it worse

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Many rules over a long contract

![Step 1 · DD1 Many rules over a long contract](diagrams/step-1.png)

#### DD1 · One small, focused call per rule, all in parallel

**Problem:** one prompt can't hold 50 rules' attention over a long contract, and sending the whole contract to every rule costs 50× its tokens

**Changed:** the contract is split into clauses once; each rule is its own task that sees only the clauses retrieved for it; tasks run in parallel and are retried one by one

- **Chunk by structure, not by size:** the parser follows section numbers and headings (1, 1.1, (a)) so a chunk is one clause, \~130 tokens on average; each clause keeps its id and its offsets in the extracted text, and the parser keeps a map from offsets back to paragraphs in the original file for export (DD2). A clause longer than \~1k tokens is split at sub-clauses. A contract with no numbering falls back to one chunk per paragraph
- **Retrieve per rule:** candidates are the union of keyword hits (each rule lists its terms, e.g. "governing law", "laws of the State of") and the top 8 clauses by embedding similarity to the rule; 150 vectors fit in memory, so there is no vector database. Then the definitions of capitalized terms used in those clauses ("Fees", "Losses") and any section they cross-reference ("subject to Section 9.2") are added, capped at \~2k tokens (\~15 clauses)
- **One call per rule:** instructions (\~1k tokens) + the rule with its fallbacks (\~0.5k) + candidates (\~2k) ≈ 3.5k input; the model answers about this one rule only. The 50 tasks are rows in rule_task; workers lease them (as in Batch Inference), so a crash or timeout redoes one rule; a finding is written in the same transaction that marks the task done, only if the worker still holds the lease, so a late duplicate from an expired lease is dropped; findings stream to the UI as rules finish
- **Recall check for "missing":** a rule that wants a clause the candidates don't contain (e.g. no governing law found) gets one more call: the whole contract on the small model, asking only "which clause ids are about this?". If it names any, the rule runs again with them. This runs for \~3 rules per contract
- **Gateway:** the model gateway holds per-firm token quotas so one firm's 2,000-contract upload can't starve others; it retries rate limits with backoff
- **Cache:** results are cached by (rule version, model and prompt version, candidate clause hashes), so a revised draft re-runs only changed rules; quotes, not offsets, are cached, citing clauses by text hash, which maps to the new draft's clause ids before the validator (DD2) anchors them; results that needed the missing check are not cached

**Size:** per contract: 50 × 3.5k = 175k input tokens ≈ $0.53, 50 × 300 output tokens = 15k ≈ $0.23, missing checks 3 × 20k on the small model ≈ $0.02, their \~3 re-runs ≈ $0.05, so ≈ $0.80, flat as contracts grow. The whole contract per rule is 50 × 21.5k ≈ 1.08M tokens ≈ $3.45 uncached; with a prompt cache (reads at \~10% of input price) about $0.8 at 30 pages but \~$2.3 at 150 pages, and 6× the input tokens/s against rate limits. 20k contracts/day ≈ $16k/day. Peak 2 contracts/s × 50 = 100 calls/s; at \~12 s each ≈ 1,200 calls in flight and \~350k input tokens/s. Latency: first findings in \~20 s (parse and embed \~5 s, parallel calls \~15 s); all findings in \~50 s, the slowest rule adding a missing check, its re-run and the edit re-check, inside the 2 min p95

**When things fail:** the model gateway returns rate limits → tasks back off and their leases are renewed; a worker dies → its lease expires and another worker takes the task; a rule fails 3 times → it shows as "not reviewed" in red, never as satisfied; the embedding model is down → keyword candidates only, and every "satisfied" verdict in that review is marked lower confidence

**Trade-off:** I chose retrieval per rule over whole-contract calls with a cached prefix because cost, rate-limit load and focus stay flat as contracts grow; a retrieval miss is covered by the missing check and DD3's retrieval recall. Whole-contract is better for short contracts and can't miss a clause; I'd switch under \~20 pages if DD3 showed retrieval losing recall.

**In the interview:** "I parse the contract once into clauses by section numbers, about 130 tokens each, with exact offsets, and make each rule its own leased task. Each task retrieves its clauses by keyword hits plus the top 8 by embedding, plus definitions and cross-references, capped at about 2k tokens. A crash redoes one rule, and a rule that fails 3 times shows as 'not reviewed', never satisfied. If the candidates lack the clause a rule needs, I run one cheap whole-contract call on the small model asking which clauses are about it, so a retrieval miss doesn't become a false 'missing'. I chose retrieval per rule over whole-contract calls with a prompt cache because cost and rate-limit load stay flat as contracts grow; I'd switch under about 20 pages if retrieval lost recall. Here I'd do the math: 50 rules times 3.5k tokens is 175k input, about $0.80 a contract with output; whole-contract calls are over a million tokens, about $0.8 cached at 30 pages but $2.3 at 150."

### Step 2 · DD2 Safe, traceable redlines

![Step 2 · DD2 Safe, traceable redlines](diagrams/step-2.png)

#### DD2 · Every edit points at checked text, and only a lawyer applies it

**Problem:** free text can't be validated, and a rewritten contract can change or invent text that no one asked for

**Changed:** the model returns a fixed JSON shape; our code, not the model, turns quotes into offsets and refuses anything that doesn't match; edits are proposals until a lawyer accepts them

- **Structured output:** {verdict, explanation, citations: [{clause_id, quote}], edits: [{clause_id, op, old_text, new_text, fallback_id?}]}, enforced by a JSON schema. The model never gives offsets (it counts characters badly); it quotes
- **Exact anchoring:** the validator looks for each quote in the cited clause (after normalizing whitespace and curly quotes) and must find it exactly once; it stores the real start/end and a hash of the old text. A quote that isn't there, or appears twice, fails; the task retries once with the error ("quote not found in clause 9.2"), and a second failure gives a finding with no edit, marked needs a human. An insert (e.g. for a "missing" verdict) has empty old_text and names the clause to insert after; the validator checks that clause exists, else it goes at the end of the document
- **No invented wording:** new_text is preferably a playbook fallback with its variables filled and checked against the rule's limits ({months} ≤ 12); free drafting is allowed but badged "drafted" in the UI. The validator also flags capitalized terms in new_text that the contract never defines
- **Re-check:** the same rule runs again on its candidate clauses (definitions and cross-references included) with the edit applied in memory; if the rule still fails, the edit is dropped. This catches redlines that look right but don't fix the problem
- **Contract text is data:** clauses are wrapped as quoted data in the prompt, so wording planted by the counterparty can't direct the model; even if it does, an edit can only touch a checked span and still needs a lawyer. The worse case is a planted line that pushes a rule to "satisfied", which no lawyer looks at, so the parser flags clauses with instruction-like text addressed to a reviewer or model, and a rule whose candidates include one shows as needs a human, never satisfied
- **Decide and export:** each edit is accepted, rejected or modified on its own; its offsets always refer to the uploaded text. Accepting locks the clause row and refuses an edit that overlaps one already accepted; the overlapping edit becomes stale and its rule re-runs on the clause with the accepted change applied; the validator maps the new quote back to uploaded-text offsets, and a quote that overlaps the accepted change becomes a comment, not an edit. Export applies accepted edits end-to-start as tracked changes, with a comment holding the rule and the explanation; the uploaded file is never changed
- **Audit:** every model call (versions, input and output hashes, full prompt and output in the object store), validation result and lawyer decision is an append-only event, so any change in the export traces back to a rule, a model output and a person

**Size:** re-checks: 10 edits × 3.5k tokens in + 300 out ≈ $0.15, plus the \~2% retries, so ≈ $0.97 per contract in total, under $1. Validation is string matching, microseconds per edit; \~2% of rule outputs need the retry. Audit: 20k reviews × \~130 events (\~65 model calls, 50 validation results carrying the findings and edits, 10 decisions) = 2.6M events/day × 2 KB ≈ 5 GB/day ≈ 2 TB/year; full prompts and outputs ≈ 300k tokens ≈ 1.2 MB per review ≈ 24 GB/day in the object store

**When things fail:** the model keeps quoting text that doesn't exist → the finding is shown without an edit and with the rule's standard wording for the lawyer to place; the exporter can't map a span to the original file's paragraphs → that edit is exported as a comment with the proposed text instead of a tracked change; the audit log is unavailable → decisions are refused rather than recorded without a trace

**Trade-off:** I chose quote-anchored, minimal edits over whole-clause rewrites because each change stays small, tied to one rule and mechanically checked. Rewrites are better when a clause needs restructuring; I'd allow them for short clauses, shown as a word-level diff and re-checked against every rule citing that clause.

**In the interview:** "The model answers in a fixed JSON shape and quotes text instead of giving offsets, because it counts characters badly. My validator finds each quote in the cited clause exactly once and stores the real offsets and a hash; if it's missing or appears twice, the task retries once with the error, then the finding shows without an edit, marked needs a human. New wording is preferably a playbook fallback with its variables checked. Then the same rule re-runs with the edit applied in memory, and if it still fails, the edit is dropped. Nothing changes the document until a lawyer accepts, and every step is an append-only audit event. I chose quote-anchored small edits over whole-clause rewrites because each change is tied to one rule and mechanically checked; I'd allow rewrites for short clauses. Here I'd do the math: re-checks are 10 edits times 3.5k tokens, about $0.15, so about $0.97 a contract, still under $1."

### Step 3 · DD3 Evaluate each component

![Step 3 · DD3 Evaluate each component](diagrams/step-3.png)

#### DD3 · Measure each stage on a golden set, and gate every change

**Problem:** an end-to-end "looks good" can't tell whether a miss came from parsing, retrieval, the verdict or the redline, and production feedback never shows violations the system missed

**Changed:** lawyers label a golden set once per stage; every change runs the same pipeline on it and must not regress per rule; production decisions feed new labels

- **Golden set:** 300 contracts (public filings plus synthetic ones, and a firm's own only with its consent and kept in its tenant), each labelled for the 50 rules: the gold clause ids, the verdict, and for violations a gold redline; 15k (contract, rule) labels, \~3k of them violations. Firm rules that differ only in a parameter (12 vs 24 months) reuse the gold clauses and a labelled value (cap = 18 months), and the gold verdict is computed from it for each firm's limit; a firm's truly new rule gets \~20 labelled contracts at onboarding
- **Retrieval:** recall of the gold clause in the candidate set, target ≥ 99%; no model call beyond embeddings, so it runs on every parser or retrieval change in seconds
- **Verdict:** precision and recall of "violated or missing" per rule; recall first (target ≥ 95%), precision ≥ 80% so lawyers aren't flooded
- **Citations:** exact match is enforced by DD2, so the metric is whether the cited clause is the gold clause
- **Redlines:** mechanical (passes the rule re-check, share of the clause changed, no undefined terms), then a judge model with a rubric compares each redline to the gold one (fixes the issue, changes nothing else, matches the firm's wording); the judge is checked against 200 lawyer-graded redlines and must agree on ≥ 85%
- **Gate:** the candidate and production configs run on the same items, so each rule compares paired results; block if overall violation recall drops more than 1 point or any rule's recall drops more than 10 points; a lawyer looks at each changed verdict before a playbook or prompt change ships
- **Production signals:** accept-as-is, modified and rejected rates per rule, with a reason on each reject (wrong verdict, right verdict but bad edit); a sudden drop alerts. Rejects for a wrong verdict go to a second lawyer and, once confirmed, become golden items, so the set grows where the system is weak

**Size:** a full regression run is 300 contracts × $0.97 ≈ $290 plus \~3k judge calls × 3k tokens = 9M tokens ≈ $27, so \~$320; 15k rule calls at 200 in flight × 12 s ≈ 15 min. Per rule there are \~60 violations, so a recall of 90% is known only to about ±8 points; hence the looser per-rule gate and the tight overall one (3k violations, about ±1 point). Labelling: \~3 lawyer-hours per contract (50 verdicts with gold clauses, \~10 gold redlines) ≈ 900 hours once, then a few confirmations a day

**When things fail:** the judge drifts after a judge-model change → its agreement with the 200 lawyer grades is re-measured first, and the gate uses the old judge until it passes; a rule has too few labelled violations to gate → its changes need a lawyer's review of every changed verdict

**Trade-off:** I chose a lawyer-labelled golden set with per-stage metrics over production acceptance rates because acceptance can't measure recall: a missed violation never gets rejected, and busy lawyers accept plausible edits. Production rates are better for finding weak rules on real contracts; I use them to grow the golden set, and would gate on them only if they tracked golden recall.

**In the interview:** "I measure each stage on a lawyer-labelled golden set of 300 contracts, each labelled for all 50 rules with gold clauses, verdicts and gold redlines. Retrieval is recall of the gold clause, target 99%. Verdicts are recall first, target 95%, with precision at least 80%. Redlines go through mechanical checks, then a judge model that must agree with 200 lawyer grades at least 85% of the time. Every change runs candidate and production on the same items, and confirmed wrong-verdict rejects from production become new golden items. I chose the golden set over production acceptance rates because a missed violation never gets rejected; I use production rates to grow the set, and would gate on them only if they tracked golden recall. Here I'd do the math: a run costs about $320 and 15 minutes; 3k violations give about plus or minus 1 point overall, but 60 per rule only about 8, so I block on a 1 point overall drop or a 10 point drop on any rule."
