# Game Store Platform · system design, step by step

**Company tags:** `OpenAI`

> Part 2 · Design: purchases write an entitlement once, behind an idempotent order; the client launches with a signed, short-lived entitlement token so play works offline; games ship as encrypted, content-addressed chunks that any CDN cache can serve to everyone, and only owners get the key; updates move only the changed chunks, and big releases are preloaded days early so release day is a key download

Diagrams are Mermaid (GitHub renders them). Orange = new or changed in that step. Card payments work as in [Payment](../payment/README.md) and content-defined chunking as in [Dropbox](../dropbox/README.md) (DD4); this design focuses on what differs: who owns what, launching offline, and shipping 100 GB games to millions of people at once.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Browse and search a store of games, with prices per region
2. Buy a game; it appears in the user's library on every device
3. Download and install a game (tens of GB), pause and resume, and get updates automatically
4. Launch an owned game, also offline for a while; a refund or chargeback takes the game away

Below the line: reviews, friends and chat, multiplayer servers, the developer upload portal (assume builds arrive as files)

### Non-functional requirements

- **Correct ownership:** a paid purchase always grants the game, exactly once; nobody plays a game they don't own (beyond the offline window)
- **Fast downloads:** limited by the user's own connection, not by us, also on release day
- **Available launch:** a store or login outage doesn't stop people playing games they own
- **Scale (assumed):** 150M monthly users, 30M online at peak; 100k games, average install 40 GB; CDN egress \~15 Tbps on average, \~40 Tbps at peak; big sales \~5k orders/s; a big release: 2M preorders × 100 GB

### API

- GET /store/apps?q=&region= · GET /store/apps/{app_id}
- POST /orders {app_ids, payment_method, idempotency_key} → {order_id, state}
- GET /library → owned app_ids
- POST /apps/{app_id}/launch-token {device_id} → signed token (user, app, device, expires)
- GET /apps/{app_id}/branches/{branch}/manifest → latest build's manifest (file list, chunk hashes)
- GET /apps/{app_id}/depot-key → key to decrypt the chunks (owners only, and not before release_at)
- GET cdn/chunks/{hash} (public, cacheable)

### Entities

