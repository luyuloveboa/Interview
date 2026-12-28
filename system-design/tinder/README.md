# Tinder (dating app) · system design, step by step

**Company tags:** `Uber` `Amazon` `ClassPass`

PDF: [tinder.pdf](tinder.pdf)

> Part 2 · Design: swipes keyed by swiper in DynamoDB, write then strongly read the reverse, one conditional match per pair; decks from a geo + filter search index; a Bloom filter per user hides swiped profiles; the match table's stream drives one push per match

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to create a profile with preferences: age range, maximum distance, genders they're interested in
2. Users should be able to view a stack (deck) of nearby profiles that match their preferences, and whose preferences they match
3. Users should be able to swipe right (like) or left (pass); a swiped profile is never shown to them again
4. When two users have both swiped right on each other, both are notified of the match, exactly once

Below the line: chat after a match, undo, super likes and boosts, ranking models, photo upload and moderation, reporting and blocking

### Non-functional requirements

- **Correct matches:** a mutual like always makes exactly one match, even when both swipe in the same millisecond or retry (strong consistency for swipes and matches)
- **Low latency:** deck < 300 ms at p99; swipe < 200 ms; the other user's match push within \~2 s
- **Availability vs consistency:** decks may be a few seconds stale (a moved user or an edited age range shows up late) and stay up when the profile database is down; a swipe is never lost once acknowledged
- **Never re-shown:** a swiped profile never comes back to the same user
- **Scale (assumed):** 100M profiles, 50M active in the last 30 days, 20M daily users × 100 swipes = 2B swipes/day (\~23k/s average, \~70k/s peak), half of them right; decks of 50 cards, \~5 fetches per daily user (refills plus one per app open) = 100M/day (\~1.2k/s, \~3.5k/s peak); \~20M matches/day (\~230/s, \~700/s peak); a swipe is \~50 B → \~100 GB/day, \~36 TB/year

### API

**Core**

