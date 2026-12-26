# Online Chess · system design, step by step

**Company tags:** `OpenAI` `Glean`

Whiteboard (Claude artifact): https://claude.ai/artifact/MkLrdRmCwCHZcKoD3BX8wx · PDF: [online-chess.pdf](online-chess.pdf)

> Part 2 · Design: one server owns each game and its clock; everything else is eventually consistent

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Players should be able to find an opponent through skill-based matchmaking and start a game
2. Players should be able to play a game in real time
3. Players should be able to view a global leaderboard and see their own rank, both updating shortly after games finish

Below the line (covered in the deep dives): clocks and time controls, reconnecting to a game

Out of scope: chat, spectating, tournaments, anti-cheat, game analysis, friends and challenges

### Non-functional requirements

- **Low latency:** a move reaches the opponent's board in < 200 ms end to end (p95, same region); players may have only seconds left
- **Consistency over availability for game state:** one server decides each game; if it can't be reached, the game pauses instead of letting two boards drift apart (a paused game can be recovered, a corrupted one can't)
- **Durability:** an acknowledged move and a finished game's result are never lost
- **Fresh leaderboard:** ranks update within a few seconds after a game ends; eventual consistency is fine
- **Scale:** 10M registered players; 500K concurrent games (1M connections) at peak; \~65k moves/s (a game ≈ 80 plies, i.e. half-moves, over \~10 min)

### API

**Core**

