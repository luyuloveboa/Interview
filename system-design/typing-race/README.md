# Typing Race Game · system design, step by step

**Company tags:** `OpenAI`

PDF: [typing-race.pdf](typing-race.pdf)

> Part 2 · Design: one game server owns each race; clients send keystroke batches, the server checks them and broadcasts positions; finish order comes from checked client timestamps; after a crash the race is rebuilt from the clients' own keystroke logs

Matchmaking queues, picking one server per game and leaderboards work the same way as in [Online Chess](../online-chess/README.md) (DD1, DD2, DD4); this design focuses on what differs: many small updates per second, fair timing, and recovering a race that can't pause.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Join a race: quick match (up to 5 players) or a private room by link
2. Everyone gets the same passage and the same countdown; while typing, each player sees every racer's progress live
3. When all finish (or after 3 min), show the ranking by finish time, with WPM and accuracy; keep results for history and a leaderboard
4. Fault tolerant: a player who drops and reconnects continues the same race; a game server crash doesn't end or reset the race

Below the line: chat, ratings, spectators, detailed anti-bot systems

### Non-functional requirements

- **Live:** others' progress shows \~200 ms after a keystroke, worst case 200 ms + 2 × one-way network latency (100 ms batch + 100 ms tick)
- **Fair:** finish order doesn't depend on a player's network latency (up to \~150 ms one-way); a cheater can't claim an impossible time
- **Resilient:** a server crash costs players a few seconds of frozen opponent progress, not their race
- **Scale (assumed):** 1M concurrent players at peak, races \~1 min, 5 players each → \~200k concurrent races, \~3,300 races start per second

### API

- POST /matchmaking {mode, room_code?} → {race_id, server_url, token}
- WebSocket wss://{server}/race/{race_id}?token=…
  - server → client: {race: passage, players, start_at (server time)}, {positions: [player, chars_correct, wpm]} every 100 ms, {result}
  - client → server: {ping} (clock sync), {keys: [(char, ms_since_start)]} every 100 ms, {resume: full keystroke log}
  - each tick carries the player's signed ack, and resume sends the last one back (DD3)
- GET /races/{race_id}/server → {server_url, token} (after a server crash, DD3)
- GET /players/{id}/history · GET /leaderboard?period=day

### Entities

- **race** (Redis while running, written at start and on reassignment): race_id, passage_id, players, start_at, server_id, epoch
- **result** (Postgres): (race_id, player_id) PK, epoch, finish_ms, wpm, accuracy, flagged
- **passage**: passage_id, text

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · join:** the API puts the player in an open race row, or creates one

**Core 2 · progress:** each client posts its position every second and polls everyone else's

**Core 3 · results:** a client posts "finished" with its time; the API ranks rows

**Core 4 · reconnect:** the client starts polling again; the race lives in Postgres

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. Polling every second makes opponents jump and lag by up to 2 s; 1M players polling and posting is 2M requests/s into one database
2. Finish times come from the client as one number: a player can type anything or claim any time, and the start isn't the same moment for everyone
3. Moving race state to a stateful server for speed means a server crash would lose the race

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Live progress: one game server per race

![Step 1 · DD1 Live progress: one game server per race](diagrams/step-1.png)

#### DD1 · Show every racer's position within 200 ms

**Problem:** polling a database can't give smooth, 200 ms progress for 1M players

**Changed:** the matchmaker assigns each race to one game server; all its players hold a WebSocket to that server, which keeps the race in memory and broadcasts positions

- The matchmaker groups players (quick match waits up to 5 s for 5 players, then starts with fewer), picks the least-loaded game server, writes race metadata (players, passage, start_at, server) to Redis at start, and returns the server's address
- The client sends the keys typed in the last 100 ms with their times; the server checks them against the passage, updates the player's position, and every 100 ms sends one message with all positions to everyone in the race
- The client draws its own typing at once, and animates opponents smoothly between updates
- Results go to Postgres once per player per race; the leaderboard is a Redis sorted set, as in chess

**Size:** 1M players × 10 messages/s up ≈ 10M small messages/s in, the same out (one combined message per player per tick). A game server holds \~20k connections (\~4k races), so \~50 servers, \~200k messages/s each in and out. Postgres: 3,300 races/s × 5 results ≈ 17k inserts/s, batched; \~100 B per row, and assuming the daily average is \~1/3 of peak, ≈ 500M rows ≈ 50 GB/day, partitioned by day (\~4.5 TB for 90 days online)