- PUT /profile {name, birthdate, gender, bio, photos, prefs {age_min, age_max, interested_in, max_km}} · POST /location {lat, lng} (on app open)
- GET /deck?exclude= (ids still in the app's hand) → [{user_id, name, age, distance_km, first_photo}] (50; other photos load when a card is opened)
- POST /swipes {target_id, direction} → {matched, match_id} (idempotent per (me, target))
- GET /matches → [{match_id, user, created_at, seen}] · POST /matches/seen {match_ids} (after the app has shown them) · push to the app {type: match, match_id, user}

**Below the line**

- DELETE /matches/{id} (unmatch) · undo · messages

Auth: OAuth tokens; the caller's user_id comes from the token, never the body

### Entities

**Core**

- **profile** (Profile DB, Postgres): user_id PK, name, birthdate, gender, bio, photo URLs, prefs (age_min, age_max, interested_in, max_km), lat, lng, last_active, version
- **device** (Profile DB): user_id, push token, platform
- **swipe**: (swiper_id, swipee_id) PK → direction, ts (Postgres at first; DynamoDB in DD1)
- **match**: (user_id, other_id) PK → match_id = lo#hi (the two ids, smaller first), created_at, seen_at; one row per user

**Used by the deep dives**

- **profile doc** (DD2, Elasticsearch): user_id, gender, birthdate, location, last_active, prefs, name, first photo
- **outbox** (DD2, Profile DB): user_id, version
- **seen filter** (DD3, Redis): seen:{user_id} → Bloom filter of swiped ids; seen_ready:{user_id} set when it is complete

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · profile:** Mobile app → Profile service → one Postgres App DB; the app sends its location on open

**Core 2 · deck:** Profile service runs one SQL query: lat/lng box, gender and age both ways, NOT EXISTS (a swipe by me on them), ORDER BY last_active, LIMIT 50

**Core 3 · swipe:** Swipe service inserts the swipe; on a right swipe it selects the reverse swipe; if that is right too, it inserts a match

**Core 4 · notify:** Swipe service pushes the match to both users through APNs / FCM right after the insert

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. Two users swipe right on each other at once: each inserts, then reads the other's swipe before it commits → no match ever; or both see it → two matches. And 70k swipes/s, 36 TB a year outgrow one Postgres
2. The deck query scans a whole city's users with five filters and a sort, 3.5k times a second
3. NOT EXISTS over a history that grows 100 a day (36k a year) gets slower forever
4. A crash after the match insert loses the push; a retry or two concurrent swipers push twice; the other user may be offline

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Exactly one match: write, read the reverse, conditional pair

![Step 1 · DD1 Exactly one match: write, read the reverse, conditional pair](diagrams/step-1.png)

#### DD1 · Concurrent mutual swipes make one match

**Problem:** A and B swipe right on each other within milliseconds. Read, then write can miss both ways or match twice; a retry after a timeout repeats it. And 70k writes/s and 36 TB a year don't fit one Postgres

**Changed:** swipes and matches move to a Swipe DB on DynamoDB; Swipe service writes first, then reads the reverse with a strongly consistent read, and creates the match in one conditional transaction keyed by the pair

- **Swipe item:** (swiper_id PK, swipee_id SK) → direction, ts, put with attribute_not_exists: a swipe is final, and a retry or double tap gets the stored one back. Keyed by swiper, so one user's history is one Query (DD3)
- **Write, then read:** after the put commits, a right swipe reads the reverse item (swipee, swiper) with a strongly consistent read. Reads and writes of one item are linearizable and each side writes before it reads, so at least one of two concurrent likers sees the other: both missing needs A's read before B's write and B's read before A's write, a cycle. Left swipes skip the read
- **One match:** if the reverse is right, TransactWriteItems: put match (lo, hi) with attribute_not_exists, and put match (hi, lo). If both likers get here, one transaction wins and the other fails its condition and returns the stored match_id. Only ConditionalCheckFailed means the match exists; any other cancellation (e.g. TransactionConflict) is retried before replying. Both get matched = true; the match exists once
- **Retry:** the app keeps each swipe until acknowledged, across restarts; a retry finds the stored swipe, re-runs the read and the transaction, and gets the same match_id. A crash between the put and the check is finished by that retry
- **Deck for now:** Profile service drops swiped profiles with a batch get of (me, candidate) items; DD3 makes this cheap

**Size:** at peak 70k swipe puts/s + 35k strong reads/s + 700 match transactions/s; DynamoDB splits partitions at \~1k writes/s, so 70+ partitions, spread by swiper_id; 100 GB/day. No hot key: a profile with 100k likes a day adds \~1 read/s to its own partition

**When things fail:** a DynamoDB call times out → the app retries the same swipe, which is safe; Swipe DB throttles → 429, the app queues swipes locally and retries, decks keep working; Swipe service dies after the put and the app is uninstalled before its retry → the swipe was never acknowledged, and if the other user had already liked, no match is made; rare, accepted

**Trade-off:** I chose write-then-strong-read plus a conditional pair transaction because it needs no locks and no new component, and the pair key makes a second match impossible. One item per pair holding both directions makes the check a single atomic update, but my history then needs a second copy for DD3; I'd switch if the reverse reads became the main cost.

**In the interview:** "Swipes go to DynamoDB keyed by swiper and target, written with attribute_not_exists, so a retry or double tap is a no-op. The race is two people liking each other at the same moment. So each side writes its swipe first, then reads the reverse swipe with a strongly consistent read. Since each side writes before it reads, at least one of them must see the other's like; both missing is impossible. A mutual like runs one transaction that puts a match row per user, conditional on the pair's row not existing. If both sides get there, one wins and the other gets the existing match_id, so there's exactly one match. The app keeps a swipe until it's acknowledged, so a crash between write and check is finished by the retry. I chose this because it needs no locks; one item per pair is the alternative, but then I'd need a second copy for history. Here I'd do the math: 20M daily users times 100 swipes is 2B a day, about 70k writes a second at peak and 100 GB a day."

### Step 2 · DD2 Deck: geo + filters in a search index

![Step 2 · DD2 Deck: geo + filters in a search index](diagrams/step-2.png)

#### DD2 · Build a deck in tens of milliseconds

**Problem:** a deck needs profiles within my distance, in my age range and gender, who also want my age and gender, recently active, 3.5k times a second over 50M active profiles; a box query plus five filters scans a whole city each time

**Changed:** Profile service queries a search index (Elasticsearch) of active profiles, fed from an outbox in Profile DB

- **Doc:** one per profile active in the last 30 days: user_id, gender, birthdate, location (geo point), last_active, its own prefs, name, first photo; \~1 KB, so a deck needs no Profile DB read
- **Query, both ways:** geo distance ≤ my max_km, gender in my interested_in, birthdate in my age range; their interested_in has my gender, their age_min ≤ my age ≤ their age_max; not me. My own location, age and prefs come from my doc in the index (a get by user_id), so a deck needs no Profile DB read; on a miss (a new user, or one back after 30 days) Profile service reads my row from Profile DB once, and the last_active write on open re-indexes me. Sort: active today first, then a random score seeded by (my id, date), so each day starts on a different slice; size 200
- **After the query:** Profile service drops profiles whose own max_km is below our distance (returned by the query) and the ids the app still holds, and returns 50
- **Feed:** a profile write (edit, location, last_active at most hourly) commits with an outbox row; a loop in Profile service indexes the full doc with version = the row's version (Elasticsearch ignores an older one) and deletes the row on ack; refresh 1 s, so a change shows in \~2 s; a nightly job drops docs inactive > 30 days
- **App:** fetches the next 50 when 10 are left; location is sent on open when moved > 1 km, and only distance is ever shown

**Size:** 50M × 1 KB = 50 GB: 10 primary shards of 5 GB plus a replica; 3.5k queries/s × 10 shards = 35k shard queries/s × \~2 ms = 70 cores → 8 data nodes × 16 cores, \~55% busy; writes: 20M daily users × \~5 profile updates (edits, location, hourly last_active) = 100M/day ≈ 1.2k/s average, \~3.5k/s peak; most fetches need one page of 200, and the \~55% load leaves room for DD3's extra pages

**When things fail:** a node dies → replicas serve, shards re-replicate; the feed lags → decks a few seconds stale, swipes unaffected, alert on outbox age; Profile DB down → decks still served for users already in the index, edits fail

**Trade-off:** I chose one indexed query per fetch over precomputed decks in Redis because a filtered geo query takes tens of ms and decks stay fresh as people move or edit preferences. Precomputed decks are better when ranking runs an expensive model per candidate; I'd switch when scoring a fetch passed \~100 ms.

**In the interview:** "Decks come from Elasticsearch, one document per profile active in the last 30 days, with location, gender, birthdate, last active and that person's own preferences. The query filters both ways: within my distance, my genders and my age range, and they must want my gender and my age. It sorts recently active first, then a random score seeded by me and the date, and takes 200. Profile service drops anyone whose own distance limit is shorter than ours, and the cards still on my phone, and returns 50. Each profile write commits with an outbox row, and a loop indexes the full document with the row's version, so an older write can't overwrite a newer one; changes show in about 2 seconds. If the database is down, decks still work for anyone already indexed. I chose a live query over precomputed decks because it stays fresh; I'd precompute when an ML ranker gets slow. Here I'd do the math: 50M documents of 1 KB is 50 GB; 3.5k queries a second across 10 shards at 2 ms is 70 cores, so 8 nodes of 16 cores at about half load."

### Step 3 · DD3 Never re-show: a Bloom filter per active user

![Step 3 · DD3 Never re-show: a Bloom filter per active user](diagrams/step-3.png)

#### DD3 · A swiped profile never comes back

**Problem:** a user's history grows \~100 a day, 36k a year; the index can't take a NOT IN list that long, and batch-getting 200 candidates per fetch is 700k reads/s at peak

**Changed:** each active user's swiped ids sit in a Bloom filter in Redis; Profile service over-fetches from the index and drops filter hits; the app drops its own recent swipes

- **Filter:** seen:{user_id}, a RedisBloom filter at 1% false positives (\~1.2 B per swipe), fixed 1-day TTL (not refreshed), so only active users are in memory and every filter is rebuilt from the swipes once a day, which restores any add it lost
- **Check:** one BF.MEXISTS for the 200 candidates; drop hits; under 50 left → the next index page, up to 5 pages (1,000 candidates); still short → return what's left with "you've seen everyone nearby, widen your distance"
- **Write:** after the swipe item commits (DD1), Swipe service runs BF.ADD only if the key exists (a small Lua script)
- **Rebuild on a miss:** Profile service deletes seen_ready and creates the filter if it is missing, in one Lua script, then Queries the user's swipes with a strongly consistent read and adds them all; a swipe committing meanwhile finds the key and adds itself, so none is missed. After the last add it sets seen_ready:{user_id} with the same TTL. A deck fetch that finds no filter or no marker rebuilds, so a rebuild that died halfway is never trusted (adding an id twice is harmless)
- **Last line:** a Redis failover can lose the last second of adds (async replication); the app keeps its last 1,000 swiped ids and drops those cards until the daily rebuild puts those ids back in the filter
- **False positives:** 1% of unseen profiles are skipped for this user, never a repeat

**Size:** a \~5k-swipe average history → 6 KB; a year at 100/day → 44 KB; \~20M users active in a day (the TTL) × 6 KB ≈ 120 GB → 5 primaries of 32 GB (\~75% full) plus replicas; 70k BF.ADD/s + 3.5k BF.MEXISTS/s, plus the daily rebuilds: 20M × 5k = 100B ids a day ≈ 1.2M/s, sent in BF.MADD batches; a rebuild reads \~5k × 50 B = 250 KB in \~30 ms, at most 20M/day ≈ 230/s

**When things fail:** a shard dies → its replica takes over, lost adds are covered by the app's list; Redis fully down → Profile service checks only the 50 cards it returns with a batch get (175k reads/s at peak, fine for a while); a heavy swiper outgrows the filter → RedisBloom adds a layer

**Trade-off:** I chose a Bloom filter over an exact set of ids in Redis because it is about 7× smaller (1.2 B per id against 8 B at best in a set, often far more) and a false positive only hides one profile. An exact set is better in small markets where every candidate counts; I'd switch there.

**In the interview:** "Each active user has a Bloom filter of the ids they swiped, in Redis, at 1% false positives, with a 1-day TTL, so only active users take memory and each filter is rebuilt daily. Profile service takes 200 candidates from the index, drops filter hits with one multi-exists call, and pages further, up to 1,000 candidates, if fewer than 50 survive. After a swipe commits, Swipe service adds the id to the filter if it exists. On a miss I rebuild: create the empty filter first, then read the user's swipes from DynamoDB, so a swipe landing meanwhile adds itself. I mark it ready only at the end, so a half-built filter is never trusted. A Redis failover can lose recent adds, so the app also drops its last 1,000 swiped ids until the next rebuild. A false positive only hides a profile, never repeats one. I chose Bloom over an exact set because it's about 7 times smaller. Here I'd do the math: an average 5k swipes is 6 KB, so 20M daily users is about 120 GB, 5 shards, and rebuilds add about 1.2M ids a second."

### Step 4 · DD4 Match push exactly once: the match table's stream

![Step 4 · DD4 Match push exactly once: the match table's stream](diagrams/step-4.png)

#### DD4 · Each user hears about a match once

**Problem:** pushing right after the commit loses the push on a crash, sends two when both likers or a retry get there, and misses users who are offline or on two devices

**Changed:** the Swipe DB's stream of new match rows drives pushes; a stream reader in Swipe service sends each user one push with collapse id = match_id; the app shows a match once per match_id

- **Trigger:** the match transaction (DD1) writes one row per user; the stream emits each insert (the reader skips updates such as seen_at), and the reader pushes to that row's user_id about other_id. No commit, no record; a committed match stays in the stream 24 h until handled
- **Duplicates:** the reader checkpoints after sending, so a crash re-sends a few; APNs apns-collapse-id and, on Android, the FCM notification tag = match_id make a device show one; the app keeps shown match_ids and ignores repeats
- **Swiper sees it at once:** the swipe that completes a match returns matched = true and the app shows "It's a match"; the push that follows for the same match_id is ignored
- **Offline, many devices:** the reader asks Profile service in one call for the user's tokens and the other user's name and first photo; the push goes to every token; APNs keeps only the app's last push while offline; on open, GET /matches shows matches with seen_at empty, so a lost push is still seen once, then marked seen

**Size:** 700 matches/s at peak × 2 users = 1.4k stream records and pushes/s; one reader per stream shard

**When things fail:** APNs or FCM down → the reader retries with backoff, the stream holds 24 h; the reader stalls → alert on iterator age well before 24 h, and GET /matches still shows every match; a token is gone (410) → delete it

**Trade-off:** I chose the table's own stream over an outbox or a queue because the match commit is the event: no second write, no new component. A shared notification service is better once likes, messages and promotions also push; I'd move pushes there then.

**In the interview:** "The match transaction writes one row per user, and DynamoDB's stream of that table drives the push, so commit and notify can't diverge: no commit, no record, and a committed match waits up to 24 hours until it's handled. A reader inside Swipe service pushes each row to its user about the other person, to every device token. It checkpoints after sending, so a crash can repeat a push; I set the collapse id to match_id, so the device shows one, and the app ignores a match_id it already showed. The person whose swipe completed the match sees it in the swipe response right away, so their push is ignored. If a user is offline, APNs keeps the last push, and on open GET /matches lists unseen matches, so even a lost push is seen once. I chose the stream over an outbox because the commit is the event; I'd move to a shared notification service once likes and messages push too. Here I'd do the math: 700 matches a second at peak is 1.4k pushes a second."
