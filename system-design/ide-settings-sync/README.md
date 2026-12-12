# Code Editor Settings Sync · system design, step by step

**Company tags:** `Cursor`

> Part 2 · Design: settings are stored as raw layers (team-enforced, user, team default, built-in), each scope with its own gap-free sequence number, and every editor resolves them locally from a cached copy, so it works offline; user edits are per-key and win by a hybrid logical clock, which makes a resent push a no-op; team edits are online, compare-and-set and one atomic publish; a small change notice goes to every open editor over WebSocket gateways, and the per-scope cursor fixes lost, late or duplicate notices; a bad team push is undone by a forward rollback publish

Diagrams are Mermaid. Orange = new or changed in that step. A change log per scope read by cursor, with push notices as hints, works as in [File sync](../dropbox/README.md); WebSocket gateways that route through Redis and catch up by sequence number as in [Chat / Instant Messaging](../chat-messaging/README.md). This design focuses on what differs: the value an editor uses comes from four layers owned by different people, users edit offline on several machines, and one team push reaches tens of thousands of running editors.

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

- **scope** (Postgres): scope_id PK (user:id or team:id), seq; a user row also holds its team list and directory_version; a team row holds org_id and priority (an org admin's priority change bumps the team seq and is logged like any change, so editors get it with the team's layers)
- **setting** (Postgres): (scope_id, layer, key) PK, layer = user / enforced / default, value (JSON) or tombstone, key_seq, hlc, device_id, actor
- **change_log** (Postgres, append-only): entry_id PK, (scope_id, seq) index, layer, key, old_value, new_value, actor, device_id, hlc, op (edit / delete / rollback / migration / membership), outcome (applied / superseded), publish_id, comment; unique (scope_id, layer, key, device_id, hlc); unique (scope_id, publish_id, layer, key); pulls read applied rows only
- **team_role** (Postgres, copied from the org directory): (team_id, user_id) → member / editor / admin
- **schema** (versioned file, shipped in the editor build and served by the API): key → type, built-in default, layers allowed, merge rule across teams, renamed_from with a conversion, deprecated_in

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  ED[Editors] -- "startup + poll every 5 min: effective settings" --> API[Settings API]
  ED -- "PUT whole user JSON" --> API
  AD[Team admin console] -- "PUT whole team JSON" --> API
  API -- "merge layers on read" --> PG[(Postgres: one JSON per user and team)]
```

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

```mermaid
flowchart LR
  ED[Editor: cached layers + resolver]:::new -- "pull changes after vector" --> API[Settings API: role and membership checks]:::new
  AD[Team admin console] --> API
  API -- "one transaction per scope: rows, seq, change log" --> PG[(Postgres: scope, setting, change_log, team_role)]:::new
  DIR[Org directory] -- "membership and role events" --> API
  API -- "explain + dry run, same resolver" --> RES[Resolver library]:::new
  classDef new stroke:#f60,stroke-width:3px
  class ED,API,PG,RES new