**When things fail:** see DD3; a slow client only delays its own updates: each socket has a small send queue that keeps only the latest positions message, so the tick never waits on one player

**Trade-off:** I chose one server owning each race because positions are tiny and only matter to 5 people, so no shared store is needed in the hot path. Relaying through Redis pub/sub lets any server hold any player, but adds a hop at 10M messages/s; I'd use it only if players of one race had to be on different servers.

**In the interview:** "Polling a database can't give smooth progress, so each race lives in memory on one game server. The matchmaker groups up to 5 players, picks the least-loaded server, writes the race metadata to Redis at start and returns the address. Each client sends the keys typed in the last 100 ms with their times over a WebSocket; the server checks them against the passage and every 100 ms sends one message with everyone's position. The client draws its own typing instantly and animates opponents between updates. I chose one server owning each race over relaying through Redis pub/sub because positions are tiny and only matter to 5 people; I'd use pub/sub only if a race's players had to be on different servers. A slow client only delays itself, because its send queue keeps just the latest message. Here I'd do the math: 1M players times 10 messages is 10M a second each way; at 20k connections per server that's about 50 servers, 200k messages a second each."

### Step 2 · DD2 Fair timing and cheating

![Step 2 · DD2 Fair timing and cheating](diagrams/step-2.png)

#### DD2 · Rank by when you typed, not when your packets arrived

**Problem:** a player with a 300 ms round trip would lose close races if the server timed keys on arrival, and a client that just reports its time can lie

**Changed:** clients sync their clock with the server, start together on server time and stamp each key with time since start; the server ranks by those stamps after checking that they are possible

- **Clock sync:** on connect the client pings 5 times; offset = server time − (send + receive) / 2 from the ping with the lowest round trip. The server sends start_at in server time; each client converts it and starts its countdown at the same real moment
- **Stamps:** each key carries ms since start from the client's monotonic clock; the finish time is the stamp of the last correct character
- **Checks on the server:**
  - the typed text must match the passage (errors and corrections are allowed, the final text must match)
  - stamps only increase, and each batch's stamps must fall in a window set by its arrival: no later than arrival − start (plus 100 ms for clock error), and no earlier than arrival − start − 300 ms (100 ms batch + 150 ms max one-way latency + 50 ms slack), the same fixed allowance for every player, so there is nothing for a client to fake. A stamp outside the window is moved to its nearest edge, never dropped, so normal jitter costs nothing; a stall longer than the slack is charged to that batch (accepted: a long stall is a real network problem, and widening the slack would loosen the cheat bound). A client that stamps keys early to look faster gains at most \~300 ms
  - speed above 220 WPM over 10 s, a whole word in one key event (paste), or a very uniform gap between keys (a bot) flag the result
- **Ranking:** by checked finish time; flagged results show to the player but stay out of the leaderboard until reviewed

**Size:** clock sync is 5 pings per race join; checks are a few comparisons per key, negligible

**When things fail:** a late or early batch (retransmit, jitter) → its stamps are moved to the window's edge, nothing else changes. A client whose clock really jumps (sleep, laptop lid) → stamps go backwards, or 3 batches in a row, arriving at the normal 100 ms pace, land more than 1 s outside the window (a burst after a stall doesn't count) → the server switches that player to arrival time for the rest of the race and marks it

**Trade-off:** I chose client stamps checked against arrival time because they remove latency from the ranking while bounding how much a client can lie (at most \~300 ms faster). Pure server arrival time is simpler and can't be gamed, but punishes far-away players; I'd use it for a casual mode only.

**In the interview:** "Timing keys on arrival would punish a player far from the server, and a client that reports its own time can lie. So the client syncs its clock with 5 pings on connect and starts its countdown from start_at in server time. Each key is stamped with ms since start. The server checks that the text matches and that each batch's stamps fall in a window set by its arrival time, with a fixed 300 ms allowance for batching and latency. A stamp outside the window is moved to its edge, so jitter costs nothing. Speed above 220 WPM, pastes or bot-like even gaps flag the result. I chose checked client stamps over pure arrival time because they remove latency from the ranking; I'd use arrival time for a casual mode. If a clock really jumps, the player falls back to arrival time. Here I'd do the math: 100 ms batch plus 150 ms latency plus 50 ms slack means a cheater gains at most about 300 ms."

### Step 3 · DD3 Fault tolerance: reconnects and server crashes

![Step 3 · DD3 Fault tolerance: reconnects and server crashes](diagrams/step-3.png)