- **app**: app_id, title, prices by region, release_at, current build per branch (public, beta)
- **order** (Postgres, sharded by user_id): order_id (embeds the user's shard), user_id, idempotency_key (unique per user), amount, state (created / fulfilled / refunded / failed)
- **order_item** (same shard): order_id, user_id, app_id, open (true while the order is created); unique (user_id, app_id) where open
- **entitlement** (Postgres, sharded by user_id): (user_id, app_id) PK, source order_id, state (active / revoked), granted_at
- **build**: build_id, app_id, manifest uri; **manifest**: files → list of (chunk hash, offset, size)
- **chunk** (object store + CDN): hash → encrypted, compressed bytes (\~1 MB)

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CL[Client app] -- "browse, buy, library" --> API[API servers]
  API --> PG[(Postgres: apps, orders, library)]
  API -- "charge card" --> PSP[Payment provider]
  CL -- "download game zip" --> FS[File servers]
  CL -- "launch: do I own it?" --> API
```

#### Step 0: works, but has problems

**Core 1 · store:** the API reads the catalog from Postgres

**Core 2 · buy:** the API charges the card and adds the game to the library in the same request

**Core 3 · download:** the client downloads one zip per build from our file servers

**Core 4 · launch:** the game asks the API whether the user owns it each time it starts

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A timeout after the charge leaves the user charged with no game, and a retry charges twice; every launch needs our API, so an outage stops everyone playing
2. 40 GB zips from our own servers at 15 Tbps is impossible, and every update re-downloads the whole game
3. On release day 2M people want 100 GB at the same hour: 200 PB in a few hours is far beyond any CDN

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Buy once, own everywhere, launch offline

```mermaid
flowchart LR
  CL[Client app] -- "POST /orders + idempotency key" --> ORD[API servers: POST /orders]:::new
  ORD -- "charge, keyed by order_id" --> PSP[Payment provider]
  PSP -- "webhook: paid" --> ORD
  ORD -- "confirmed → grant once" --> ENT[(Postgres: orders, entitlements)]:::new
  REC[Reconciler]:::new -- "orders stuck in created" --> PSP
  CL -- "launch token, cached on device" --> TOK[API servers: sign launch token]:::new
  TOK --> ENT
  classDef new stroke:#f60,stroke-width:3px
  class ORD,ENT,REC,TOK new
```

#### DD1 · Every paid order grants the game once, and launch works offline

**Problem:** a charge and a library row can't commit together, so a crash between them loses the game or charges twice; launching through our API ties every running game to our uptime

**Changed:** an order state machine with an idempotency key; the entitlement is granted when the payment is confirmed, in the same transaction that marks the order fulfilled; launch uses a signed token the client keeps

- **Order:** POST /orders inserts the order with (user_id, idempotency_key) unique, so a retried click returns the same order. A reload sends a new key, so the same transaction also checks per app: if the user owns the app it rejects, and the unique (user_id, app_id) index on open order_items makes it return the existing open order if it has the same apps, otherwise 409 naming the app already in an open order. The charge goes to the payment provider with order_id as its idempotency key, so a retry never charges twice
- **Grant:** when the provider confirms (response or webhook, whichever comes first; the webhook carries only order_id, whose shard prefix routes it to the user's shard), one transaction sets the order to fulfilled and inserts the entitlements (ON CONFLICT: reactivate a revoked row, otherwise do nothing); the second confirmation finds the order fulfilled and does nothing; a paid confirmation for an order already failed (the reconciler closed it just before the charge landed) → refund it (key "refund:"+order_id), since the user may have bought again. Order and entitlements live on the same user shard, so the transaction stays local
- **Reconciler:** every minute it asks the provider about orders older than 5 min still in created; paid ones are granted, failed ones closed, and if the provider has no charge after 30 min (the API crashed before charging) the order is closed as failed, so the user can buy again. A user is never charged without a game for more than a few minutes
- **Library:** read from the user's shard, cached on the client; a gift writes the entitlement on the receiver's shard after the buyer's order is fulfilled, through an outbox row in the buyer's transaction
- **Launch token:** the client asks for a token per (app, device): signed by our key, valid 14 days, refreshed in the background whenever the client is online. The game's launcher checks the signature and expiry locally with our public key, so launch needs no network
- **Refund or chargeback:** the order goes to refunded and the entitlement to revoked; the API stops renewing the token, so the game stops launching within the token's lifetime, at once if the client is online (the client checks the library on start)

**Size:** sale peak 5k orders/s → \~20k Postgres writes/s across user shards (order and order_item insert, state change, entitlement); library reads come from client caches. Tokens: 30M online users, \~5k launches/s, refreshed once a day per owned-and-played game, a few thousand signatures/s. Store reads: the catalog is small (100k apps) and public per region, so app pages and search results come from CDN and in-memory caches keyed by app and region (a sale brings \~100× the order rate in reads, \~500k/s); the price is re-read from Postgres only at POST /orders, and the "owned" badge comes from the client's cached library

**When things fail:** payment provider slow → orders wait in created and the reconciler finishes them; a reload and a second Buy → the open-order index returns the first order, so no second charge; API down → games keep launching on cached tokens for up to 14 days; a stolen token works only on its device_id, which is bound to the client's device key

**Trade-off:** I chose a signed 14-day token over checking ownership at each launch because it lets people play through our outages and offline, at the cost of a refunded game launching for up to 14 days on a device that stays offline. I'd shorten it only for games with in-game purchases, where the server checks anyway.

**In the interview:** "An idempotent order, one open order per user and game, grants the entitlement in the same transaction that marks it done; a reconciler finishes stuck orders, and a signed 14-day token lets games launch through our outages."

### Step 2 · DD2 Ship 40 GB games and small updates through a CDN

```mermaid
flowchart LR
  DEV[Developer build upload] --> BLD[Build pipeline: chunk, compress, encrypt]:::new
  BLD -- "chunks by hash" --> S3[(Object store: chunks)]:::new
  BLD -- "manifest" --> PG[(Postgres: apps, builds)]
  S3 --> CDN[CDN caches + origin shield]:::new
  CL[Client app] -- "manifest + depot key (owners)" --> API[API servers]
  CL -- "GET /chunks/hash, many in parallel" --> CDN
  classDef new stroke:#f60,stroke-width:3px
  class BLD,S3,CDN new
```

#### DD2 · Downloads as fast as the user's connection, updates only what changed

**Problem:** one zip per build can't be cached per user, can't resume well, and makes every update a full download

**Changed:** each build is split into content-addressed chunks, encrypted with a per-game key and served by a CDN; a manifest lists the chunks; the client downloads only chunks it doesn't have

- **Build pipeline:** cuts each file with content-defined chunking (\~1 MB average, as in Dropbox), compresses each chunk, encrypts it with the game's depot key (one key for all builds, nonce derived from the plain chunk's hash, so the same content always gives the same bytes) and names it by the hash of its encrypted bytes. Chunks already stored from earlier builds are skipped. The manifest lists each file as an ordered list of chunk hashes
- **Encrypted and public:** chunk URLs need no signature, so one cached copy at a CDN edge serves every user nearby. Only owners can use them: the depot key comes from the API after an entitlement check (for an unreleased game, not before its release time, DD3) and is stored on the client
- **Install:** the client fetches the manifest, downloads missing chunks 8–16 at a time, checks each hash, and writes files into a staging area; a resumed download only fetches chunks not yet on disk. Only files whose chunk lists changed are staged; unchanged files stay in place. Once every staged file passes its hash check, the client swaps the changed files in by rename, with a small journal so a crash mid-swap resumes the swap; a half-done update never breaks the game, and the extra disk needed is the size of the changed files, not a second copy of the game
- **Update:** the client compares the new manifest with the installed one and downloads only new chunks; content-defined boundaries mean an edit in the middle of a 10 GB file changes a few chunks, not everything after it. Unchanged chunks are copied from the old files
- **CDN:** several CDN providers plus our own caches at big ISPs, an origin shield in front of the object store so a cache miss at 1,000 edges becomes one origin read

**Size:** 15 Tbps average egress ≈ 160 PB/day, nearly all CDN hits (a popular game's chunks are on every edge); origin reads are only misses, \~1–2%. Catalog: 100k games × a few builds × \~40 GB, with dedup across builds ≈ 10 PB in the object store. A typical patch is 1–5 GB instead of the full 40 GB

**When things fail:** a CDN provider degrades → the client gets 3 CDN hostnames ranked by the API and switches per chunk on errors or slow speed; a corrupted chunk fails its hash check and is fetched again from another host

**Trade-off:** I chose encrypted, unsigned chunks so caches are shared across all users, and ownership is enforced by who gets the key. Signed per-user URLs are the usual way to protect files, but each URL would be a separate cache entry or need edge validation; I'd use them only for content that must never leave our servers, since an owner can always share the key.

**In the interview:** "Builds are split into content-defined, encrypted chunks named by hash and served by a CDN to everyone; only owners get the key, and an update downloads just the chunks whose hashes changed."

### Step 3 · DD3 Release day and big patches

```mermaid
flowchart LR
  API[API servers: manifest visibility per branch, preload_at, switch_at, rollout %]:::new -- "preload, patch prefetch, staged rollout" --> CL[Client app]
  CL -- "preload encrypted chunks" --> CDN[CDN caches + origin shield]
  CRON[Cron job]:::new -- "warm popular chunks" --> CDN
  CL -- "at unlock time: depot key, cached in memory" --> API
  classDef new stroke:#f60,stroke-width:3px
  class API,CRON new
```

#### DD3 · Release day is a key download, not 200 PB

**Problem:** 2M preorders × 100 GB = 200 PB; in the first 2 hours that is \~220 Tbps, about 5× our peak; a big patch for a game with 10M players causes the same spike

**Changed:** preorder owners download the encrypted game days before release; at unlock time they only fetch the depot key. Mandatory patches are prefetched the same way and switched on at once; optional ones roll out in stages

- **Preload:** 3–7 days before release the build is published; owners' clients download it in the background (they can't decrypt it yet). The depot key unlocks at the release time; that is a few KB per user
- **Key at unlock:** the key is the same for every owner, so the API (the same GET /apps/{app_id}/depot-key as in DD2) checks the entitlement and returns it from memory; 2M requests spread by 0–180 s of client jitter ≈ 10–20k/s
- **Warming:** a cron job pushes the build's chunks to the origin shield and the CDN's mid-tier caches before preload opens, so the first wave doesn't all miss at once
- **Late buyers:** people who buy on release day still download; they are a fraction of preorders, and their chunks are already hot at every edge
- **Mandatory patches:** for an online game where every player must switch at the same moment, the API reuses preload: it publishes the new manifest 12 h before the patch time, clients prefetch the changed chunks in the background, and at the patch time the branch's current build switches (owners already hold the depot key). Players who were offline download at launch, like late buyers
- **Optional patches:** the API makes the new manifest visible to 1% of clients, then 10%, then everyone over an hour, and stops on crash reports. Clients that aren't playing download it in their own off-peak window; clients that launch the game get it first, so people waiting to play are served before background updates
- **Throttle:** when egress nears the CDN contract limit, the API tells background downloads to slow down (the client caps its own rate), so foreground downloads keep their speed

**Size:** preload: 200 PB over 5 days ≈ 3.7 Tbps extra, a quarter of the average. Without preload the first 2 hours would need \~220 Tbps. Patch of 5 GB × 10M players ≈ 50 PB; mandatory, prefetched over 12 h ≈ 9 Tbps, and the patch moment moves only manifests; optional, over 24 h ≈ 4.6 Tbps, with the first hour capped by the staged rollout

**When things fail:** a broken optional patch → stop the rollout at 1–10%; a broken mandatory patch → don't switch the build, the prefetched chunks just go unused; clients keep the old build because a new one replaces it only after a full check. The API is down at unlock → clients retry with backoff and the unlock moves a few minutes; nothing downloaded is lost

**Trade-off:** I chose preload with a delayed key because it moves almost all release traffic to the days before, when there is spare capacity. Peer-to-peer sharing between clients is the other way to absorb a spike and costs us nothing per byte, but upload from home connections is slow and needs NAT traversal; I'd add it only in regions with weak CDN presence.

**In the interview:** "Owners preload the encrypted build days early and only fetch the key at release, the CDN is warmed beforehand, mandatory patches are prefetched before the switch time, and optional ones roll out in stages."