```

#### DD1 · The editor resolves raw layers, and a vector of per-scope versions says exactly what it used

**Problem:** the editor needs the layers themselves to work offline and to show where a value came from; we need versions that tell an editor whether it is stale, without making every write in the system contend on one counter

**Changed:** the server stores and serves raw layers; the editor caches them and resolves locally; each scope has its own gap-free seq, and an editor's version is the vector of the seqs it holds

- **Resolution, per key:** (1) any of the user's teams enforces it → enforced value; (2) else the user set it → user value; (3) else any team has a default → that default; (4) else the built-in default from the schema. With several teams in (1) or (3), the key's merge rule decides: "most restrictive" for security keys (privacy mode on beats off, allowed AI models = intersection), otherwise the team with the higher priority set by the org admin, team_id as tie-break. A tombstone means "not set" in that layer
- **One resolver:** a small library used by the editor, by the explain endpoint and by the admin dry run (DD3), so the answer is the same everywhere; the editor shows a lock and "enforced by team X" next to an enforced key
- **Versions:** a change to a scope locks its scope row, sets seq + 1, writes the setting rows with key_seq = seq and one change_log row per key, in one transaction; so each scope's history has no gaps. The editor holds v = {user: 57, team_a: 12, team_b: 4} plus its schema version, and the effective settings are a pure function of the layers at v; telemetry and bug reports carry v plus the few unsent outbox edits (DD2), which the resolver also applies, so support can rebuild them. Per scope, not one global counter: a team push changes only that team's number, and an editor syncs only scopes it belongs to
- **Membership:** the org directory (from SSO provisioning) sends join, leave and role events; the API writes the user's team list into the user row only if directory_version is newer (events can repeat or arrive out of order) and bumps the user seq like any change. An editor that sees a new team in its user layer fetches that team's snapshot and adds it to v; a team that disappears is dropped from v and its enforced values stop applying at the next resolution
- **Auth:** team_role is checked in the write transaction: admins edit enforced values, editors and admins edit defaults, members read; the schema marks keys user-only (a team can't set them) or team-only. Reads of a team's layers require membership, checked on each pull
- **Audit:** every change is a change_log row with old and new value, actor, device, op and publish comment; team history is kept forever, user history 90 days

**Size:** settings rows: users 20M × 40 × 100 B = 80 GB, teams 300k × 100 × 100 B = 3 GB; change log: users 20M/day × 200 B = 4 GB/day, × 90 days = 360 GB; teams 50k publishes × 5 × 200 B = 50 MB/day ≈ 18 GB/year; total \~460 GB, which fits one Postgres primary with 2 replicas, one of them synchronous. Every write touches a single scope, so sharding by scope_id later is easy; I'd do it past \~2 TB or \~10k writes/s

**When things fail:** the primary fails → the synchronous replica takes over in \~30 s with every committed seq (an async one could lose seq 58 that an editor already holds, and a new 58 would then be dropped as a duplicate); editors keep working from their cache and queue edits (DD2); a directory event is lost → a nightly diff against the directory re-sends it; an editor gets a notice for a team it just left → the team is not in its team list, so it is ignored

**Trade-off:** I chose to resolve in the editor from raw layers over the server returning one effective blob, because the editor must resolve its own offline edits and show where each value came from. Resolving only on the server keeps clients thin and has one code path; I'd choose it for a browser-only product that is always online.

**In the interview:** "The server stores four raw layers with a gap-free seq per user and per team, the editor caches them and resolves locally with one shared resolver, and its version vector of per-scope seqs says exactly which settings it used."

### Step 2 · DD2 Offline edits and the sync protocol

```mermaid
flowchart LR
  ED[Editor: per-key edits in a disk outbox, hybrid clock]:::new -- "POST /sync batch" --> API[Settings API: normalize keys, last writer per key]:::new
  API -- "lock user row, compare hlc, seq + 1 once" --> PG[(Postgres: setting, change_log)]
  SCH[Schema: renames and conversions]:::new --> API
  AD[Team admin console: online only] -- "PATCH with base_seq per key" --> API
  MIG[Backfill job: old key names]:::new --> API
  classDef new stroke:#f60,stroke-width:3px
  class ED,API,SCH,MIG new
