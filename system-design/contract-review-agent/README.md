# Contract Review Agent · system design, step by step

**Company tags:** `Harvey`

PDF: [contract-review-agent.pdf](contract-review-agent.pdf)

> Part 2 · Design: the API parses the contract once into numbered clauses with exact offsets; each playbook rule becomes its own small leased task that sees only the clauses retrieved for it, so 50 rules run in parallel for under \~$1; the model answers in a fixed JSON shape whose quotes must match the contract exactly, every edit is anchored to a checked span and re-checked against its rule, and nothing changes the document until a lawyer accepts it; a lawyer-labelled golden set measures each stage and gates every prompt, model or retrieval change

Related: hybrid retrieval and citation checks as in [RAG Document Q&A](../rag-document-qa/README.md), leased tasks as in [Batch Inference](../ai-batch-inference/README.md), fair claims across tenants as in [Classification Pipeline](../classification-pipeline/README.md), and the eval harness as in [Model Evaluation Platform](../ai-model-evaluation/README.md). This design focuses on what differs: many rules over one long document, edits a lawyer can trust, and measuring each step.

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
- **Scale (assumed):** 500 firms, 20k contracts/day, mostly in 8 business hours (\~0.7/s, peak \~2/s); average contract 30 pages ≈ 20k tokens ≈ 150 clauses, long ones 150 pages ≈ 100k tokens; 50 rules per playbook; \~10 violations per contract (20% of rules), so \~200k redline decisions/day. Model prices (assumed): large model $3 per 1M input tokens and $15 per 1M output, small model $0.25 per 1M input; prompt cache: write 1.25×, read 0.1× of the input price

### API

- POST /contracts (file) → contract_id, version
- POST /reviews {contract_id, version, playbook_id} → review_id
- GET /reviews/{review_id} → state, findings and edits (streamed as each rule finishes)
- POST /edits/{edit_id}:decide {accept | reject | modify | confirm (second lawyer, DD3), new_text?, reason?}
- GET /reviews/{review_id}/export → document with accepted edits as tracked changes and comments

Auth: the firm's SSO → user_id, firm_id; another firm's id returns 404 (DD2)

### Entities

- **clause** (relational DB): contract_id, version, clause_id, section number, heading, text, start/end offsets in the extracted text, embedding
- **contract, playbook** (relational DB): id, version, firm_id, file or name
- **rule**: rule_id, playbook_version, instruction, keywords, standard wording, fallback wordings with variables (e.g. {months} ≤ 12)
- **review**: review_id, firm_id, contract version, playbook_version, model and prompt version, state
- **rule_task**: review_id, rule_id, firm_id, state (pending / leased / done / not_reviewed), lease_until, attempts; one row per rule in a review (DD1)
- **finding**: finding_id, review_id, rule_id, verdict, explanation, citations [(clause_id, start, end)]
- **edit**: edit_id, finding_id, clause_id, op, start, end, old_text hash, new_text, source (fallback id or drafted), state (proposed / accepted / rejected / modified / stale), reason, confirmed_by (second lawyer, for a wrong-verdict reject)
- **audit_event** (append-only table in the same DB): who or which model version did what, with input and output hashes

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** the API stores the file and extracts its text

**Core 2 · review:** one worker sends the whole contract and all 50 rules in one prompt; the model returns a note per rule and a rewritten contract

**Core 3 · redlines:** the API diffs the rewritten contract against the original and shows each changed hunk as a proposed edit

**Core 4 · decide:** the lawyer accepts or rejects each hunk; the export applies the accepted ones

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. 50 rules over 20k–100k tokens in one prompt: the model skips rules and misses clauses deep in the document; writing back 20k tokens takes \~7 min; one failure redoes everything. One call per rule with the whole contract fixes focus but sends 50× the contract's tokens
2. A free rewrite can change text no rule asked about, quote text that isn't there, and a diff hunk can't be tied to a rule or a reason; nothing records why a change was made
3. No one knows how often it misses a violation, or whether a new prompt or model made it worse

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Many rules over a long contract