#### DD3 · A race can't pause, so rebuild it from the clients

**Problem:** unlike chess, a race can't pause: players keep typing whatever happens, and a crash must not reset anyone's progress or time

**Changed:** the server stores only the race metadata (at start; a reassignment only changes its server and epoch); each client keeps its full keystroke log and resends it on reconnect; another server rebuilds the race from the logs

- **Player drops:** the race goes on for the others; the player's position stays where it was. On reconnect (same token) the client sends {resume: full log}; the server checks it as in Checking keys nobody saw arrive and the player continues. Their time kept running, which is fair. A player whose socket has been gone 30 s with no result row is marked did not finish (any cause), and the ranking is sent once everyone else has finished or been marked
- **Client keeps typing:** while disconnected, the client keeps accepting keys and stamping them, so a short outage costs nothing; opponents just look frozen on that screen
- **Checking keys nobody saw arrive:** every position tick carries an ack for that player, signed with a key all game servers share: (race_id, player_id, chars confirmed, last checked stamp, running hash of the keys as received, chars and raw client stamps, updated per batch); race and player must match on resume. On resume, the resent log up to the ack must hash to the ack's value (raw stamps, so batches the server moved to a window edge still match), so earlier keys, errors and stamps can't be rewritten; that part is trusted as already checked, with the ack's clamped stamp as the floor for later keys. Keys after it have no arrival time, so their stamps are moved up to at least the ack's stamp, must be at most now − start, pass the speed checks, and are spread out so that part is no faster than the player's own checked pace + 10%; if the unchecked keys (normally a few seconds) change the player's rank, the result is flagged. Dropping the connection on purpose therefore gains nothing
- **Server crash:** game servers heartbeat to the matchmaker (3 replicas) every second; a server that can't reach a majority (2 of 3) for 2 s closes all its sockets. When a majority of replicas have missed 3 heartbeats (3 s), the matchmaker reassigns that server's races to other servers, setting each race's new server and bumping its epoch in Redis with one compare-and-set. Clients ask GET /races/{race_id}/server for the new server, the new server loads the metadata (players, passage, start_at) and the race's result rows already in Postgres, so players who finished stay finished, and each client sends its full log; positions are back within a few seconds
- **Old server comes back:** its epoch is stale, so it can't take the race again
- **Results:** an upsert on (race_id, player_id) that applies only if its epoch is at least the stored one, and a finish time can be replaced only by another finish time, never by did not finish, so a result sent twice is stored once, a stale server's late write can't replace the newer one, and a crash can't erase a real finish. The client keeps its log in local storage until the server acks its result row as committed (batch flush ≤ 100 ms), so a crash before the flush is recovered from the log
- The full log is small: a 300-character passage with stamps is \~2–3 KB, so resending all of it is simpler than tracking checkpoints

**Size:** a crash of one server moves \~4k races and 20k players to 49 others: \~80 races (\~80 KB of metadata from Redis) and \~400 reconnects each. Redis writes: one per race start (3,300/s) plus reassignments, not one per keystroke

**When things fail:** Redis down → new races can't start, running races continue (they don't touch Redis); recovery after a crash then waits for Redis. A majority of matchmaker replicas down → game servers close their sockets after 2 s, so the matchmaker runs as 3 replicas in different zones. Client crashes (tab closed) → its log is gone; the player is did not finish unless the tab reopens within 30 s with the log saved in local storage

**Trade-off:** I chose rebuilding from client logs because a race is short and the clients already hold everything, so the server keeps no per-keystroke state anywhere. Replicating every position to Redis or a standby server would make recovery independent of clients, at \~10M writes/s; I'd do that only if races were long enough that losing a client's log mattered.

**In the interview:** "A race can't pause, so I rebuild it from the clients. Only race setup goes to Redis; each client keeps its full keystroke log and keeps typing through an outage. Every tick carries a signed ack with the chars confirmed and a running hash, so on resume the log up to the ack must match the hash and can't be rewritten; keys after it are capped at the player's own pace plus 10 percent. If a server crashes, the matchmaker sees 3 missed heartbeats and moves its races to other servers, bumping the epoch; clients reconnect and resend logs. Result writes apply only with a current epoch, so a stale server can't overwrite. I chose client logs over replicating positions to Redis because that would be 10M writes a second; I'd switch if races were long. Here I'd do the math: a log is 2 to 3 KB, and one crash spreads 4k races over 49 servers, about 80 races and 400 reconnects each."