- POST /matchmaking {time_control} → ticket_id (join the queue; joining again returns the same ticket)
- GET /matchmaking/{ticket_id} (long-poll) → game_id, color, game_token, server (the game server's address) when matched
- WebSocket wss://{server}/games/{id}/live, game_token in the first message (play in real time):
  - client → server: join {last_ply} · move {ply, uci e.g. "e2e4"} · resign · claim_win · pong
  - server → client: ack {ply} · move {ply, uci, white_ms, black_ms} · moves since last_ply (on join) · game_over {result, reason} · ping
- GET /leaderboard?time_control=&cursor= → top players, next_cursor
- GET /leaderboard/me?time_control= → my rating, my rank, players around me

**Below the line**

- DELETE /matchmaking/{ticket_id} (cancel) · GET /games/{id} (moves, result) · GET /games/{id}/server → current owner and a fresh game_token (after a failover)

Auth: user session for HTTP; the WebSocket uses the short-lived game_token

### Entities

**Core**

- **player**: player_id PK, username, region (from DD3: an item in the Game store)
- **rating**: (player_id, time_control) PK, rating, deviation (Glicko-2), games_played (from DD3: an item in the Game store)
- **game**: game_id PK, white_id FK, black_id FK, time_control, status (active / finished / aborted), result, owner_epoch, started_at, ended_at, ended_bucket (sparse GSI key hash(game_id) mod 10, sorted by ended_at; removed once rated, DD4), active_shard (sparse GSI key = shard, only while active; DD3) (from DD3: a header item next to its moves)
- **move**: (game_id, ply) PK, uci, white_ms_left, black_ms_left

**Used by the deep dives**

- **ticket** (Redis hash, TTL \~10 min): ticket_id → player, time_control, rating, deviation, region, enqueued_at, status, claimed_at, game_id; player_ticket:{player_id} → ticket_id (SET NX, same TTL, deleted on match / cancel); one sorted set per time control: player → rating
- **active_game** (Game DB; from DD3: an item in the Game store): player_id PK → game_id, so nobody is in two games
- **shard_owner** (Game DB; from DD3: items in the Game store): shard (= hash(game_id) mod \~4k) → game server, epoch; **server_lease**: game server → address, lease_until
- **leaderboard** (same Redis as the queue): sorted set per time control + rating hash {rating, deviation}
- **processed_game** (Game store): game_id PK, so a game's rating update is applied once

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · match:** client → API gateway → Matchmaking service, which pairs waiting players with close ratings (from Rating service) and creates the game in Game DB; both clients get game_id by long-poll

**Core 2 · play:** both clients open a WebSocket to any Game service instance. Each move is validated, saved to Game DB and sent to the opponent

**Core 3 · leaderboard:** Rating service runs ORDER BY rating on Game DB, which also holds players and ratings. When a game ends, Game service calls Rating service to update both ratings

**Why start here:** the shortest path that covers all three core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Matching scans all waiting players; two matchmakers can put one player in two games; a fixed rating gap means long waits
2. The two players can land on different Game service instances, so nothing holds the one true board or decides the clock; moves can arrive twice or out of order
3. If a Game service instance crashes, nobody takes over its games, and Postgres has to absorb \~65k move writes/s
4. Ranking 10M players with ORDER BY and COUNT(*) on every view is slow; a lost game-ended call leaves a game unrated

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Skill-based matchmaking: add Redis match queue

![Step 1 · DD1 Skill-based matchmaking: add Redis match queue](diagrams/step-1.png)

#### DD1 · Skill-based matchmaking

**Problem:** pair players of similar skill quickly, never put one player in two games; \~800 games start per second at peak

**Added:** Match queue in Redis: a sorted set per time control scored by rating; tickets in hashes

- Join: one Lua script does SET player_ticket:{player} NX EX 600, HSET the ticket and ZADD the player; if the key exists, it returns that ticket. Tickets expire after \~10 min; the matchmaker drops members whose ticket is gone
- One matchmaker per time control (Redis leader lease) scans every \~100 ms and pairs neighbors whose windows fit, same region first: ±50, ±100 after 10 s, ±200 after 30 s (new players start wider)
- A Lua script claims both atomically (only if both are queued, it sets both to matching with claimed_at). The game is created with an active_game row per player; if one exists, that player's ticket gets the game_id it points to and leaves the set (that is their real game, maybe one made just before a matchmaker crash), and the other is re-queued: the final guard. On success both are ZREMed and their tickets get game_id. Each sweep, including a new leader's first, puts any ticket matching for over 5 s with no game_id back to queued
- Size: \~1,600 joins/s. Assumed split blitz 50% / bullet 30% / rapid 20% → \~1.6k / \~1k / \~640 waiting (Little's law, \~2 s mean)
- Wait: \~3 blitz players per rating point centrally, so ±50 holds \~300 and a central player matches on the first sweep; \~90% in \~0.5 s including the long-poll return, \~10% \~15 s → ≈ 2 s. Split and wait: assumptions to check in match logs

**When things fail:** no-show → aborted after \~20 s without a first move, the other re-queued at the original enqueued_at. Matchmaker dies mid-match → the new leader's first sweep re-queues both tickets after 5 s, not the 10-min TTL; if the game was already made, their next pairing finds the active_game rows and hands each that game. Redis primary lost → a replica takes over; GET returns 404 → client re-joins; a new ticket is created

**Trade-off:** I chose the Lua claim plus one active_game row because the guard sits where it must be right and Redis loss only means re-queueing. Claiming players in a DB transaction per pairing is stricter but costs a round trip per attempt; I'd switch if failovers caused many re-queues.

**In the interview:** "I keep one Redis sorted set per time control, scored by rating. One matchmaker per time control sweeps every 100 ms and pairs neighbors within plus or minus 50, widening to 100 after 10 seconds and 200 after 30. A Lua script marks both as matching only if both are still queued, and an active_game row per player in the DB is the real guard; if one exists, the other is re-queued. If the matchmaker dies mid-match, the next sweep re-queues tickets stuck in matching after 5 seconds. A no-show is aborted after about 20 seconds and the other player goes back in. I chose this over a DB transaction per pairing, which costs a round trip per attempt; I'd switch if Redis failovers caused many re-queues. Here I'd do the math: 800 games a second is 1,600 joins; half are blitz, so with a 2 second mean wait about 1.6k blitz players wait, roughly 3 per rating point near the middle, so most match on the first sweep."

### Step 2 · DD2 One server per game: a shard_owner table, server-owned clocks

![Step 2 · DD2 One server per game: a shard_owner table, server-owned clocks](diagrams/step-2.png)

#### DD2 · One authoritative server per game, and a fair clock

**Problem:** both players' moves must go through one place that holds the board and the clock; 1M connections at peak; with seconds left, lag and retries can delay, repeat or reorder moves

**Added:** game ownership as two small tables in the Game DB; clients connect straight to the game's server, which owns both clocks and the move order

- Each live game lives in memory on exactly one game server (one actor per game: board, clocks, move list). game_id hashes into \~4k shards; the shard_owner table maps shard → server, epoch, and each server renews one lease row every \~2 s (valid \~5 s)
- Matchmaking returns the owner's address (from its cached shard map) with game_id. Both clients open a WebSocket straight to that server, which loads the game on the first join and pushes each move to both players
- Move order: each move carries its ply; the server accepts it only if ply = next expected; a repeat of the last move is acked again; anything else is rejected and the client resyncs
- Clocks: when a move arrives, the server charges the mover for the time since the opponent's move was sent, credits back the player's network delay (the lowest of the recent pings, so slow answers to a ping gain little; capped at \~0.5 s a move and a few seconds a game), and starts the other clock. Every broadcast carries both times; clients count down locally and snap to them. Running out of time is decided by a server timer, never a client
- Sizing: \~100 game servers × \~5k games (\~10k sockets) each, so a crash pauses \~1% of games. Latency (same region): client → server \~30 ms, validate \~1 ms, → opponent \~30 ms ≈ 65 ms (≈ 85 ms with DD3's write), under 200 ms

**When things fail:**

- A game server dies → its lease row expires, and the surviving servers, which read the \~100 lease rows every second, take its shards, each with a conditional write on shard_owner (epoch + 1); clients ask GET /games/{id}/server for the new owner and reconnect (DD3)
- Game DB unavailable → no move can be saved, so games pause until it's back; ownership adds no new dependency. Every lease has expired by then, so a server takes over shards only after it has renewed its own lease for \~5 s: live servers renew first and keep their games. A stale owner that comes back is fenced by DD3's epoch check on every move write
- A delayed or duplicated message can't change the game, because the ply must match

**Trade-off:** I chose direct WebSockets because \~10k sockets per server is easy, it removes a hop and a tier, and one lookup handles failover. Ownership sits in the Game DB, not etcd, because every move already depends on that DB; I'd add etcd if other services needed leases too. A WebSocket gateway tier is better when deploys must not drop sockets or spectators far outnumber players; I'd add one if either became real. With server-only clocks a cheating client gains at most the capped credit; trusting client-reported think time is fairer on jittery mobile links, and I'd switch if mobile time-loss complaints grew.

**In the interview:** "Each live game lives in memory on exactly one game server. The game id hashes into about 4k shards, and a small table in the game DB maps each shard to a server and epoch, with a lease row per server. Both clients connect straight to the owner. Each move carries its ply, and the server accepts only the next one, so a delayed or repeated message can't change the game. The server owns both clocks: it charges the mover since the opponent's move was sent, credits ping-measured lag capped at half a second, and a server timer decides flags. If a server dies, the others take its shards; an epoch check on every write fences a stale owner. I chose direct WebSockets over a gateway tier because it removes a hop; I'd add one if deploys must not drop sockets. Here I'd do the math: 1M connections over about 100 servers is 10k sockets each, and a move is about 30 ms in, 1 to validate, 30 out, about 65 ms."

### Step 3 · DD3 Crashes and reconnects: add DynamoDB game store

![Step 3 · DD3 Crashes and reconnects: add DynamoDB game store](diagrams/step-3.png)

#### DD3 · Crashes and reconnects: pause, don't diverge

**Problem:** a game server can crash mid-game and players' networks drop; the NFR says pause rather than let boards diverge

**Added:** Game store in DynamoDB, written before every ack; resume from the last ply. It replaces Game DB, so player and rating items move there too (DD4 takes the leaderboard off the database)

- Each game has a header item (game_id, ply 0) holding owner_epoch, players and status; matchmaking creates it with both players' active_game items in one TransactWriteItems; the transaction that writes the result or abort deletes both
- Each move is one TransactWriteItems: check header epoch = mine, and put (game_id, ply) only if that ply doesn't exist. Only then is it acked and broadcast. Clocks are saved with each move
- Games nobody joins: a game loads on the first join, but if neither player ever comes (or comes back after a crash), nothing would run its timers, and its active_game rows would trap both players. So the header carries active_shard while the game is active, removed in the transaction that ends it, and each game server queries the index for its \~40 shards every 30 s, and at once when it takes over a shard, and loads any game it doesn't have. Then the normal no-show, flag and abandon timers end it (4k small queries per 30 s, \~130/s)
- Game server dies → its shards move (\~5 s); both clocks pause and clients look up the new owner and rejoin with last_ply. The new owner first bumps each game's epoch (conditional write), then reads its moves and resumes, so the old server's writes fail the epoch check
- A player's own network drops → their clock keeps running; on reconnect, join {last_ply} returns the missing moves; after \~60 s away the opponent can claim the win
- Size: \~65k moves/s × \~250 B ≈ 1.4 TB/day at peak; the average is \~half (≈ 0.7 TB/day); finished games move to S3 after \~30 days

**When things fail:** a slow write means no ack yet; the client shows the move as pending and retrying the same ply is safe

**Trade-off:** I chose DynamoDB with a conditional write per move because 65k writes/s partition cleanly by game_id and one condition gives ordering and fencing. Postgres sharded by game_id also works and is better if the team needs SQL over games or players; I'd switch if per-write cost dominated the bill.

**In the interview:** "Every move is one DynamoDB TransactWriteItems before I ack it: check that the header's epoch is mine, and put the game and ply item only if that ply doesn't exist. Only then is it acked and broadcast. If a game server dies, its shards move in about 5 seconds and both clocks pause; the new owner first bumps each game's epoch with a conditional write, then reads the moves and resumes, so a late write from the old server fails the epoch check. An index of active games by shard lets the owner load games nobody rejoins, so their timers still end them. If a player's network drops, their clock keeps running, and after about 60 seconds the opponent can claim the win. A slow write shows the move as pending, and retrying the same ply is safe. I chose DynamoDB over sharded Postgres because one condition gives ordering and fencing; I'd switch if per-write cost dominated the bill. Here I'd do the math: 65k moves a second at about 250 bytes is about 1.4 TB a day at peak, so finished games move to S3 after 30 days."

### Step 4 · DD4 Leaderboard: sorted sets in the existing Redis, retried rating call

![Step 4 · DD4 Leaderboard: sorted sets in the existing Redis, retried rating call](diagrams/step-4.png)

#### DD4 · Leaderboard that updates in seconds

**Problem:** ORDER BY and COUNT(*) over 10M players per view is too slow; ratings must update within seconds; a game-ended call can be lost

**Added:** leaderboard sorted sets in the existing match-queue Redis; a retried, idempotent rating call

- On game end the game server's result transaction (not an abort) also sets ended_bucket on the header; then it calls Rating service, retrying with backoff. Rating service computes Glicko-2 and commits both rating items and a processed_game item in one TransactWriteItems in the Game store (processed_game put only if absent; each rating put only if games_played is still the value it read, else reread and retry), so a retry skips the math. Then it writes both players to Redis (ZADD leaderboard:{time_control} and the rating hash that matchmaking reads) and finally removes ended_bucket from the header (idempotent). So the ended_bucket GSI is sparse: it holds only games not yet rated. A sweeper every minute queries its 10 keys for games that ended over a minute ago and rates each one (if processed_game exists, it only redoes the Redis write and the remove); a game stays there until it is rated, however long Rating service is down. The 10 keys spread \~800 sets plus \~800 removes a second to \~160 GSI writes/s per key, under DynamoDB's \~1,000 writes/s per key
- My rank: ZREVRANK in O(log n); top 100: ZREVRANGE, cached \~5 s; players around me: ZREVRANGE rank − 5 … rank + 5; names for a page come from one BatchGetItem on the player items (cached with the top 100)
- Size: \~800 game ends/s; 10M × \~100 B ≈ 1 GB per time control; read replicas serve ranks

**When things fail:** Redis lost → clients re-join the queue and the leaderboard is rebuilt by scanning the rating items in a few minutes; Rating service down → retries and the sweeper catch up

**Trade-off:** I chose a direct call with retries because it is one RPC per game (\~800/s) and needs no new infrastructure. A game_ended event in Kafka is better when several consumers (stats, anti-cheat, history) need game ends; I'd switch when the second consumer appears.

**In the interview:** "When a game ends, the game server sets ended_bucket on the header and calls Rating service with retries. It computes Glicko-2 and writes both ratings plus a processed_game item in one DynamoDB transaction, so a retry sees that item and skips the math, and each rating write is conditional on games_played, so two updates can't overwrite each other. Then it updates the sorted set in our existing Redis and removes ended_bucket. That makes the GSI sparse: a sweeper every minute lists games not yet rated, so a lost call costs about a minute, however long the outage. If Redis is lost, I rebuild it by scanning the rating items. I chose a direct call over a game_ended event in Kafka because it's one RPC per game and no new infrastructure; I'd switch when a second consumer needs game ends. Here I'd do the math: about 800 game ends a second is 800 RPCs, and 10M players at about 100 bytes is about 1 GB per time control, which fits."
