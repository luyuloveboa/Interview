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
- **Reproducible:** from an editor's version vector and its unsent edits we can rebuild exactly the settings it used (within the 90-day user history)
- **Scale (assumed):** 20M users, 5M daily; peak 3M online × 1.3 editors ≈ 4M open connections; 300k teams, a team user is in 1–3 teams, the largest team has 50k members; \~2k keys in the schema; a user overrides \~40 (\~4 KB), a team sets \~100 (\~10 KB); 5M × 4 edits = 20M user edits/day (\~230/s, peak \~700/s); \~50k team publishes/day of \~5 keys

### API

- GET /sync?v={user: 57, team_a: 12, team_b: 4}&schema=9 → per scope, changes after its seq (or a full snapshot if too old), server time
- POST /sync {device_id, v, edits: [{key, value or deleted, hlc}]} → per edit applied / duplicate / superseded, changes after v, new v
- WebSocket /watch: hello {v} → notices {scope, from_seq, to_seq, changes if small}
- PATCH /teams/{id}/settings {layer: enforced or default, changes: [{key, value or deleted, base_seq}], publish_id, comment} → {seq} or 409 with current values
- POST /teams/{id}/rollback {to_seq, publish_id, comment} · GET /teams/{id}/history?key=&since=
- GET /me/effective?explain=true → each key's value and the layer and team it came from

### Entities

- **scope** (Postgres): scope_id PK (user:id or team:id), seq; a user row also holds its team list and directory_version; a team row holds org_id
- **setting** (Postgres): (scope_id, layer, key) PK, layer = user / enforced / default, value (JSON) or tombstone, key_seq, hlc, device_id, actor
- **change_log** (Postgres, append-only): entry_id PK, (scope_id, seq) index, layer, key, old_value, new_value, actor, device_id, hlc, op, outcome (applied / superseded), publish_id, comment; pulls read applied rows only
- **team_role** (Postgres, copied from the org directory): (team_id, user_id) → member / editor / admin
- **schema** (versioned file, shipped in the editor build and served by the API): key → type, built-in default, layers allowed, merge rule across teams, renamed_from with a conversion, deprecated_in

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

1. The editor gets one merged blob: it can't resolve its own edits offline, can't show where a value came from, and nothing says which versions produced it, who changed what, or when a team join or leave should apply
2. Whole-document PUTs: a laptop that was offline overwrites the edits made on another machine, a retried PUT can undo a newer one, and renaming a key breaks older editors
3. 4M editors polling every 5 min is \~13k requests/s, almost all empty, and changes are up to 5 min late; a bad team push reaches everyone with no undo

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Layers, local resolution and version vectors

![Step 1 · DD1 Layers, local resolution and version vectors](diagrams/step-1.png)

#### DD1 · The editor resolves raw layers, and a vector of per-scope versions says exactly what it used

**Problem:** the editor needs the layers themselves to work offline and to show where a value came from; we need versions that tell an editor whether it is stale, without making every write in the system contend on one counter

**Changed:** the server stores and serves raw layers; the editor caches them and resolves locally; each scope has its own gap-free seq, and an editor's version is the vector of the seqs it holds

