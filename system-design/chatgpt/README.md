# ChatGPT · system design, step by step

**Company tags:** `OpenAI`

Whiteboard (Claude artifact): https://claude.ai/artifact/8ptdpGaCZLAaqZXrkmoVXW · PDF: [chatgpt.pdf](chatgpt.pdf)

> Part 2 · Design: decouple generation from the connection; queue GPUs by priority and tier; fence retries and GPU failover with LWTs in the one database

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to send a prompt in a chat and receive an AI-generated response
2. Users should be able to view past chats and resume a conversation, with the chat's prior context carried into the prompt

Below the line (covered in the deep dives): stop a reply, regenerate, delete a chat

Out of scope: files, tools, memory, voice

### Non-functional requirements

- **Low latency:** the first words of a reply show up in < 1 s, then the rest streams in smoothly
- **Reliable streaming:** if the network drops or the page reloads, the reply picks up where it left off, with no lost text
- **High availability:** 99.9% (≈ 44 min down per month). When GPUs are overloaded, free users get a smaller model or "try again later" (429) instead of everyone failing
- **Durability:** a message the user sent, and a reply once it's finished, are never lost
- **Scale:** 1B messages/day ≈ 12k/s on average (\~30k/s at peak); about 300k replies streaming at the same time at peak

### API

**Core**

- POST /conversations → conversation_id (start a new chat)
- POST /conversations/{id}/messages {client_message_id, content, parent_id} → message_id, stream_token (send a prompt)
- GET /streams/{message_id} → the reply, streamed over SSE (Last-Event-ID resumes after a disconnect)
- GET /conversations?cursor= → my chats, newest first
- GET /conversations/{id}/messages → a chat's history, to resume it
- GET /conversations/{id}/messages/{message_id}/stream_token → a fresh stream token if the old one expired (DD1)

**Below the line**

- POST /conversations/{id}/messages/{message_id}/cancel (stop) · regenerate = send with parent_id of an earlier message · DELETE /conversations/{id}

Auth: user JWT on every call; the stream uses its short-lived stream token

### Entities

**Core**

- **conversation**: partition user_id, clustered by conversation_id (ULID, newest first, so it is also the chat list); title, deleted_at
- **message**: partition (conversation_id, bucket), message_id (ULID); parent_id, role (user / assistant), content, generation_id (replies only), tokens; a reply has no state of its own: its generation's state is the one source

**Used by the deep dives**

- **message_dedupe**: (conversation_id, client_message_id) PK → user_message_id, message_id (the reply), generation_id
- **reply_chunk**: (message_id, epoch, offset) → text (checkpoints + final reply)
- **generation**: generation_id PK, message_id, conversation_id, user_id, worker_id, epoch, winning_epoch, state (queued / running / rejected / done; changed only by LWT)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · send a prompt:** client → gateway → Chat service saves the message, loads the chat's earlier messages and sends them with the new prompt to the LLM → tokens stream back the same way → the finished reply is saved

**Core 2 · past chats:** the chat list and a chat's history are read from Conversation DB. Resuming a chat needs nothing special: the next prompt is built from that history

**Storage:** messages are partitioned by (conversation_id, bucket) and clustered by message_id (ULID, time-ordered). A new bucket every 1,000 messages keeps very long chats from making huge partitions

**Context:** messages form a tree (parent_id), so regenerate is just a new branch. Chat walks up the current branch and keeps the newest turns that fit the model's token budget; older turns are compressed into a summary

**Ownership and delete:** the gateway turns the JWT into a user_id; Chat checks conversation.user_id on every read and write. Delete sets deleted_at so the chat disappears at once, then Chat deletes its message partitions (one tombstone per partition; safe to re-run)

**Why Cassandra:** write-heavy (2 to 3 TB of new messages a day), one partition per conversation read in order, multi-region replication, and LWT (compare-and-set) where we need it

**Why start here:** the shortest path that covers both core flows; make it clear first, then fix problems one at a time

**Problems:**

1. Generation is tied to the connection: if the network drops, the reply is lost. Nothing checks what the model writes before the user sees it
2. GPUs are scarce and expensive; with no queue, priority or per-tier limits, everything times out under load
3. A double-submit or a GPU worker dying mid-reply can duplicate or lose a reply

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Streaming & resume: add Streaming gateway, Redis buffer, Moderation

![Step 1 · DD1 Streaming & resume: add Streaming gateway, Redis buffer, Moderation](diagrams/step-1.png)

#### DD1 · Streaming, resume and safe release

**Problem:** tokens must reach the user while they're generated; a dropped network, a backgrounded app or a page refresh must not lose them; and the user must never see unchecked text

