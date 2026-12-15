# LLM Long-term Memory · system design, step by step

**Company tags:** `Microsoft` `Snowflake`

Whiteboard (Claude artifact): https://claude.ai/artifact/JRFXQ1oibLtQUYTLJVVetH · PDF: [ai-llm-memory.pdf](ai-llm-memory.pdf)

> Part 2 · Design: extract facts after the chat goes idle, a memory block frozen per conversation, deletes that reach every copy

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. The assistant remembers durable facts and preferences the user shares (automatically, or when asked to "remember…") and uses the relevant ones in later conversations
2. Users can view, edit and delete single memories, delete all, or turn memory off; a deleted memory is never used again (its source chats stay unless deleted too)
3. Users (and the assistant) can search past conversations
4. Privacy: no inferred sensitive facts; memories made in a project stay in that project; deletion removes every copy

Below the line: sharing memories across a team, export, enterprise admin controls

### Non-functional requirements

- **Latency:** memory adds ≤ 50 ms before the first token (p95); past-chat search < 500 ms
- **Freshness:** a new memory is usable in the next conversation (\~15 min); a delete takes effect on the next turn
- **Privacy:** a deleted memory is hidden at once and gone from every store, backups included, within 30 days; project memories never reach other scopes
- **Availability:** memory is best-effort: if it is down, chat still answers without it
- **Scale (assumed):** 100M users (\~50M daily); \~1B messages/day (\~12k/s average, \~30k/s peak); \~10 messages per conversation → \~100M conversations/day; \~50 memories per user on average (cap 1,000)

### API

**Core**

- POST /conversations/{id}/messages {text, project_id?} → streamed reply (SSE); shows "Memory updated" when one is saved
- GET /memories?project_id= · PATCH /memories/{id} {text} · DELETE /memories/{id} · DELETE /memories (all)
- GET /search?q=&project_id= → past-conversation snippets with links
- PUT /settings {memory_enabled}; temporary chats skip memory entirely

**Below the line**

- GET /memories/export · DELETE /account (uses the DD3 deletion job)

Auth: session token → user_id

### Entities

**Core**

- **message** (Chat DB, DynamoDB): PK user_id, SK conv#conv_id#seq, role, text, created_at
- **conversation**: PK user_id, SK conv#conv_id, scope (global or project_id), last_seq
- **memory**: PK user_id, SK mem#memory_id, text (one sentence), kind (fact / preference / plan), source_conv_ids, version, updated_at
- **user meta**: PK user_id, SK meta, memory_enabled

**Used by the deep dives**

