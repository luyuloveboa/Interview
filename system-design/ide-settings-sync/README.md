# Code Editor Settings Sync · system design, step by step

**Company tags:** `Cursor`

PDF: [ide-settings-sync.pdf](ide-settings-sync.pdf)

> Part 2 · Design: settings are stored as raw layers (team-enforced, user, team default, built-in), each scope with its own gap-free sequence number, and every editor resolves them locally from a cached copy, so it works offline; user edits are per-key and win by a hybrid logical clock, which makes a resent push a no-op; team edits are online, compare-and-set and one atomic publish; a small change notice goes to every open editor over WebSocket gateways, and the per-scope cursor fixes lost, late or duplicate notices; a bad team push is undone by a forward rollback publish

A change log per scope read by cursor, with push notices as hints, works as in [File sync](../dropbox/README.md); WebSocket gateways that route through Redis and catch up by sequence number as in [Chat / Instant Messaging](../chat-messaging/README.md). This design focuses on what differs: the value an editor uses comes from four layers owned by different people, users edit offline on several machines, and one team push reaches tens of thousands of running editors.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user's settings (theme, keybindings, AI model, extensions...) follow them to every machine
2. Teams set defaults and enforced values; the value used is resolved with a fixed order: team-enforced > user > team default > built-in. A user can be in several teams
3. The editor starts and edits settings offline; changes sync when it reconnects
4. Running editors pick up changes, including team pushes and team join or leave, without a restart
5. Team admins see who changed what and roll back a bad push; only allowed roles edit team settings

Below the line: per-workspace settings checked into a repo, machine-only settings, extension marketplace, secrets (tokens are never settings)

### Non-functional requirements

- **No silent loss:** every offline edit is applied or reported as replaced by a newer one
- **Fresh:** a change reaches every online editor of that user or team within 30 s (p99); offline editors on reconnect
- **Available:** if the settings service is down, editors keep working from their cache
- **Scale (assumed):** 20M users, 5M daily; peak 3M online × 1.3 editors ≈ 4M open connections; 300k teams, a team user is in 1–3 teams, the largest team has 50k members; \~2k keys in the schema; a user overrides \~40 (\~4 KB), a team sets \~100 (\~10 KB); 5M × 4 edits = 20M user edits/day (\~230/s, peak \~700/s); \~50k team publishes/day of \~5 keys

### API

- GET /sync?v={user: 57, team_a: 12, team_b: 4} → per scope, changes after its seq (or a full snapshot if too old), server time
- POST /sync {device_id, v, edits: [{key, value or deleted, hlc}]} → per edit applied / duplicate / superseded, changes after v, new v
- WebSocket /watch: hello {v} → notices {scope, from_seq, to_seq, changes if small}
- PATCH /teams/{id}/settings {layer: enforced or default, changes: [{key, value or deleted, base_seq}], publish_id} → {seq} or 409 with current values
- POST /teams/{id}/rollback {to_seq, publish_id} · GET /teams/{id}/history?key=&since=

### Entities

- **scope** (Postgres): scope_id PK (user:id or team:id), seq; a user row also holds its team list (which teams the editor fetches) and directory_version (of the last membership event applied)
- **setting** (Postgres): (scope_id, layer, key) PK, layer = user / enforced / default, value (JSON) or tombstone, key_seq, hlc, device_id
- **change_log** (Postgres, append-only): entry_id PK, (scope_id, seq) index, layer, key, old_value, new_value, actor, publish_id; only applied edits and membership changes are logged
- **team_role** (Postgres, copied from the org directory): (team_id, user_id) → member / editor / admin
- **schema** (versioned file, shipped in the editor build and served by the API): key → type, built-in default, layers allowed, merge rule across teams

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · store:** one JSON document per user and per team (enforced + default) in Postgres

**Core 2 · resolve:** on each read the API merges the documents in precedence order and returns one effective JSON

**Core 3 · edit:** the editor PUTs the user's whole document; admins PUT the team's whole document

**Core 4 · update:** editors poll every 5 minutes

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. The editor gets one merged blob: it can't resolve its own edits offline, can't show where a value came from, and nothing says which versions it holds, who changed what, or when a team join or leave should apply
2. Whole-document PUTs: a laptop that was offline overwrites the edits made on another machine, and a retried PUT can undo a newer one
3. 4M editors polling every 5 min is \~13k requests/s, almost all empty, and changes are up to 5 min late; a bad team push reaches everyone with no undo

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Layers, local resolution and version vectors

![Step 1 · DD1 Layers, local resolution and version vectors](diagrams/step-1.png)

#### DD1 · The editor resolves raw layers, and a vector of per-scope versions says exactly what it used

**Problem:** the editor needs the layers themselves to work offline and to show where a value came from; we need versions that tell an editor whether it is stale, without making every write in the system contend on one counter

**Changed:** the server stores and serves raw layers; the editor caches them and resolves locally; each scope has its own gap-free seq, and an editor's version is the vector of the seqs it holds