**Added:** Streaming gateway, Redis (stream buffer), Moderation

- Sending is a normal POST that returns the reply's message_id and a stream token; tokens come back over SSE. Two separate paths
- Stream token: signed (JWT), valid 5 min, bound to user_id + message_id, checked when a connection opens. A client coming back later gets a fresh one with its user JWT, so guessing a message_id gets nothing
- The GPU worker owns the reply, not the connection, so a disconnect doesn't stop generation. It appends a checkpoint to Conversation DB every \~2 s and saves the final reply when done
- Moderation checks the prompt before the GPU (flagged → policy refusal). The worker sends its output to Moderation in steps: the first \~10 tokens with a fast classifier, then every \~32; each check sees the previous \~200 tokens, so content split across steps is still caught. Only checked text reaches the buffer and the DB; a violation cuts the reply at the last approved offset with a `stopped` event
- Each checked step is one XADD to a Redis Stream, sharded by message_id; the entry ID is its text offset. After a disconnect the client reconnects with Last-Event-ID and gets only what it hasn't shown. The buffer is a short-lived cache (MAXLEN + TTL 10 min)

**Size:** first text for a typical short prompt (p50) ≈ 0.75 s: client POST then stream GET \~100 ms, gateway + send-flow writes + context \~100, input check \~50, queue \~100, prefill \~150 + first \~10 tokens at \~50 tok/s \~200, output check \~30, SSE \~20 (goal < 1 s). \~300k streams over \~40 Redis shards. \~1.5 checks per stream per second → \~450k checks/s at peak, batched on GPU classifiers

**Why SSE:** one-way push is all we need; it's plain HTTP, so proxies and load balancers handle it. Browser EventSource reconnects by itself but can't set headers, so the web client passes the token in the URL or uses fetch. The Streaming gateway is in Go: cheap goroutines let one machine hold hundreds of thousands of idle connections

**When things fail:**

- Streaming node dies → the client reconnects to another node and replays from the buffer
- Redis loses a shard → the worker continues from its last checkpoint and sends reset(offset), so clients cut their text back to the same point
- Moderation overloaded → hold the stream rather than release unchecked text; after a few seconds end the reply with an error. Input check down → a smaller on-host classifier; if that fails too, refuse with "try again"

**Trade-off:** I chose a Redis Stream between the worker and the connection over streaming straight from the worker, because resume becomes a read from an offset that any streaming node can serve. Streaming directly is simpler and fine when a reply lost on a drop is acceptable, which our NFR says it isn't.

**In the interview:** "I decouple generation from the connection. Sending is a normal POST that returns the reply's message_id and a short-lived stream token; tokens come back on a separate SSE stream. The GPU worker owns the reply: it sends its text to Moderation every 32 tokens, each check seeing the previous 200, and only checked text goes into a Redis Stream where each entry ID is the text offset. A client that drops reconnects with Last-Event-ID and gets only what it hasn't shown. A buffer beats streaming straight from the worker because any node can resume from an offset. The worker checkpoints every 2 seconds, so if Redis loses a shard it resumes from the checkpoint and sends a reset with the offset. If Moderation is overloaded, I hold the stream rather than show unchecked text. Here I'd do the math: 100 ms of requests, 100 of writes and context, 50 input check, 100 queue, 350 prefill and first tokens, 50 check and SSE is about 0.75 seconds to first text."

### Step 2 · DD2 GPU scheduling & tiers: add GPU scheduler, token buckets

![Step 2 · DD2 GPU scheduling & tiers: add GPU scheduler, token buckets](diagrams/step-2.png)

#### DD2 · GPU scheduling, tiers and limits

**Problem:** GPUs are expensive and take minutes to scale; during a traffic spike everything times out. Paid users must come first, and every tier needs limits

**Added:** GPU scheduler; GPUs split into a large-model pool and a small-model pool; token buckets in Redis; a requests-per-minute limit in the API gateway

- Two limit checks: the gateway limits requests per minute; Chat service reserves tokens, because only Chat knows the real prompt size after it builds the context. Buckets are per user, tier and model; one Lua script checks and deducts atomically, so no overspending
- Reserve prompt tokens + max_tokens keyed by generation_id, so a retried send can't reserve twice. Settle once with the real count when the reply finishes; the same script sets a settled marker for that generation_id. A reservation has a 10 min TTL, so a crash gives the tokens back; a settle that finds it expired just deducts the real count. The count is also saved on the reply's message row
- Queue by model + priority (paid > free), kept in Redis. Admit by cost, not request count: cost = prompt tokens + max_tokens, and a request goes only to a replica with enough free KV-cache memory (the real limit). The same conversation goes to the same replica to reuse its prompt cache; if that replica is busy or gone, take the least-loaded one
- Overload: queue full → 429 + Retry-After, not an endless queue; free traffic falls back to the small model; long free generations can be preempted (KV cache dropped) when paid requests wait; scale out early on queue depth
- Stop: POST …/messages/{message_id}/cancel → the scheduler tells the worker to stop, or, if it is still `queued`, moves it to `done` by LWT, writes the `stopped` event and releases the reservation (if that LWT fails, a worker has just started it and is told to stop); a generation nobody has read for 5 min is stopped too. A stop (or a moderation cut) commits like a finish: final row with the text so far, the same commit LWT to `done` (DD3), usage settled with the real count

