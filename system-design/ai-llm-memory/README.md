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

- POST /conversations/{id}/messages {text, project_id?} → streamed reply (SSE); shows "Memory updated" when "remember X" saves one (extracted ones: DD4)
- GET /memories?project_id= · PATCH /memories/{id} {text} · DELETE /memories/{id} · DELETE /memories (all) · DELETE /conversations/{id} (DD3)
- GET /search?q=&project_id= → past-conversation snippets with links · GET /conversations/{id} → its messages and notes (DD4)
- PUT /settings {memory_enabled}; temporary chats skip memory entirely

**Below the line**

- GET /memories/export · DELETE /account (uses the DD3 deletion job)

Auth: session token → user_id

### Entities

**Core**

- **message** (Chat DB, DynamoDB): PK user_id, SK conv#conv_id#seq, role, text, created_at
- **conversation**: PK user_id, SK conv#conv_id, scope (global or project_id), last_seq, block_refs [(memory_id, version)] (DD2)
- **memory**: PK user_id, SK mem#memory_id, text (one sentence), source_conv_ids, version, updated_at
- **user meta**: PK user_id, SK meta, memory_enabled

**Used by the deep dives**

- **conversation** + extract_due_at, extracted_upto (DD1), notes [memory_id] (DD4), status (active / deleting) (DD3); sparse index on (hash(conv_id) mod 256, extract_due_at)
- **memory** + embedding (256-dim int8, DD1), expires_at, sensitive tag (DD4), scope (DD3)
- **user meta** + edit_version, edited_at (the user's last memory edit or delete), status (active / deleting) (DD3)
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
5. Nobody knows how many saved memories are wrong

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed components get an orange outline

### Step 1 · DD1 Extraction: after the chat goes idle, merge with existing

![Step 1 · DD1 Extraction: after the chat goes idle, merge with existing](diagrams/step-1.png)

#### DD1 · Extract once per conversation, merge, don't duplicate

**Problem:** extraction must see the whole conversation, run off the hot path once per conversation, and merge with what we already know

**Added:** a due time on the conversation row; Extractor workers; embeddings on memory rows

- Each turn already writes the conversation row; it also sets extract_due_at = now + 10 min, so a later turn pushes it out and extraction runs once the chat is idle
- A sparse index on (bucket, extract_due_at) lists due chats; a worker claims one by pushing it to now + 5 min (the lease) and on success clears it only if it still equals that lease value, so a turn that arrived mid-job keeps its new due time; temporary chat → never set; memory off → the job only chunks (DD2) and advances extracted_upto
- It reads the turns after extracted_upto (and, for facts, after edited_at, DD3; assistant turns as context only, so 'yes' or 'no, Tuesdays' keeps its meaning; facts come only from user turns) and the nearest existing memories (cosine over ≤ 1,000 rows, in process)
- A small LLM gets the new turns + those neighbors and returns ops: ADD, UPDATE, DELETE or NONE ("moved to Kirkland" updates "lives in Seattle")
- One transaction in the user's partition applies the ops and advances extracted_upto, conditioned on row versions and edit_version (bumping it), so a retry or parallel job can't apply twice. "Remember X" is a tool call that writes at once

**Size:** \~100M conversations/day ≈ 1.2k jobs/s (\~3k peak); \~3k input tokens each ≈ 3.5M tokens/s → \~100 GPUs of a small model (\~250 at peak)

**When things fail:** a worker dies → its lease expires, another claims; LLM down → due rows wait, chat is unaffected

**Trade-off:** I chose a due-time column and sparse index in Chat DB because each turn already writes that row, so the debounce is free. A delay queue (SQS) is better if other consumers need the events or polling becomes a hot spot.

**In the interview:** "I take extraction off the hot path. Each turn already writes the conversation row, so it also sets extract_due_at to now plus 10 minutes; later turns push it out, so extraction runs once the chat is idle. A worker claims a due chat by pushing the due time 5 minutes out as a lease, and clears it only if it still holds that lease, so a turn that arrived mid-job isn't lost. It reads the turns after extracted_upto, using assistant turns only as context, plus the nearest existing memories, and a small LLM returns add, update, delete or none. One transaction applies the ops and advances the watermark, conditioned on row versions, so a retry can't apply twice. If a worker dies, its lease expires. I'd use SQS if other consumers needed the events. Here I'd do the math: 100M conversations a day is about 1.2k jobs a second, 3k at peak; at 3k tokens each that's 3.5M tokens a second, about 100 GPUs of a small model."

### Step 2 · DD2 Retrieval: a memory block per conversation, search on demand

![Step 2 · DD2 Retrieval: a memory block per conversation, search on demand](diagrams/step-2.png)

#### DD2 · Right memories in the prompt in ≤ 50 ms

**Problem:** ≤ 50 ms added before the first token, a bounded prompt, and past chats found by meaning, not just keywords

**Added:** Chat search index; Chat service builds a memory block once per conversation

- At the first turn, one query reads the user's memory rows (\~50 rows, \~50 KB, \~10 ms) while the first message is embedded (\~20 ms), in parallel
- If all memories fit \~1.5k tokens (most users), include them all; otherwise the \~30 most recently updated plus the top \~20 by cosine to the first message
- What is frozen is the list of (memory_id, version), saved on the conversation row, never the text. Any Chat service host renders the block from the memory rows (the same one-partition Query as the first turn, \~10 ms, in parallel with the history read, or a short host cache keyed by user and edit_version); the same rows give the same bytes. So there is no second copy of a memory for a delete to miss
- The block sits right after the system prompt and is kept for the whole conversation, so the LLM's prefix cache hits on every turn
- Past chats: workers (same job as DD1) chunk new turns and embed them into a vector + BM25 index routed by user_id; the model calls a search_past_chats tool only when the user refers back, and the UI search uses the same index
- Memory read times out at 100 ms → answer without memories

**Size:** memory rows (one \~50 KB Query) and edit_version read once per turn, \~12k/s each ≈ 600 MB/s, \~150k read units/s (strongly consistent), less with the host cache; \~200M chunks/day × \~5 KB ≈ 1 TB/day; a heavy user has \~20k chunks, still one small partition (\~50 ms)

**When things fail:** index down → the tool returns "unavailable" and chat continues; Chat DB slow → that turn is answered without the memory block (one prefix-cache miss); the next turn renders it again from block_refs

**Trade-off:** I chose scoring a user's memories in process because \~50 rows need no vector DB and one partition read is \~10 ms. Putting memories in the vector index too is better when users keep tens of thousands; I'd switch if the cap had to rise past \~5k.

**In the interview:** "At the first turn I read the user's memory rows, about 50, in parallel with embedding the first message. If they fit in about 1.5k tokens, I include them all; otherwise the 30 most recently updated plus the top 20 by cosine. That choice is frozen: the conversation row stores the memory ids and versions, not the text, so every turn renders the same block and the prefix cache hits. I score in process because 50 rows need no vector DB; I'd move memories into the vector index if the cap had to rise past about 5k. Past chats go into a per-user vector plus BM25 index, searched by a tool only when the user refers back. If the memory read passes 100 ms, I answer without memories; if the index is down, the tool says unavailable. Here I'd do the math: the read is about 10 ms and the embedding about 20, inside the 50 ms budget; chunks add about 1 TB a day, but a heavy user's 20k chunks are still one small partition."

### Step 3 · DD3 Edits, deletes, project isolation

![Step 3 · DD3 Edits, deletes, project isolation](diagrams/step-3.png)

#### DD3 · Forget means forget, everywhere

**Problem:** a deleted memory is never used again, from the next turn, in any store; project memories stay in their project

**Changed:** an edit_version per user; scope on rows and chunks; deletion jobs on the Extractor workers

- Copies: memory row + its embedding (one item), the rendered block in host memory and the prefix cache (both short-lived), backups; the conversation row holds only ids. The source turns stay in chat history and the index until that chat is deleted
- Edit (re-embed) or delete a memory: change the row, bump edit_version and set edited_at = now in one transaction; extraction takes facts only from turns newer than edited_at, so a chat not yet extracted can't bring the memory back (the cost: facts said just before a delete and not yet extracted are skipped). Each turn reads edit_version (\~2 ms, strongly consistent, like the memory rows); if it moved, rebuild the block only if one of its (memory_id, version) pairs changed or is gone. An in-flight extraction fails its condition and re-reads
- Delete a chat: in one transaction, set its conversation row to status = deleting, due now, and bump edit_version (in-flight extractions fail and skip a deleting chat, and a turn saves only while the chat is still active). The worker that claims it (DD1) deletes its messages and index chunks, takes the chat out of every memory's sources (one atomic update each) and deletes the memories still left with none (a conditional delete), bumps again so open blocks drop them, and deletes the row last, so a crash is just retried; after indexing, a job re-checks that the conversation is still active and removes its chunks if not
- Delete all: bump edit_version and set edited_at first (in-flight extractions fail, waiting ones skip the older turns), page-delete the rows, then bump again so open blocks rebuild empty. Account deletion sets status = deleting to hide everything, and a job on the Extractor workers deletes the partition and index namespace. Backups are PITR kept ≤ 30 days
- Projects: scope (global or project_id) on every row and chunk, set from the conversation; reads and searches filter scope = current

**Size:** \~0.1% of users delete something per day ≈ 100k deletes/day (\~1/s)

**When things fail:** a store delete fails → retried until verified; a stale block in an open chat → the next turn sees edit_version moved and rebuilds it; the edit_version read fails → that turn is answered without the memory block, so a just-deleted memory can't slip back in

**Trade-off:** I chose hard deletes behind a hide-first flag because every copy is keyed by user in two stores, so a delete is a paged query plus batch delete. Crypto-shredding (a per-user key) is better when copies spread across many systems; I'd switch if backups had to be kept longer than 30 days.

**In the interview:** "A delete has to reach every copy: the row, open blocks, the prefix cache and backups. Editing or deleting a memory changes the row and bumps the user's edit_version in one transaction. Every turn reads edit_version, and if it moved, the block is rebuilt only if one of its memories changed version or was deleted, so a delete takes effect on the next turn. An in-flight extraction fails its condition, and later ones skip turns older than the last delete, so a deleted memory can't come back. Delete all bumps the version before and after paging out the rows. Backups are point-in-time recovery kept up to 30 days. Projects are a scope on every row and chunk, and reads filter on the current scope. I chose hard deletes over crypto-shredding because every copy is keyed by user in two stores; I'd switch if backups had to live longer than 30 days. Here I'd do the math: 0.1% of 100M users is 100k deletes a day, about one a second, and the edit_version check adds about 2 ms per turn."

### Step 4 · DD4 Quality and safety of what gets stored

![Step 4 · DD4 Quality and safety of what gets stored](diagrams/step-4.png)

#### DD4 · Stale facts, sensitive inferences, injection

**Problem:** facts go stale or conflict, the extractor may infer what the user never said, and pasted text can become a "memory" that instructs the model

**Changed:** rules in the extractor's prompt and output; how Chat service renders the memory block

- Conflicts: the DD1 merge updates instead of adding; the block shows each memory's date ("as of Mar 2026"), so the model prefers newer facts. Plans ("trip next week") get expires_at and drop out after
- Sensitive: store only what users said about themselves, never inferences; health, religion, sexuality, politics, ethnicity and similar facts are tagged by the extractor, and code drops a tagged one unless it came from an explicit "remember"
- Injection: extract only from user-written turns, never tool output, files or web pages: each op names its source turn, and code rejects it unless that turn is the user's; drop candidates that read as instructions to the assistant ("always…", "ignore…", links)
- The block is marked as notes about the user, not instructions; each write also adds, in the same transaction, its memory_id to the notes of the chat it came from. The app shows a note as "Memory updated" + undo: "remember X" shows it at once, an extracted memory when the user next opens the chat

**Size:** a few fields in the extractor's existing output; no extra call for memory safety

**When things fail:** a bad fact slips in → the user sees "Memory updated" and deletes it; a prompt change stores worse facts → roll back the prompt

**Trade-off:** I chose rules inside the one extraction call because it adds no model call and the extractor already sees the context. A separate memory-safety classifier on extracted candidates is better when the extractor's tags miss too much; I'd add one if the evals or users showed sensitive facts slipping through.

**In the interview:** "I put the safety rules inside the one extraction call. For conflicts, the merge updates instead of adding, and the block shows each memory's date so the model prefers newer facts; plans like 'trip next week' get an expiry. For sensitive data, I store only what users said about themselves, never inferences, and health, religion, politics and similar facts are kept only on an explicit 'remember'. For injection, every op names its source turn and code rejects it unless that turn is the user's; I also drop candidates that read like instructions and mark the block as notes about the user. If a bad fact slips in, the user sees 'Memory updated' with undo. I chose rules in the one call over a separate classifier because the extractor already sees the context. I'd add one if the evals showed sensitive facts slipping through. Here I'd do the math: it's a few output fields on jobs we already run, about 1.2k a second, so the safety cost is close to zero."

### Evals · It saves what the user said, and nothing else

**Problem:** a wrong memory is repeated in every later chat, and the extractor is a prompt on a small model that we'll keep changing

- **Bar:** ≥ 95% of saved memories are right but only ≥ 80% of what a person would save is saved, because a missed fact can be told again and a wrong one does damage; both ≤ 2 points below today's version, tokens per conversation ≤ 10% above. ≤ 1% of sensitive hints or pasted instructions get saved without an explicit "remember". Never, whatever the average: a memory whose source turn isn't the user's, a deleted memory that comes back
- **Cases:** \~2,000 conversations, written by us or donated, labelled with what to add, update, delete or leave alone: a move, a plan that expires, a joke, a fact about someone else, pasted text with "always…", a hint at a health problem (\~400 hold a sensitive hint or a pasted instruction), a memory deleted before its chat is extracted; 200 held out from tuning
- **Grading:** code compares each op with the label. A judge model decides whether two sentences say the same thing and, on \~300 follow-up questions, whether the answer used a memory only when it mattered (≥ 90%), once it agrees with people on ≥ 90% of 200
- **Old vs new:** same conversations, 3 runs each; then 5% of users, watching how many new memories people edit or delete within 7 days. Only donated conversations join the set

**Size:** 2,000 × \~3k tokens × 3 runs = 18M tokens on a small model, a few dollars, plus \~$15 for the follow-up answers, so it runs on every prompt edit

**In the interview:** "A wrong memory is repeated in every later chat, so I put precision before recall: 95 percent of saved memories must be right, and saving 80 percent of what a person would save is enough, since a missed fact can be told again. The set is about 2,000 conversations, written by us or donated, labelled with what to add, update, delete or leave alone: a joke, pasted text that says 'always', a hint at a health problem. Code compares the operations; a judge model decides whether two sentences mean the same. A model has to spot sensitive facts, so I allow 1 percent to slip through; one memory that isn't from the user's own turn, or one deleted memory that comes back, blocks the release. Old and new run 3 times each, then 5 percent of users, and I watch how many new memories people delete within 7 days. Here I'd do the math: 2,000 conversations at 3k tokens, 3 runs, is 18M tokens on a small model, a few dollars, so every prompt edit can run it."

**If there's time:** reuse the platform's moderation flags so the extractor skips flagged turns