```

#### DD2 · Offline edits merge per key, a resent push changes nothing, and old editors keep working

**Problem:** a laptop edits settings for a week offline while a desktop edits online; when the laptop reconnects neither side's newer change may be lost, a push may be sent twice, and editors months old must still read and write renamed keys

**Changed:** every edit is one key with a hybrid logical clock (hlc) stamp; the server keeps the newer stamp per key; team edits are online compare-and-set; the server normalizes keys to the current schema on write and adds old names on read

- **Edits are per key:** a change in the settings UI, or a diff of the settings file against the cache, becomes {key, value or deleted, hlc, device_id} in an on-disk outbox; two edits of one key offline keep only the last. The editor resolves cached layers + outbox, so it works with no network, and only edits are ever sent, never whole documents
- **Clock:** hlc = (time, counter), where time is the local clock corrected by the offset to the server time seen on the last response, never below the last hlc used or received. The server refuses an edit stamped more than 60 s ahead of its own clock; it was not applied, so the editor shifts the original stamp, and its last hlc, by how much its offset changed since the edit was stamped, and resends, which keeps the edit's real-time order
- **Conflict rule:** per key, the higher (hlc, device_id) wins. So the change made last in real time wins, whichever machine reconnects first: the laptop's week-old edit loses to the desktop's edit from an hour ago. Maps and sets are split into key paths (keybindings/command, files.exclude/pattern) so two machines adding different entries both survive; an ordered list is one value
- **Idempotent push:** one transaction per batch locks the user row and compares each edit with the stored row: higher → applied (row updated, logged); equal → duplicate (already applied, nothing happens); lower → superseded (logged once thanks to the unique (scope, layer, key, device, hlc), and the editor shows "replaced by a newer change from your other machine" if the values differ). Seq + 1 once if anything was applied; the response has every change after the editor's v, so it ends with the winning values. A lost response means a resend, and every edit comes back duplicate. Two machines pushing at once serialize on the row lock, and since the rule is per key and order-free, the result is the same either way
- **Deletes:** tombstones kept 90 days so an old offline set can't bring a key back; edits stamped older than 90 days are superseded, and an editor whose v is older than 90 days gets a full snapshot instead of changes
- **Team edits:** online only, with base_seq per key; if a key's key_seq moved, the whole publish is refused with 409 and the console shows the other admin's change. Silent last-writer is wrong here because one publish hits thousands of people. A retried publish is looked up by publish_id first (unique per scope, layer and key) and gets the first result, not a 409
- **Schema evolution:** a key's type never changes in place; a new type is a new key with renamed_from and a conversion. The server rewrites edits to old names into the new key, keeping their hlc, so the clock rule still picks between old and new editors; for an editor with an older schema version it also sends the value under the old name, when the conversion has an inverse (a notice carries its schema version, and an older editor pulls instead of applying it inline). Editors keep keys they don't know untouched and skip them in resolution, and since they only send edits, an old editor can never delete a newer key. A backfill job moves stored old-name rows through the same write path with their original hlc, so rerunning it changes nothing

**Size:** \~700 edit batches/s at peak, each one row lock and \~a few dozen row reads, easy for one primary; a week offline is \~30 distinct keys after collapsing, one push of a few KB; a superseded edit is rare (two machines changing the same key while one is offline)

**When things fail:** the response is lost → the resend is all duplicates; the laptop clock is an hour ahead → its edits are refused and re-stamped an hour earlier instead of winning for an hour; an old editor writes a renamed key → stored under the new key; a team publish races another admin → 409, nothing half-applied

**Trade-off:** I chose last writer per key by hybrid clock over version vectors per key that detect true concurrency and ask the user, because settings are small, independent values and the last change you made is almost always what you want. Per-key version vectors with a conflict prompt are better for values that are costly to lose, like long snippets; I'd add them for those keys only.

**In the interview:** "Every edit is one key stamped with a server-corrected hybrid clock, the server keeps the higher stamp per key so offline machines merge and a resent push is a no-op, team edits are compare-and-set, and renamed keys are normalized on write and translated back for old editors."

### Step 3 · DD3 Change fan-out to open editors, and safe team pushes

```mermaid
flowchart LR
  API[Settings API] -- "after commit: scope, from_seq, to_seq, small changes" --> PS[Redis sharded pub/sub]:::new
  PS --> GW[WebSocket gateways, long-poll fallback]:::new
  GW -- "notice" --> ED[Editors: one sync loop, apply in seq order]:::new
  GW -- "seqs: hello from primary, every 10 min from replicas, batched" --> PGR[(Postgres)]
  ED -- "gap or big change: pull after jitter" --> API
  ED -- "applied team seq, startup errors" --> TEL[Telemetry]:::new
  TEL -- "error spike per publish: alert" --> AD[Team admin console: dry run, rollback]:::new
  AD --> API
  classDef new stroke:#f60,stroke-width:3px
  class PS,GW,ED,TEL,AD new