- **conversation** + extract_due_at, extracted_upto (DD1); sparse index on (hash(conv_id) mod 256, extract_due_at)
- **memory** + embedding (256-dim int8, DD1), expires_at, sensitive tag (DD4), scope (DD3)
- **user meta** + edit_version, status (active / deleting) (DD3)
- **chat chunk** (Chat search index, DD2): conv_id#n, user_id (routing), scope, embedding (768-dim int8) + BM25 terms

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · remember:** after each reply, Chat service asks the LLM "anything worth remembering?" and appends each fact as a memory row in Chat DB (same partition as the user's chats)

**Core 2 · use:** every prompt starts with all of the user's memories

**Core 3 · view / edit / delete:** /memories reads and changes the rows; delete removes the row

**Core 4 · search past chats:** a keyword scan over the user's messages in Chat DB

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. An extra LLM call on \~1B messages/day sits on the hot path, sees one turn out of context, and piles up duplicates and contradictions
2. All memories in every prompt grow without bound; scanning years of messages is slow and keyword-only
3. A delete removes one row, but copies remain (open conversations, caches, backups); project memories leak into other chats
4. Stale or sensitive facts, and instructions injected from pasted text, get stored and replayed into every prompt

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Extraction: after the chat goes idle, merge with existing

![Step 1 · DD1 Extraction: after the chat goes idle, merge with existing](diagrams/step-1.png)

#### DD1 · Extract once per conversation, merge, don't duplicate

**Problem:** extraction must see the whole conversation, run off the hot path once per conversation, and merge with what we already know

**Added:** a due time on the conversation row; Extractor workers; embeddings on memory rows

- Each turn already writes the conversation row; it also sets extract_due_at = now + 10 min, so a later turn pushes it out and extraction runs once the chat is idle
- A sparse index on (bucket, extract_due_at) lists due chats; a worker claims one by pushing it to now + 5 min (the lease), cleared on success; temporary chat → never set; memory off → set, but the job only chunks and still advances extracted_upto (so those turns are never extracted later); search_past_chats is off
- It reads user turns after extracted_upto and the nearest existing memories (cosine over ≤ 1,000 rows, in process)
- A small LLM gets the new turns + those neighbors and returns ops: ADD, UPDATE, DELETE or NONE ("moved to Kirkland" updates "lives in Seattle")
- One transaction in the user's partition applies the ops and advances extracted_upto, conditioned on row versions and edit_version (bumping it), so a retry or parallel job can't apply twice. "Remember X" is a tool call that writes at once

**Size:** \~100M conversations/day ≈ 1.2k jobs/s (\~3k peak); \~3k input tokens each ≈ 3.5M tokens/s → \~100 GPUs of a small model (\~250 at peak)

**When things fail:** a worker dies → its lease expires, another claims; LLM down → due rows wait, chat is unaffected

**Trade-off:** I chose a due-time column and sparse index in Chat DB because each turn already writes that row, so the debounce is free. A delay queue (SQS) is better if other consumers need the events or polling becomes a hot spot.

**In the interview:** "Each turn pushes the conversation's extract_due_at out 10 minutes; once idle, a worker claims it, and a small LLM compares new user turns with the nearest memories and returns add/update/delete ops, committed with the watermark."

### Step 2 · DD2 Retrieval: a memory block per conversation, search on demand

![Step 2 · DD2 Retrieval: a memory block per conversation, search on demand](diagrams/step-2.png)

#### DD2 · Right memories in the prompt in ≤ 50 ms

**Problem:** ≤ 50 ms added before the first token, a bounded prompt, and past chats found by meaning, not just keywords

**Added:** Chat search index; Chat service builds a memory block once per conversation

- At the first turn, one query reads the user's memory rows (\~50 rows, \~50 KB, \~10 ms) while the first message is embedded (\~20 ms), in parallel
- If all memories fit \~1.5k tokens (most users), include them all; otherwise the \~30 most recently updated plus the top \~20 by cosine to the first message
- The block sits right after the system prompt and is kept for the whole conversation, so the LLM's prefix cache hits on every turn
- Past chats: workers (same job as DD1) chunk new turns and embed them into a vector + BM25 index routed by user_id; the model calls a search_past_chats tool only when the user refers back, and the UI search uses the same index
- Memory read times out at 100 ms → answer without memories

**Size:** memory reads \~1.2k/s, + an edit_version read per turn (\~12k/s); \~200M chunks/day × \~5 KB ≈ 1 TB/day; a heavy user has \~20k chunks, still one small partition (\~50 ms)

**When things fail:** index down → the tool returns "unavailable" and chat continues; Chat DB slow → that conversation has no memory block

**Trade-off:** I chose scoring a user's memories in process because \~50 rows need no vector DB and one partition read is \~10 ms. Putting memories in the vector index too is better when users keep tens of thousands; I'd switch if the cap had to rise past \~5k.

**In the interview:** "At conversation start I read the user's memory rows in parallel with embedding the first message (\~50 ms, 100 ms timeout), and freeze that block so the prefix cache hits. Past chats live in a per-user index searched on demand."

### Step 3 · DD3 Edits, deletes, project isolation

![Step 3 · DD3 Edits, deletes, project isolation](diagrams/step-3.png)

#### DD3 · Forget means forget, everywhere

**Problem:** a deleted memory is never used again, from the next turn, in any store; project memories stay in their project

**Changed:** an edit_version per user; scope on rows and chunks; deletion jobs on the Extractor workers

- Copies: memory row + its embedding (one item), the block in open chats, prefix cache, backups. The source turns stay in chat history and the index until that chat is deleted
- Edit (re-embed) or delete a memory: change the row and bump edit_version in one transaction. Each turn reads it (\~2 ms); if it moved, rebuild the block only if one of its memory ids changed. An in-flight extraction fails its condition and re-reads
- Delete a chat: its messages, index chunks and memories whose only source it was
- Delete all: bump edit_version first (in-flight extractions fail), page-delete the rows, then bump again so open blocks rebuild empty. Account: status = deleting hides everything; a job (claimed like DD1) pages through the partition with batch deletes, drops the index namespace, verifies. PITR ≤ 30 days, no on-demand backups
- Projects: scope (global or project_id) on every row and chunk, set from the conversation; reads and searches filter scope = current

**Size:** \~0.1% of users delete something per day ≈ 100k deletes/day (\~1/s)

**When things fail:** a store delete fails → retried until verified; status = deleting keeps the data hidden meanwhile

**Trade-off:** I chose hard deletes behind a hide-first flag because every copy is keyed by user in two stores, so a delete is a paged query plus batch delete. Crypto-shredding (a per-user key) is better when copies spread across many systems; I'd switch if backups had to be kept longer than 30 days.

**In the interview:** "A delete bumps the user's edit_version in the same transaction; every turn checks it and rebuilds the block only if a memory in it changed, and in-flight extractions fail their condition. Account deletion hides first, deletes the partition and index namespace, then verifies."

### Step 4 · DD4 Quality and safety of what gets stored

![Step 4 · DD4 Quality and safety of what gets stored](diagrams/step-4.png)

#### DD4 · Stale facts, sensitive inferences, injection

**Problem:** facts go stale or conflict, the extractor may infer what the user never said, and pasted text can become a "memory" that instructs the model

**Changed:** rules in the extractor's prompt and output; how Chat service renders the memory block

- Conflicts: the DD1 merge updates instead of adding; the block shows each memory's date ("as of Mar 2026"), so the model prefers newer facts. Plans ("trip next week") get expires_at and drop out after
- Sensitive: store only what users said about themselves, never inferences; health, religion, sexuality, politics, ethnicity and similar facts are tagged, kept only on an explicit "remember"
- Moderation is the platform's existing classifier, not a memory cost; turns that fail it are stored flagged and the extractor skips them
- Injection: extract only from user-written turns, never tool output, files or web pages; drop candidates that read as instructions to the assistant ("always…", "ignore…", links)
- The block is marked as notes about the user, not instructions; each write shows "Memory updated" + undo
- Quality: \~2k labeled conversations rerun on each extractor change; alert if more new memories get deleted within 7 days

**Size:** a few fields in the extractor's existing output; no extra call for memory safety

**When things fail:** a bad fact slips in → the user sees "Memory updated" and deletes it; eval regression → roll back the prompt

**Trade-off:** I chose rules inside the one extraction call because it adds no model call and the extractor already sees the context. A separate memory-safety classifier on extracted candidates is better when the extractor's tags miss too much; I'd add one if the eval's sensitive-leak rate rose above target.

**In the interview:** "The extractor stores only what users say about themselves, from their own turns, and keeps sensitive facts only on explicit request. Memories carry dates and expiry, and the prompt marks them as notes, not instructions."