- **Resolution, per key:** (1) any of the user's teams enforces it → enforced value; (2) else the user set it → user value; (3) else any team has a default → that default; (4) else the built-in default from the schema. With several teams in (1) or (3), the key's merge rule decides: "most restrictive" for security keys (privacy mode on beats off, allowed AI models = intersection), otherwise the team with the higher priority set by the org admin, team_id as tie-break (priority is the reserved key _priority in the team's default layer, written by the org admin through the same path, so editors get it like any key). A tombstone means "not set" in that layer
- **One resolver:** a small library used by the editor, by the explain endpoint and by the admin preview (DD3), so the answer is the same everywhere; the editor shows a lock and "enforced by team X" next to an enforced key
- **Versions:** a change to a scope locks its scope row, sets seq + 1, writes the setting rows with key_seq = seq and one change_log row per key, in one transaction; so each scope's history has no gaps. The editor holds v = {user: 57, team_a: 12, team_b: 4} plus its schema version, and the effective settings are a pure function of the layers at v; telemetry and bug reports carry v plus the few unsent outbox edits (DD2), which the resolver also applies, so support can rebuild them. Per scope, not one global counter: a team push changes only that team's number, and an editor syncs only scopes it belongs to
- **Membership:** the org directory (from SSO provisioning) sends join, leave and role events; the API writes the user's team list into the user row only if directory_version is newer (events can repeat or arrive out of order) and bumps the user seq like any change. An editor that sees a new team in its user layer fetches that team's snapshot and adds it to v; a team that disappears is dropped from v and its enforced values stop applying at the next resolution
- **Auth:** team_role is checked in the write transaction: admins edit enforced values, editors and admins edit defaults, members read; the schema marks keys user-only (a team can't set them) or team-only. Reads of a team's layers require membership, checked on each pull
- **Audit:** every change is a change_log row with old and new value, actor, device, op and publish comment; team history is kept forever, user history 90 days

**Size:** settings rows: users 20M × 40 × 100 B = 80 GB, teams 300k × 100 × 100 B = 3 GB; change log: users 20M/day × 200 B = 4 GB/day, × 90 days = 360 GB; teams 50k publishes × 5 × 200 B = 50 MB/day ≈ 18 GB/year; total \~460 GB, which fits one Postgres primary with 2 replicas, one of them synchronous. Every write touches a single scope, so sharding by scope_id later is easy; I'd do it past \~2 TB or \~10k writes/s

**When things fail:** the primary fails → the synchronous replica takes over in \~30 s with every committed seq (an async one could lose seq 58 that an editor already holds, and a new 58 would then be dropped as a duplicate); editors keep working from their cache and queue edits (DD2); a directory event is lost → a nightly diff against the directory re-sends it; an editor gets a notice for a team it just left → the team is not in its team list, so it is ignored

**Trade-off:** I chose to resolve in the editor from raw layers over the server returning one effective blob, because the editor must resolve its own offline edits and show where each value came from. Resolving only on the server keeps clients thin and has one code path; I'd choose it for a browser-only product that is always online.

**In the interview:** "The server stores raw layers, not one merged blob, and the editor caches them and resolves locally, because it must resolve its own offline edits and show where each value came from. Per key: team enforced beats user, user beats team default, then the built-in default; across several teams, the key's merge rule decides, most restrictive for security keys, otherwise team priority. Each scope, a user or a team, has its own gap-free seq bumped under its row lock, and the editor's version is the vector of those seqs, so v plus unsent edits rebuilds exactly what it used. If the primary fails, a synchronous replica takes over in about 30 seconds with every committed seq. Server-only resolution is simpler, and I'd pick it for an always-online browser product. Here I'd do the math: settings rows are about 83 GB, the user change log 4 GB a day for 90 days is 360 GB, about 460 GB total: one Postgres primary with replicas."

### Step 2 · DD2 Offline edits and the sync protocol

![Step 2 · DD2 Offline edits and the sync protocol](diagrams/step-2.png)

#### DD2 · Offline edits merge per key, a resent push changes nothing, and old editors keep working

**Problem:** a laptop edits settings for a week offline while a desktop edits online; when the laptop reconnects neither side's newer change may be lost, a push may be sent twice, and editors months old must still read and write renamed keys

**Changed:** every edit is one key with a hybrid logical clock (hlc) stamp; the server keeps the newer stamp per key; team edits are online compare-and-set; the server normalizes keys to the current schema on write and adds old names on read

- **Edits are per key:** a change in the settings UI, or a diff of the settings file against the cache, becomes {key, value or deleted, hlc, device_id} in an on-disk outbox; two edits of one key offline keep only the last. The editor resolves cached layers + outbox, ordering an outbox edit against a pulled value of the same key by hlc as the server does, so it works with no network and already shows the final winner; only edits are ever sent, never whole documents
- **Clock:** hlc = (time, counter), where time is the local clock corrected by the offset to the server time seen on the last response, never below the last hlc used or received. The server refuses a stamp more than 60 s ahead; the editor shifts it by its offset change and resends
- **Conflict rule:** per key, the higher (hlc, device_id) wins. So the change made last in real time wins, whichever machine reconnects first: the laptop's week-old edit loses to the desktop's edit from an hour ago. Maps and sets are split into key paths (keybindings/command, files.exclude/pattern) so two machines adding different entries both survive; an ordered list is one value
- **Idempotent push:** one transaction per batch locks the user row and compares each edit with the stored row: higher → applied (row updated, logged); equal → duplicate (already applied, nothing happens); lower → superseded (logged once thanks to the unique (scope, layer, key, device, hlc), and the editor shows "replaced by a newer change from your other machine" if the values differ). Seq + 1 once if anything was applied; the response has every change after the editor's v, so it ends with the winning values. A lost response means a resend, and every edit comes back duplicate. Two machines pushing at once serialize on the row lock, and since the rule is per key and order-free, the result is the same either way
- **Deletes:** tombstones kept 90 days so an old offline set can't bring a key back; edits stamped older than 90 days are superseded, and an editor whose v is older than 90 days gets a full snapshot instead of changes
- **Team edits:** online only, with base_seq per key; if a key's key_seq moved, the whole publish is refused with 409 and the console shows the other admin's change. Silent last-writer is wrong here because one publish hits thousands of people. A retried publish is looked up by publish_id first (unique per scope, layer and key) and gets the first result, not a 409
- **Schema evolution:** a renamed or retyped key is a new key with renamed_from and a conversion; the server rewrites old-name edits to it keeping their hlc, and sends the old name back to older editors when the conversion has an inverse (they pull instead of applying such notices inline). Old editors keep unknown keys untouched and only send edits, so they can't delete newer keys; a backfill job moves old-name rows through the same write path, so a rerun changes nothing

**Size:** \~700 edit batches/s at peak, each one row lock and \~a few dozen row reads, easy for one primary; a week offline is \~30 distinct keys after collapsing, one push of a few KB; a superseded edit is rare (two machines changing the same key while one is offline)

**When things fail:** the response is lost → the resend is all duplicates; the laptop clock is an hour ahead → its edits are refused and re-stamped an hour earlier instead of winning for an hour; an old editor writes a renamed key → stored under the new key; a team publish races another admin → 409, nothing half-applied

**Trade-off:** I chose last writer per key by hybrid clock over per-key version vectors with a conflict prompt, because settings are small independent values and your last change is almost always what you want. The prompt is better for values costly to lose, like long snippets; I'd add it for those keys only.

**In the interview:** "Every edit is one key with a hybrid logical clock stamp, and the server keeps the higher stamp per key. So the change made last in real time wins, whichever machine reconnects first: a laptop's week-old edit loses to the desktop's edit from an hour ago. A push locks the user row and marks each edit applied, duplicate or superseded, so a lost response just means a resend that comes back all duplicates. The clock is corrected by server time, and a stamp over 60 seconds ahead is refused and re-stamped, so a fast laptop clock can't win for an hour. Team edits are online compare-and-set with base_seq, because one publish hits thousands. I chose last writer per key over a conflict prompt because settings are small and your last change is what you want; I'd prompt for costly values like long snippets. Here I'd do the math: 20M edits a day is about 230 a second, 700 at peak, one row lock each, easy for one primary."

### Step 3 · DD3 Change fan-out to open editors, and safe team pushes

![Step 3 · DD3 Change fan-out to open editors, and safe team pushes](diagrams/step-3.png)

#### DD3 · Every open editor hears about a change in seconds, and a bad team push is undone the same way

**Problem:** 4M open editors; one publish of a 50k-member team must reach \~40k of them at once; notices can be lost, late, duplicated or out of order; a bad push must be undone fast

**Changed:** notices go through pub/sub and WebSocket gateways as hints; the seq cursor decides what to apply; a periodic check repairs lost notices; a team push gets a preview, and a rollback is just a new publish

- **Subscribe:** each connection subscribes to its user scope and each of its teams, checked against membership; a gateway subscribes once per scope to Redis sharded pub/sub. Windows of one editor app share one connection. When a membership notice arrives on the user channel, the gateway re-subscribes that connection itself, so a removed user stops getting team notices even if the client misbehaves
- **Publish:** after the commit, the API publishes {scope, from_seq, to_seq, changes if under 4 KB}; a typical team publish (\~5 keys, \~500 B) carries its changes inline, so no editor needs to pull
- **Apply:** one sync loop per editor handles everything for a scope in order: to_seq ≤ v → duplicate or late, drop; from_seq = v with changes → apply, v = to_seq; anything else (a gap, or no inline changes) → pull after v. So a notice that arrives late, twice or before an earlier one never applies anything twice or skips anything. For a team over 1k members a pull waits a random 0–20 s
- **Catch-up:** on hello the gateway subscribes first, then reads the current seqs from the primary and sends them back, so the editor pulls any scope it is behind on and anything committed after that read arrives as a notice. Pub/sub drops messages, and the API can crash between commit and publish, so every 10 min the gateway reads the seqs of its subscribed scopes from a replica, batched; the gateway can't see each editor's v (editors pull over HTTP), so for each scope ahead of the last seq it forwarded it sends a notice with no changes, which up-to-date editors drop and behind ones turn into a pull; when its Redis connection drops it resubscribes and runs that check at once for the scopes on that shard. Losses are rare (well under 1% of notices), so the 30 s p99 holds; the check bounds the rare tail
- **Preview and bad values:** before a publish the console runs the shared resolver on a sample of members and shows what changes and which user values become shadowed; the schema rejects wrong types. A value an older editor's schema rejects is skipped (falls to the next layer), except enforced keys marked fail-closed, which take their most restrictive value
- **Rollback:** POST /rollback {to_seq} reads the change log after to_seq and, for each layer and key changed since (except _priority), takes the old_value of its first change after to_seq (a tombstone if it was unset); it writes them all as one new publish at seq + 1, op rollback, under the team row lock. It is forward-only, so editors see an ordinary change, and the audit shows both the bad push and its undo

**Size:** 4M connections at 50k per gateway ≈ 80 gateways; heartbeats every 60 s ≈ 67k/s (\~830/s per gateway); user notices \~700/s × 1.3 ≈ 900 frames/s; the largest team: 50k × 60% online × 1.3 ≈ 40k connections, one message to ≤ 80 gateways, out in under a second; a change too big to inline → 40k pulls over 20 s ≈ 2k/s × 10 KB ≈ 20 MB/s, cached per (team, seq) in the API; the 10-min check: 4M × \~2.5 scopes ÷ 600 s ≈ 17k seqs/s, in batches of 1,000 ≈ 17 queries/s on replicas

**When things fail:** a gateway dies → its 50k editors reconnect with 1–30 s jitter (\~1.7k hellos/s) and catch up by v; a Redis shard fails over → notices on it are lost for \~10 s, gateways resubscribe and run the seq check at once, so only behind editors pull; the API crashes after commit → the 10-min check or the next change on that scope delivers it; a bad push → one rollback reaches online editors in seconds and offline ones on reconnect

**Trade-off:** I chose pub/sub notices as hints plus a cursor check over a durable queue per editor, because the change log is already the durable record, so a rare lost notice costs at most 10 min and no new storage. A durable queue gives guaranteed prompt delivery; I'd use it only if a setting had to apply within seconds everywhere.

**In the interview:** "After a commit the API publishes a small notice through Redis pub/sub to the WebSocket gateways: scope, from seq, to seq, and the changes if small. The editor drops a notice it already covers, applies one whose from seq equals its v, and otherwise pulls, so late, duplicate or out-of-order notices never apply twice or skip. Pub/sub drops messages and the API can crash after commit, so every 10 minutes gateways read their scopes' seqs from a replica and send an empty notice for any scope that moved, so only behind editors pull. Before a team publish, the console shows a preview, and rollback writes the old values as one new publish. I chose hints plus a cursor over a durable queue per editor because the change log is already durable; I'd switch only if a setting had to apply within seconds. Here I'd do the math: 4M connections at 50k per gateway is about 80 gateways; the largest team is about 40k open editors, out in under a second."