**Why vLLM:** continuous batching and paged KV cache keep GPUs busy; Kubernetes manages the nodes. The scheduler starts from an open-source router (llm-d, KServe, Ray Serve) with our tier rules on top. It only places requests, so it isn't on the per-token path

**Size:** \~30k messages/s at peak → one reserve and one settle each, a Lua call under 1 ms. Replicas = 300k concurrent streams ÷ streams per replica. Assume one 8-GPU replica of a 70B model: about 500 GB left for KV cache, about 320 KB per token, so a 4k-token context is about 1.3 GB and a replica holds about 300 to 400 streams → 300k ÷ about 300 ≈ 1,000 replicas ≈ 8k GPUs at peak

**When things fail:**

- Redis bucket shard down → fail open for a few minutes with Envoy's local per-instance limit
- GPU worker dies → its generations move to another worker and continue from the text already sent (DD3)
- A whole pool is down → switch to the other pool and run degraded

**Trade-off:** I chose to admit by token cost and free KV-cache memory over a fixed number of requests per replica, because one long prompt can take many times the memory of a short one; counting requests is fine when prompts are short and uniform. Limits live in the Redis we already run, not a separate rate limiter service; a dedicated service is better once many products share the same limits.

**In the interview:** "A GPU scheduler sits in front of a large-model pool and a small-model pool, with queues by model and priority, paid ahead of free. I admit by cost, not request count: prompt tokens plus max_tokens, and a request only goes to a replica with enough free KV-cache memory, the real limit; counting requests only fits uniform prompts. The gateway counts requests per minute, and Chat reserves tokens in a Redis bucket keyed by generation_id, so a retry can't reserve twice, then settles once with the real count; a 10-minute TTL returns a crashed worker's tokens. When the queue is full I return 429 with Retry-After; under overload free traffic falls back to the small model. Here I'd do the math: 30k messages a second is 30k reserves and 30k settles, each under 1 ms. Assuming a 70B model on 8 GPUs, about 500 GB of KV cache at about 1.3 GB per 4k-token stream holds about 300 streams, so 300k streams need about 1,000 replicas, about 8k GPUs."

### Step 3 · DD3 Reliability: idempotent send, fenced failover

![Step 3 · DD3 Reliability: idempotent send, fenced failover](diagrams/step-3.png)

#### DD3 · Reliability: idempotent send and fenced failover

**Problem:** clients submit twice; GPU workers die or pause mid-reply. Neither may duplicate or lose a reply

**Changed:** Chat service (idempotent send flow); GPU scheduler (worker heartbeats, epochs). Dedupe, generation state and epochs live in Conversation DB and change by LWT; worker heartbeats are in Redis

- Send flow: (1) dedupe row (conversation_id, client_message_id) IF NOT EXISTS, holding both message ids (prompt and reply) and the generation_id chosen now; (2) reserve tokens; (3) input check; (4) save the user message and an empty reply holding the generation_id, using the message's ULID time as the write timestamp, so a repeat of this write can never overwrite newer text; (5) create the generation row IF NOT EXISTS, state `queued`, and hand it to the scheduler
- A retry finds the dedupe row and reuses its ids. No generation row yet → re-run steps 2 to 5, all idempotent. Generation `queued` → queue it again; `rejected` → reserve again (step 2), then move it back to `queued` by LWT and queue it. Otherwise (`running` or `done`) return the ids and open the stream; a dead worker's generation is taken over by the scheduler
- A worker starts a generation with an LWT (`queued` → `running`, worker_id = me), so a duplicate queue entry never runs twice. A 429 from the scheduler marks the generation `rejected` and releases the reservation; a release never sets the settled marker, so a retry can reserve again
- Failover: each GPU worker heartbeats the scheduler every \~5 s with its live generation_ids. The scheduler keeps, per worker, the last heartbeat time and those ids in the Redis it already uses for queues, and adds an id when it places a generation. When a worker misses heartbeats, any scheduler instance bumps the epoch of each generation it ran and moves it to another worker in the same LWT (epoch = E + 1, worker_id = new, if epoch = E and state is not `done`, so a reply that finished after the last heartbeat isn't run again)
- Fencing: every buffer write goes through a Lua script that checks a per-stream epoch key in the same hash slot ({message_id}), so a paused worker's writes are rejected. The new worker raises that key to its epoch (the script only ever raises it, so a late worker can't lower it), then continues from the stream's tail (text users may already see); if the tail was lost, from the checkpoint with reset(offset). Checkpoints and the final reply are rows keyed (message_id, epoch, offset), safe to repeat; checkpoint rows have a 1-day TTL, only the final row is kept. The final reply is one row holding the full text (the prefix read from the stream tail or checkpoint plus the new tokens). One LWT (epoch = mine → `done`, winning_epoch = mine) commits. The winner then copies the final text into the reply's message.content (same bytes on a retry); history and context read message.content, the stream or checkpoints only while it runs. If a done reply's content is still empty (the worker died between the two writes), the reader copies the winning epoch's final row. Usage settles once per generation_id