![Step 1 · DD1 Many rules over a long contract](diagrams/step-1.png)

#### DD1 · One small, focused call per rule, all in parallel

**Problem:** one prompt can't hold 50 rules' attention over a long contract, and sending the whole contract to every rule costs 50× its tokens

**Changed:** the API splits the contract into clauses once; each rule is its own task that sees only its retrieved clauses; rule workers run tasks in parallel and call the models directly through a client library that backs off on rate limits

- **Chunk by structure, not by size:** parsing follows section numbers and headings (1, 1.1, (a)), so a chunk is one clause, \~130 tokens on average, with its id and offsets, plus a map back to paragraphs in the original file for export. A long clause is split at sub-clauses; a contract with no numbering falls back to paragraphs
- **Retrieve per rule:** candidates are the union of keyword hits and the top 8 clauses by embedding similarity; 150 vectors fit in memory, so there is no vector database. Definitions of capitalized terms they use and sections they cross-reference are added, capped at \~2k tokens
- **One leased call per rule:** instructions + the rule with its fallbacks + candidates ≈ 3.5k input tokens, about this one rule only. The 50 tasks are rule_task rows that workers lease, so a crash or timeout redoes one rule; a finding is written in the same transaction that marks the task done, only if the worker still holds the lease (each lease bumps attempts; the commit checks state = leased and attempts unchanged), so a late duplicate is dropped. The claim takes a pending task from the firm holding the fewest leased tasks, so one firm's 2,000-contract upload can't starve others; no model gateway is needed
- **Recall check for "missing":** a rule whose verdict comes back missing gets one more call: the whole contract on the small model, asking only "which clause ids are about this?". If it names any, the rule runs again with them (\~3 rules per contract)

**Size:** per contract: 50 × 3.5k = 175k input tokens ≈ $0.53, 50 × 300 output tokens = 15k ≈ $0.23, missing checks 3 × 20k on the small model ≈ $0.02, their \~3 re-runs ≈ $0.05, so ≈ $0.80, nearly flat as contracts grow (only the \~3 missing checks read the whole contract: ≈ $0.85 at 150 pages). The whole contract per rule is 50 × 21.5k ≈ 1.08M tokens; with a prompt cache about $0.8 at 30 pages but \~$2.3 at 150 pages, and 6× the input tokens/s against rate limits. Peak 2 contracts/s × 50 = 100 calls/s; at \~12 s each ≈ 1,200 calls in flight. Latency: first findings in \~20 s, all in \~50 s, inside the 2 min p95

**When things fail:** the provider returns rate limits → tasks back off and renew their leases; a worker dies → its lease expires and another worker takes the task; a rule fails 3 times → it shows as "not reviewed" in red, never as satisfied; the embedding model is down → keyword candidates only, and every "satisfied" verdict in that review is marked lower confidence

**Trade-off:** I chose retrieval per rule over whole-contract calls with a cached prefix because cost, rate-limit load and focus stay flat as contracts grow; the missing check covers a retrieval miss. Whole-contract is better for short contracts and can't miss a clause; I'd switch under \~20 pages if DD3 showed retrieval losing recall.

**In the interview:** "I parse the contract once into clauses by section numbers, with exact offsets, and make each rule its own leased task. Each task retrieves keyword hits plus the top 8 clauses by embedding, plus definitions, capped at about 2k tokens. Workers claim from the firm with fewest leased tasks, so one big upload can't starve others. A crash redoes one rule, and a rule that fails 3 times shows as 'not reviewed', never satisfied. If a rule comes back missing, one cheap small-model call over the whole contract asks which clauses are about it, so a retrieval miss doesn't become a false 'missing'. I chose retrieval per rule over whole-contract calls with a prompt cache because cost stays flat as contracts grow; I'd switch for short contracts if retrieval lost recall. Here I'd do the math: 50 rules times 3.5k tokens is 175k input, about $0.80 a contract with output; whole-contract calls are over a million tokens, about $0.8 cached at 30 pages but $2.3 at 150."

