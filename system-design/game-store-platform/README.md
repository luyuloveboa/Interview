# Game Store Platform · system design, step by step

**Company tags:** `OpenAI`

PDF: [game-store-platform.pdf](game-store-platform.pdf)

> Part 2 · Design: purchases write an entitlement once, behind an idempotent order; the client launches with a signed, short-lived entitlement token so play works offline; games ship as encrypted, content-addressed chunks that any CDN cache can serve to everyone, and only owners get the key; updates move only the changed chunks, and big releases are preloaded days early so release day is a key download

Card payments work as in [Payment](../payment/README.md) and content-defined chunking (DD2 here) as in [Dropbox](../dropbox/README.md) (its DD3); this design focuses on what differs: who owns what, launching offline, and shipping 100 GB games to millions of people at once.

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
- POST /orders {app_ids, payment_method, idempotency_key} → {order_id, state} · POST /orders/{order_id}/refund · POST /webhooks/payments (provider → us, signed: paid, refunded, chargeback)
- GET /library → owned app_ids with their current (and next) build_id
- POST /apps/{app_id}/launch-token {device_id} → signed token (user, app, device, expires)
- GET /apps/{app_id}/manifest → current build's manifest (file list, chunk hashes) and 3 ranked CDN hostnames; while a mandatory patch is pending, also the next build's manifest and switch time (DD3)
- GET /apps/{app_id}/depot-key → key to decrypt the chunks (owners only, and not before release_at)
- GET cdn/chunks/{hash} (public, cacheable)

### Entities