```

#### DD3 · Every open editor hears about a change in seconds, and a bad team push is undone the same way

**Problem:** 4M open editors; one publish of a 50k-member team must reach \~40k of them at once; notices can be lost, late, duplicated or out of order; a bad push must be undone fast

**Changed:** notices go through pub/sub and WebSocket gateways as hints; the seq cursor decides what to apply; a periodic check repairs lost notices; a team push gets a dry run, and a rollback is just a new publish

- **Subscribe:** each connection subscribes to its user scope and each of its teams, checked against membership; a gateway subscribes once per scope to Redis sharded pub/sub. Windows of one editor app share one connection. When a membership notice arrives on the user channel, the gateway re-subscribes that connection itself, so a removed user stops getting team notices even if the client misbehaves
- **Publish:** after the commit, the API publishes {scope, from_seq, to_seq, changes if under 4 KB}; a typical team publish (\~5 keys, \~500 B) carries its changes inline, so no editor needs to pull
- **Apply:** one sync loop per editor handles everything for a scope in order: to_seq ≤ v → duplicate or late, drop; from_seq = v with changes → apply, v = to_seq; anything else (a gap, or no inline changes) → pull after v. So a notice that arrives late, twice or before an earlier one never applies anything twice or skips anything. For a team over 1k members a pull waits a random 0–20 s
- **Catch-up:** on hello the gateway subscribes first, then reads the current seqs from the primary and sends them back, so the editor pulls any scope it is behind on and anything committed after that read arrives as a notice. Pub/sub drops messages, and the API can crash between commit and publish, so every 10 min the gateway reads the seqs of its subscribed scopes from a replica, batched; the gateway can't see each editor's v (editors pull over HTTP), so for each scope ahead of the last seq it forwarded it sends a notice with no changes, which up-to-date editors drop and behind ones turn into a pull; when its Redis connection drops it resubscribes and runs that check at once for the scopes on that shard
- **Dry run:** before a team publish the console runs the shared resolver on a sample of members and shows what changes for them, which user values become shadowed, and conflicts with other teams' enforced values; the schema rejects wrong types
- **Watch:** editors report each (team, seq) they applied and any startup error; an error rate per publish above the baseline alerts the team admins with a one-click rollback. Not automatic, because an enforced security setting should not be undone by a metric. A value an editor's schema rejects is skipped (falls to the next layer) and reported, except enforced keys marked fail-closed, which take their most restrictive value
- **Rollback:** POST /rollback {to_seq} reads the change log after to_seq and, for each layer and key changed since, takes the old_value of its first change after to_seq (a tombstone if it was unset); it writes them all as one new publish at seq + 1, op rollback, under the team row lock. It is forward-only, so editors see an ordinary change, and the audit shows both the bad push and its undo

**Size:** 4M connections at 50k per gateway ≈ 80 gateways; heartbeats every 60 s ≈ 67k/s (\~830/s per gateway); user notices \~700/s × 1.3 ≈ 900 frames/s; the largest team: 50k × 60% online × 1.3 ≈ 40k connections, one message to ≤ 80 gateways, out in under a second; a change too big to inline → 40k pulls over 20 s ≈ 2k/s × 10 KB ≈ 20 MB/s, cached per (team, seq) in the API; the 10-min check: 4M × \~2.5 scopes ÷ 600 s ≈ 17k seqs/s, in batches of 1,000 ≈ 17 queries/s on replicas

**When things fail:** a gateway dies → its 50k editors reconnect with 1–30 s jitter (\~1.7k hellos/s) and catch up by v; a Redis shard fails over → notices on it are lost for \~10 s, gateways resubscribe and run the seq check at once, so only behind editors pull; the API crashes after commit → the 10-min check or the next change on that scope delivers it; a bad push → one rollback reaches online editors in seconds and offline ones on reconnect

**Trade-off:** I chose pub/sub notices as hints plus a cursor check over a durable queue per editor, because the change log already is the durable record, so a lost notice costs at most 10 min and no new storage. A durable queue per connection gives guaranteed prompt delivery; I'd use it only if a setting had to take effect within seconds everywhere. I also chose one-click rollback over a staged percentage rollout of each push, which would need a hash bucket per user in resolution; I'd add it if bad pushes became common.

**In the interview:** "After each commit a small notice with from and to seq goes through pub/sub and WebSocket gateways; the editor applies it only if it continues its cursor and otherwise pulls, a 10-min check repairs lost notices, and a bad team push is undone by a rollback that is just a new publish restoring the old values."