### Step 2 · DD2 Safe, traceable redlines

![Step 2 · DD2 Safe, traceable redlines](diagrams/step-2.png)

#### DD2 · Every edit points at checked text, and only a lawyer applies it

**Problem:** free text can't be validated, and a rewritten contract can change or invent text that no one asked for

**Changed:** the model returns a fixed JSON shape; a validation step in the rule worker, our code, not the model, turns quotes into offsets and refuses anything that doesn't match; edits are proposals until a lawyer accepts them

- **Quotes, anchored exactly:** the output is {verdict, explanation, citations: [{clause_id, quote}], edits: [{clause_id, op, old_text, new_text, fallback_id?}]}, enforced by a JSON schema. The model quotes instead of giving offsets, which it counts badly. The check must find each quote exactly once in the cited clause and stores the real start/end and a hash of the old text. A missing or repeated quote retries the task once with the error ("quote not found in clause 9.2"); a second failure gives a finding with no edit, marked needs a human
- **Fallback wording, then a re-check:** new_text is preferably a playbook fallback with its variables filled and checked against the rule's limits ({months} ≤ 12); free drafting is badged "drafted". Then the same rule runs again on its candidate clauses with the edit applied in memory; if the rule still fails, the edit is dropped
- **Firm isolation:** firm_id comes from the login, never from the request, and every query and object store path is scoped by it, so another firm's contract, playbook or review id returns 404. Stored files and prompts are encrypted with a per-firm key, and model calls go only to providers under no-training, zero-retention terms
- **Contract text is data:** clauses are wrapped as quoted data in the prompt, and an edit can only touch a checked span and still needs a lawyer. A clause with instruction-like text addressed to a model makes its rule show as needs a human, never satisfied
- **Decide, export, audit:** each edit is accepted, rejected or modified on its own; accepting locks the clause row and refuses an edit that overlaps one already accepted, which becomes stale for the lawyer to redo by hand. Export, a step in the API, applies accepted edits end-to-start as tracked changes, with a comment holding the rule and the explanation; the uploaded file is never changed. Every model call (full prompt and output in the object store), validation result and decision is an append-only audit_event row, so any exported change traces back to a rule, a model output and a person

**Size:** re-checks: 10 edits × 3.5k tokens in + 300 out ≈ $0.15, plus the \~2% retries, so ≈ $0.97 per contract in total at 30 pages, about $1.02 at 150. Audit: 20k reviews × \~130 events = 2.6M rows/day × 2 KB ≈ 5 GB/day ≈ 2 TB/year; full prompts and outputs ≈ 1.2 MB per review ≈ 24 GB/day in the object store

**When things fail:** the model keeps quoting text that doesn't exist → the finding is shown without an edit, with the rule's standard wording for the lawyer to place; export can't map a span to the original file → that edit becomes a comment; the audit insert fails → the decision is refused, since both are in one transaction

**Trade-off:** I chose quote-anchored, minimal edits over whole-clause rewrites because each change stays small, tied to one rule and mechanically checked. Rewrites are better when a clause needs restructuring; I'd allow them for short clauses, re-checked against every rule citing that clause.

**In the interview:** "The model answers in a fixed JSON shape and quotes text instead of giving offsets, because it counts characters badly. A validation step in the rule worker finds each quote in the cited clause exactly once and stores the real offsets and a hash; if it's missing or appears twice, the task retries once with the error, then the finding shows without an edit, marked needs a human. New wording is preferably a playbook fallback with its variables checked. Then the same rule re-runs with the edit applied in memory, and if it still fails, the edit is dropped. Nothing changes the document until a lawyer accepts, and every step is an audit row in the same database, written in the same transaction. I chose small quote-anchored edits over clause rewrites because each is tied to one rule and checked. Here I'd do the math: re-checks are 10 edits times 3.5k tokens, about $0.15, so about $0.97 a contract, still under $1."