**Why LWT is affordable:** an LWT costs a few round trips, so we use it only at four points per send (dedupe, create, start, commit), never per token or per checkpoint. Heartbeats are per worker, not per stream

**Size:** \~30k sends/s at peak × 4 LWTs ≈ 120k LWTs/s, next to \~150k checkpoint writes/s (300k streams, one every \~2 s)

**When things fail:**

- A scheduler instance dies → they are stateless, so another reads the worker records from Redis and carries on; two acting on the same worker are harmless (only one epoch LWT wins). Redis loses the records → the next heartbeats refill them within \~5 s; if a worker died at that moment too, nothing lists its generations, so when a client re-POSTs, or Chat service serves that chat's history, and the generation is `running` with no fresh heartbeat from its worker, the same takeover runs
- Worker paused, not dead → it comes back with an old epoch; its buffer writes and its commit are rejected, so it stops
- Redis loses queued entries → the stream gets no tokens; if it sends nothing for \~15 s, the client re-POSTs with the same client_message_id, which finds the generation `queued` and queues it again. If the client is gone too (a reload, another device), Chat service queues it again when it serves that chat's history and finds a reply still `queued` after 15 s; the start LWT makes a double entry safe
- Commit fails midway → it is retried until it succeeds (the LWT, then the copy); a repeat is harmless

**Trade-off:** I chose LWT in the Conversation DB over a separate lease store like DynamoDB, because with one store dedupe, state and epochs never disagree and a failure needs no cross-store compensation. A dedicated store is better if LWT load slows the send path; then I'd move only the generation rows there.

**In the interview:** "A send first writes a dedupe row on conversation and client_message_id, if not exists, with the message and generation ids chosen up front. Then it reserves, checks, saves and creates the generation row, again if not exists. A retry reuses the ids and re-runs what is missing. A worker starts a generation with an LWT, so a duplicate queue entry never runs twice. Workers heartbeat their generation ids, kept in Redis; when one stops, any scheduler instance bumps those epochs by LWT and re-places them. Buffer writes check the epoch in a Lua script and the commit is one conditional write on the epoch, so a paused worker is fenced and exactly one reply wins; the winner copies its text into the message row that history reads. Dedupe, state and epochs all live in Cassandra, not a lease store, so nothing needs cross-store compensation. If Redis drops a queued entry, the client's retry finds the generation queued and queues it again. Here I'd do the math: 30k sends a second times 4 LWTs is about 120k LWTs a second."

**Below the line (if asked):**

- Multi-region: each user has a home region (EU users stay in the EU for GDPR) that replicates to a second region in the same jurisdiction; region down → DNS moves users there. Streams in flight are lost, but checkpoints are already replicated, so users see the reply up to the last checkpoint and can regenerate
- Billing: one usage event per finished generation_id → Kafka → Flink, deduped; until then the token count on each reply row is the record
- Cold data: chats untouched for 6 months move to S3 Glacier Instant Retrieval (millisecond reads); Cassandra drops whole partitions
- Inside the GPU server: one replica spans an 8-GPU server (tensor parallel over NVLink, pipeline parallel across servers), so the scheduler places on whole replicas; at large scale, prefill and decode run on separate pools
- Cheaper requests: speculative decoding (a draft model guesses \~4 tokens, the big one checks them in one pass), a model router, a semantic cache for prompts with no personal context
- Files and memory: presigned uploads to S3 plus a vision/audio encoder (an image can be 1k+ tokens, which the scheduler's cost must count); memory is per-user vector search for top-k facts