- **Resolution, per key:** (1) any of the user's teams enforces it → enforced value; (2) else the user set it → user value; (3) else any team has a default → that default; (4) else the built-in default from the schema. With several teams, the schema's merge rule decides: "most restrictive" for security keys (privacy mode on beats off), otherwise the lowest team_id. One small resolver library is shared by the editor and the server, so the answer is the same everywhere; backends that act on a security key (e.g. privacy mode on AI requests) resolve it server-side with it, so a tampered cache can't bypass an enforced value
- **Versions:** a change to a scope locks its scope row, sets seq + 1, writes the setting rows with key_seq = seq and one change_log row per key, in one transaction; so each scope's history has no gaps. The editor holds v = {user: 57, team_a: 12, team_b: 4}. Per scope, not one global counter, so a team push changes only that team's number
- **Membership, roles, audit:** the org directory sends join, leave and role events, each with the user's full list of teams and roles at that version, so the newest event alone is enough; the API updates team_role and the user row's team list in one transaction, only if the event's directory_version is newer than the one the row keeps (events repeat and reorder), and bumps the user seq with a change_log row (layer = membership, key = teams, old and new team list), so a pull or notice tells the editor which team to add to or drop from v. Access checks (team writes, pulls of a team's layers, subscribes) read team_role; the team list only tells the editor which teams to fetch. The change_log row (old and new value, actor) is the audit

**Size:** settings rows: users 20M × 40 × 100 B = 80 GB, teams 3 GB; change log: users 20M/day × 200 B = 4 GB/day, × 90 days = 360 GB; teams \~18 GB/year; total \~460 GB, which fits one Postgres primary with 2 replicas, one of them synchronous. Every write touches one scope, so sharding by scope_id later is easy

**When things fail:** the primary fails → the synchronous replica takes over in \~30 s with every committed seq (an async one could lose a seq an editor already holds); editors keep working from their cache; a lost directory event → a nightly diff re-sends it

**Trade-off:** I chose to resolve in the editor from raw layers over the server returning one effective blob, because the editor must resolve its own offline edits and show where each value came from. Server-only resolution keeps clients thin; I'd choose it for an always-online browser product.

**In the interview:** "The server stores raw layers and the editor caches them and resolves locally, because it must resolve its own offline edits and show where each value came from. Per key: team enforced beats user, user beats team default, then the built-in default; across teams, the most restrictive value wins for security keys. Each user or team scope has its own gap-free seq bumped under its row lock, and the editor's version is the vector of those seqs, so a team push only moves that team's number. Team join and leave bump the user seq with a change log row of the new team list, and stale directory events are dropped by version. If the primary fails, a synchronous replica takes over with every committed seq. I'd pick server-only resolution for an always-online browser product. Here I'd do the math: settings rows are about 83 GB, the user change log 4 GB a day for 90 days is 360 GB, about 460 GB total: one Postgres primary with replicas."

### Step 2 · DD2 Offline edits and the sync protocol

![Step 2 · DD2 Offline edits and the sync protocol](diagrams/step-2.png)

#### DD2 · Offline edits merge per key, and a resent push changes nothing

**Problem:** a laptop edits settings for a week offline while a desktop edits online; when the laptop reconnects neither side's newer change may be lost, and a push may be sent twice

**Changed:** every edit is one key with a hybrid logical clock (hlc) stamp; the server keeps the newer stamp per key; team edits are online compare-and-set

- **Edits are per key:** a change in the settings UI, or a diff of the settings file against the cache, becomes {key, value or deleted, hlc, device_id} in an on-disk outbox; two offline edits of one key keep only the last. The editor resolves cached layers + outbox with the server's rule, so it works offline. hlc = (time, counter), where time is the local clock corrected by the offset to the server time seen on the last response, never below the last hlc used or received
- **Conflict rule:** per key, the higher (hlc, device_id) wins. So the change made last in real time wins, whichever machine reconnects first: the laptop's week-old edit loses to the desktop's edit from an hour ago. Maps are split into key paths (keybindings/command) so different entries both survive. Deletes are tombstones, kept as long as the row (at most one per key), so an old offline set can't bring a key back; an editor whose v is older than the 90-day change log gets a full snapshot
- **Idempotent push:** one transaction per batch locks the user row and compares each edit with the stored row: higher → applied (row updated, logged); equal → duplicate (nothing happens); lower → superseded (the editor shows "replaced by a newer change from your other machine"). Seq + 1 once if anything was applied; the response has every change after the editor's v. A lost response means a resend that comes back all duplicates; two machines pushing at once serialize on the row lock
- **Team edits:** online only, with base_seq per key; if a key's key_seq moved, the whole publish is refused with 409 and the console shows the other admin's change, because one publish hits thousands of people. A retried publish is found by publish_id and gets the first result

**Size:** 20M edits/day ≈ 230/s, \~700 batches/s at peak, each one row lock and a few dozen row reads, easy for one primary; a week offline is \~30 distinct keys, one push of a few KB

**When things fail:** the response is lost → the resend is all duplicates; the laptop clock is an hour fast → the server-time offset corrects its stamps; a team publish races another admin → 409, nothing half-applied