- **app**: app_id, title, prices by region, release_at, current build_id (plus next build_id and switch_at while a mandatory patch is pending), depot_key (one per game, encrypted under a master key from the API servers' secret config, cached in API memory, returned only after the entitlement and release_at checks); the launch-token signing key is in that secret config too
- **order** (Postgres, sharded by user_id): order_id (embeds the user's shard), user_id, idempotency_key (unique per user), amount, state (created / fulfilled / refunded / failed)
- **order_item** (same shard): order_id, user_id, app_id, open (true while the order is created); unique (user_id, app_id) where open
- **entitlement** (Postgres, sharded by user_id): (user_id, app_id) PK, source order_id, state (active / revoked), granted_at
- **build**: build_id, app_id, manifest uri (object store); **manifest**: files → list of (chunk hash, offset, size)
- **chunk** (object store + CDN): hash → encrypted, compressed bytes (\~1 MB)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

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

![Step 1 · DD1 Buy once, own everywhere, launch offline](diagrams/step-1.png)

#### DD1 · Every paid order grants the game once, and launch works offline

**Problem:** a charge and a library row can't commit together, so a crash between them loses the game or charges twice; launching through our API ties every running game to our uptime

**Changed:** an order state machine with an idempotency key; the entitlement is granted when the payment is confirmed, in the same transaction that marks the order fulfilled; launch uses a signed token the client keeps

- **Order:** POST /orders inserts the order with (user_id, idempotency_key) unique, so a retried click returns the same order. A reload sends a new key, so the same transaction inserts the open order_items first: the unique (user_id, app_id) index makes it return the existing open order if it has the same apps, otherwise 409 naming the app already in an open order. Then it checks ownership and rejects if the user owns an app; checking last means a grant that commits in between is seen. The charge goes to the payment provider with order_id as its idempotency key, so a retry never charges twice. Returning an existing order still in created re-sends the charge with key order_id, so a retry finishes it instead of waiting for the reconciler
- **Grant:** when the provider confirms (response or webhook, whichever comes first; the webhook carries only order_id, whose shard prefix routes it to the user's shard), one transaction sets the order to fulfilled and inserts the entitlements (ON CONFLICT: reactivate a revoked row with this order as its source, otherwise do nothing); the second confirmation finds the order fulfilled and does nothing; a paid confirmation for an order already failed (the reconciler closed it just before the charge landed) → refund it (key "refund:"+order_id), since the user may have bought again. Order and entitlements live on the same user shard, so the transaction stays local
- **Reconciler:** a scheduled job in the API servers; every minute it asks the provider about orders older than 5 min still in created; paid ones are granted, failed ones closed, and if the provider has no charge after 30 min (the API crashed before charging) the order is closed as failed, so the user can buy again. A user is never charged without a game for more than a few minutes
- **Library:** read from the user's shard, cached on the client
- **Launch token:** the client asks for a token per (app, device): signed by our key, valid 14 days, refreshed in the background whenever the client is online. The game's launcher checks locally, with our public key, the signature, the expiry and that the token's device is this machine, so launch needs no network
- **Refund or chargeback:** the order goes to refunded, and the entitlement to revoked only if it came from this order (a refund of a failed order never takes away a newer purchase); the API stops renewing the token, so the game stops launching within the token's lifetime, at once if the client is online (the client checks the library on start)

**Size:** sale peak 5k orders/s → \~20k Postgres writes/s across user shards (order and order_item insert, state change, entitlement); library reads come from client caches, refreshed on start and hourly (\~8k/s, DD2). Tokens: 30M online users, \~5k launches/s, refreshed once a day per owned-and-played game, a few thousand signatures/s. Store reads: the catalog is small (100k apps) and public per region, so app pages and search results come from CDN and in-memory caches keyed by app and region (a sale brings \~100× the order rate in reads, \~500k/s); the price is re-read from Postgres only at POST /orders, and the "owned" badge comes from the client's cached library

**When things fail:** payment provider slow → orders wait in created and the reconciler finishes them; a reload and a second Buy → the open-order index returns the first order, so no second charge; API down → games keep launching on cached tokens for up to 14 days; a copied token fails on another machine; faking the machine id works until it expires (at most 14 days), accepted, as for any offline launch check, since a refresh needs the owner's session

**Trade-off:** I chose a signed 14-day token over checking ownership at each launch because it lets people play through our outages and offline, at the cost of a refunded game launching for up to 14 days on a device that stays offline. I'd shorten it only for games with in-game purchases, where the server checks anyway.

**In the interview:** "Buying is an order state machine. POST orders inserts the order unique on user and idempotency key, with one open order per user and game, so a retry or a second Buy returns the first order. The charge is keyed by order_id at the provider. When the provider confirms, one transaction marks the order fulfilled and inserts the entitlement on the user's shard; a second confirmation finds it fulfilled and does nothing. A reconciler finishes orders stuck in created every minute, so nobody stays charged without a game for more than a few minutes. Launch uses a signed token per app and device, valid 14 days, checked locally, so games launch through our outages. I chose that over checking ownership at each launch, at the cost of a refunded game launching up to 14 days on an offline device; I'd shorten it for games with in-game purchases. Here I'd do the math: a sale peak of 5k orders a second is about 20k Postgres writes a second, across user shards."

### Step 2 · DD2 Ship 40 GB games and small updates through a CDN

![Step 2 · DD2 Ship 40 GB games and small updates through a CDN](diagrams/step-2.png)

#### DD2 · Downloads as fast as the user's connection, updates only what changed

**Problem:** one zip per build can't be cached per user, can't resume well, and makes every update a full download

**Changed:** each build is split into content-addressed chunks, encrypted with a per-game key and served by a CDN; a manifest lists the chunks; the client downloads only chunks it doesn't have

- **Build pipeline:** cuts each file with content-defined chunking (\~1 MB average, as in Dropbox), compresses each chunk, encrypts it with the game's depot key (one key for all builds, nonce derived from the plain chunk's hash, so the same content always gives the same bytes) and names it by the hash of its encrypted bytes. Chunks already stored from earlier builds are skipped. The manifest lists each file as an ordered list of chunk hashes
- **Encrypted and public:** chunk URLs need no signature, so one cached copy at a CDN edge serves every user nearby. Only owners can use them: the depot key comes from the API after an entitlement check (for an unreleased game, not before its release time, DD3) and is stored on the client
- **Install:** the client fetches the manifest, downloads missing chunks 8–16 at a time, checks each hash, and writes files into a staging area; a resumed download only fetches chunks not yet on disk. Only files whose chunk lists changed are staged; unchanged files stay in place. Once every staged file passes its hash check, the client swaps the changed files in by rename, with a small journal so a crash mid-swap resumes the swap; a half-done update never breaks the game, and the extra disk needed is the size of the changed files, not a second copy of the game
- **Update:** the client reads the library on start and every hour (30M ÷ 3,600 s ≈ 8k/s); when a build_id has changed it compares the new manifest with the installed one and downloads only new chunks; content-defined boundaries mean an edit in the middle of a 10 GB file changes a few chunks, not everything after it. Unchanged chunks are copied from the old files
- **CDN:** several CDN providers plus our own caches at big ISPs, an origin shield in front of the object store so a cache miss at 1,000 edges becomes one origin read

**Size:** 15 Tbps average egress ≈ 160 PB/day, nearly all CDN hits (a popular game's chunks are on every edge); origin reads are only misses, \~1–2%. Catalog: 100k games × a few builds × \~40 GB, with dedup across builds ≈ 10 PB in the object store. A typical patch is 1–5 GB instead of the full 40 GB

**When things fail:** a CDN provider degrades → the client gets 3 CDN hostnames ranked by the API and switches per chunk on errors or slow speed; a corrupted chunk fails its hash check and is fetched again from another host

**Trade-off:** I chose encrypted, unsigned chunks so caches are shared across all users, and ownership is enforced by who gets the key. Signed per-user URLs are the usual way to protect files, but each URL would be a separate cache entry or need edge validation; I'd use them only for content that must never leave our servers, since an owner can always share the key.

**In the interview:** "Each build is cut with content-defined chunking into about 1 MB chunks, encrypted with the game's depot key, named by hash; a manifest lists each file's chunks. Chunk URLs are public and unsigned, so one cached copy at an edge serves everyone nearby, and only owners get the key. The client downloads missing chunks 8 to 16 at a time, checks each hash, stages changed files and swaps them in with a journal, so a crash mid-update never breaks the game. An update fetches only new chunks, since a mid-file edit changes only a few. I chose encrypted unsigned chunks over signed per-user URLs because each per-user URL would be a separate cache entry; I'd use those only for content that must never leave our servers. If a CDN degrades, the client switches per chunk among 3 hostnames. Here I'd do the math: 15 Tbps average is about 160 PB a day, nearly all cache hits; and a typical patch is 1 to 5 GB instead of 40."

### Step 3 · DD3 Release day and big patches

![Step 3 · DD3 Release day and big patches](diagrams/step-3.png)

#### DD3 · Release day is a key download, not 200 PB

**Problem:** 2M preorders × 100 GB = 200 PB; in the first 2 hours that is \~220 Tbps, about 5× our peak; a big patch for a game with 10M players causes the same spike

**Changed:** preorder owners download the encrypted game days before release; at unlock time they only fetch the depot key. Mandatory patches are prefetched the same way and switched on at once; the build pipeline warms the CDN before preload opens

- **Preload:** 3–7 days before release the build is published; owners' clients download it in the background (they can't decrypt it yet). The depot key unlocks at the release time; that is a few KB per user
- **Key at unlock:** the key is the same for every owner, so the API (the same GET /apps/{app_id}/depot-key as in DD2) checks the entitlement and returns it from memory; 2M requests spread by 0–180 s of client jitter ≈ 10–20k/s
- **Warming:** the build pipeline's last step pushes the build's chunks to the origin shield and the CDN's mid-tier caches before preload opens, so the first wave doesn't all miss at once
- **Late buyers:** people who buy on release day still download; they are a fraction of preorders, and their chunks are already hot at every edge
- **Mandatory patches:** for an online game where every player must switch at the same moment, the API reuses preload: it publishes the new manifest 12 h before the patch time, clients prefetch the changed chunks in the background, each starting at a random time within those 12 h, and at switch_at the app's current build_id switches to the next build (owners already hold the depot key). Players who were offline download at launch, like late buyers
- **Optional patches:** each client starts the background download at a random time within 24 h of publish (a game being launched updates at once), so the download doesn't all start when the manifest appears

**Size:** preload: 200 PB over 5 days ≈ 3.7 Tbps extra, a quarter of the average. Without preload the first 2 hours would need \~220 Tbps. Patch of 5 GB × 10M players ≈ 50 PB; mandatory, prefetched over 12 h ≈ 9 Tbps, and the patch moment moves only manifests; optional, spread by the random start over 24 h ≈ 4.6 Tbps

**When things fail:** a broken mandatory patch → don't switch the build, the prefetched chunks just go unused; clients keep the old build because a new one replaces it only after a full check. The API is down at unlock → clients retry with backoff and the unlock moves a few minutes; nothing downloaded is lost

**Trade-off:** I chose preload with a delayed key because it moves almost all release traffic to the days before, when there is spare capacity. Peer-to-peer sharing between clients is the other way to absorb a spike and costs us nothing per byte, but upload from home connections is slow and needs NAT traversal; I'd add it only in regions with weak CDN presence.

**In the interview:** "Owners preload the encrypted build 3 to 7 days early in the background, and at release they only fetch the depot key, a few KB, returned from memory after an entitlement check, with 0 to 180 seconds of client jitter. The build pipeline warms the origin shield and mid-tier caches before preload opens. Mandatory patches reuse this: publish the manifest 12 hours early, prefetch, switch at the patch time; a broken one just doesn't switch. If the API is down at unlock, clients retry with backoff and nothing downloaded is lost. I chose preload over peer-to-peer because home upload is slow and needs NAT traversal; I'd add P2P only where CDN presence is weak. Here I'd do the math: 2M preorders times 100 GB is 200 PB, about 220 Tbps in the first 2 hours, 5 times our peak; preloaded over 5 days it's about 3.7 Tbps extra, and the key fetch is 10 to 20k requests a second."

**If there's time:** staged rollout of optional patches (1%, 10%, then everyone, stopping on crash reports); an egress throttle that slows background downloads near the CDN contract limit so foreground downloads keep their speed