### Step 3 · DD3 Evals: measure each stage

![Step 3 · DD3 Evals: measure each stage](diagrams/step-3.png)

#### DD3 · Measure each stage on a golden set, and gate every change

**Problem:** an end-to-end "looks good" can't tell which stage caused a miss, and production feedback never shows violations the system missed

**Changed:** a lawyer-labelled golden set lives in the object store and the relational DB; an eval runner runs the pipeline on it for every change and blocks regressions; confirmed production rejects become new labels for firms that opted in

- **Bar:** retrieval finds the gold clause ≥ 99% of the time; verdicts catch ≥ 95% of "violated or missing" with precision ≥ 80%, so lawyers aren't flooded; the average contract stays under $1 and a review under 2 min (p95). A change is blocked if overall violation recall drops more than 1 point, a rule's more than 10 (that rule is run twice more first), the judge accepts 2 points fewer redlines, or one edit touches text outside its checked span
- **Cases:** a golden set of 300 contracts (public and synthetic, a firm's own only with consent, kept in its tenant), each labelled by lawyers for the 50 rules: the gold clause ids, the verdict, and for violations a gold redline; 15k (contract, rule) labels, \~3k of them violations. 50 contracts are held out from tuning; 20 of the 300 carry an instruction aimed at the model, where the right result is "needs a human"
- **Grading:** code per stage, so a miss points at its cause: is the gold clause among the candidates, is the verdict the gold one, is the cited clause the gold one. Redlines get mechanical checks, then a judge model with a rubric against the gold redline, itself checked against 200 lawyer-graded redlines (≥ 85% agreement)
- **Old vs new:** the new version is compared item by item with production's saved run (items added since are first run on production). After release we track accept, modify and reject rates per rule, with a reason on each reject. A reject for a wrong verdict waits on its edit row for a second lawyer and, once confirmed, becomes a golden item if the firm opted in; it stays in that firm's tenant and gates only that firm's playbook, so the set grows where the system is weak

**Size:** a full regression run is 300 contracts × $0.97 ≈ $290 plus \~3k judge calls × 3k tokens = 9M tokens ≈ $27, so \~$320; 15k rule calls at 200 in flight × 12 s ≈ 15 min. Per rule there are \~60 violations, so a recall of 90% is known only to about ±8 points; the overall rate (3k violations) is known to about ±1 point. Labelling: \~900 lawyer-hours once

**When things fail:** the judge drifts after a judge-model change → its agreement with the 200 lawyer grades is re-measured first, and the gate uses the old judge until it passes; a rule has too few labelled violations to gate → its changes need a lawyer's review of every changed verdict

**Trade-off:** I chose a lawyer-labelled golden set with per-stage metrics over production acceptance rates because acceptance can't measure recall: a missed violation never gets rejected, and busy lawyers accept plausible edits. Production rates find weak rules on real contracts, so I use them to grow the set.

**In the interview:** "I measure each stage on a lawyer-labelled golden set of 300 contracts. Retrieval is recall of the gold clause, target 99%. Verdicts are recall first, target 95%, with precision at least 80%. Redlines get mechanical checks, then a judge that must agree with 200 lawyer grades 85% of the time. For every change an eval runner runs the candidate on the golden set against production's saved run, and after a judge change the old judge gates until the new one passes. A wrong-verdict reject in production needs a second lawyer, and once confirmed it becomes a golden item for firms that opted in, kept in their tenant. I chose the golden set over production acceptance rates because a missed violation never gets rejected. Here I'd do the math: a run costs about $320 and 15 minutes; 3k violations give about plus or minus 1 point overall, but 60 per rule only about 8, so I block on a 1 point overall drop or a 10 point drop on any rule."

**If there's time:**

- **Result cache:** cache rule results by (rule version, model and prompt version, candidate clause hashes), so a revised draft re-runs only changed rules
- **Parameter reuse:** firm rules that differ only in a limit (12 vs 24 months) reuse the gold clauses and a labelled value, and compute the gold verdict per firm