**Trade-off:** I chose last writer per key by hybrid clock over per-key version vectors with a conflict prompt, because settings are small independent values and your last change is almost always what you want. I'd add a prompt only for values costly to lose, like long snippets.

**In the interview:** "Every edit is one key with a hybrid logical clock stamp, and the server keeps the higher stamp per key. So the last change in real time wins: a laptop's week-old edit loses to the desktop's edit from an hour ago. A push locks the user row and marks each edit applied, duplicate or superseded, so a lost response just means a resend that comes back all duplicates. The clock is corrected by the server time from the last response, so a fast laptop clock can't win for an hour. Deletes stay as tombstones, so an old offline set can't revive a key. Team edits are online compare-and-set with base_seq, because one publish hits thousands. I chose last writer per key over a conflict prompt because settings are small and your last change is what you want; I'd prompt for costly values like long snippets. Here I'd do the math: 20M edits a day is about 230 a second, 700 at peak, one row lock each, easy for one primary."

### Step 3 · DD3 Change fan-out to open editors, and safe team pushes

![Step 3 · DD3 Change fan-out to open editors, and safe team pushes](diagrams/step-3.png)

#### DD3 · Every open editor hears about a change in seconds, and a bad team push is undone the same way

**Problem:** 4M open editors; one publish of a 50k-member team must reach \~40k of them at once; notices can be lost, late, duplicated or out of order; a bad push must be undone fast

**Changed:** notices go through Redis pub/sub and WebSocket gateways as hints; the seq cursor decides what to apply; a periodic seq check repairs lost notices; a rollback is just a new publish

- **Subscribe and publish:** each connection subscribes to its user scope and each of its teams, checked against team_role; a gateway subscribes once per scope to Redis sharded pub/sub, and whenever a connection's user scope moves (a notice arrives or the 10-min check below finds it moved) it re-reads that user's teams from team_role and subscribes or unsubscribes. So even if the membership notice is lost, a removed user stops getting team notices, and a new member starts, within 10 min. After the commit, the API publishes {scope, from_seq, to_seq, changes if under 4 KB}; a typical team publish (\~5 keys, \~500 B) carries its changes inline
- **Apply:** one sync loop per editor per scope: to_seq ≤ v → duplicate or late, drop; from_seq = v with changes → apply, v = to_seq; anything else → pull after v. So no notice applies twice or skips anything. For a team over 1k members a pull waits a random 0–20 s
- **Catch-up:** on hello the gateway subscribes first, then sends the current seqs, so the editor pulls any scope it is behind on. Pub/sub drops messages and the API can crash between commit and publish, so every 10 min the gateway reads its scopes' seqs from a replica, batched, and sends an empty notice for any scope that moved; up-to-date editors drop it, behind ones pull
- **Rollback:** POST /rollback {to_seq} takes, for each key changed since to_seq, the old_value of its first change after it (a tombstone if it was unset), and writes them all as one new publish at seq + 1 under the team row lock. It is forward-only, so editors see an ordinary change and the audit shows both the push and its undo

**Size:** 4M connections at 50k per gateway ≈ 80 gateways; the largest team: 50k × 60% online × 1.3 ≈ 40k connections, one message to ≤ 80 gateways, out in under a second; the 10-min check: 4M × \~2.5 scopes ÷ 600 s ≈ 17k seqs/s, in batches of 1,000 ≈ 17 queries/s on replicas

**When things fail:** a gateway dies → its 50k editors reconnect with 1–30 s jitter and catch up by v; a Redis shard fails over → gateways resubscribe and run the seq check at once; the API crashes after commit → the 10-min check or the next change on that scope delivers it

**Trade-off:** I chose pub/sub notices as hints plus a cursor check over a durable queue per editor, because the change log is already the durable record, so a rare lost notice costs at most 10 min and no new storage; notices are lost mainly when a Redis link drops (the gateway resubscribes and runs the seq check at once) or the API crashes between commit and publish, assumed far under 1% of changes, so p99 stays within 30 s. I'd use a durable queue only if a setting had to apply within seconds everywhere.

**In the interview:** "After a commit the API publishes a small notice through Redis pub/sub to the WebSocket gateways: scope, from seq, to seq, and the changes if small. The editor drops a notice it already covers, applies one whose from seq equals its v, and otherwise pulls, so late, duplicate or out-of-order notices never apply twice or skip. Pub/sub drops messages and the API can crash after commit, so every 10 minutes gateways read their scopes' seqs from a replica and send an empty notice for any scope that moved, so only behind editors pull. A bad team push is undone by a rollback that writes the old values as one new publish. I chose hints plus a cursor over a durable queue per editor because the change log is already durable; I'd switch only if a setting had to apply within seconds. Here I'd do the math: 4M connections at 50k per gateway is about 80 gateways; the largest team is about 40k open editors, out in under a second."

#### If there's time

- Renamed keys: a renamed key is a new key plus an alias, so older editors keep working
- Publish preview: run the resolver on a sample of team members before a push
