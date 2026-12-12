# Bitly · system design, step by step

**Company tags:** `OpenAI` `xAI` `NVIDIA`

Whiteboard (Claude artifact): https://claude.ai/artifact/8k8sDhJvyZhisMCk5YUZHc · PDF: [bitly.pdf](bitly.pdf)

> Part 2 · Design: unique codes from a counter; redirects served from cache and CDN

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to submit a long URL and receive a shortened version
- Optionally, a custom alias (e.g. short.ly/my-custom-alias)
- Optionally, an expiration date
2. Users should be able to access the original URL by using the shortened URL

Out of scope: user authentication and account management, analytics on link clicks

### Non-functional requirements

- **Low latency:** a redirect answers in < 100 ms (p95); creating a link < 500 ms
- **High availability:** redirects 99.99%, creates 99.9%; for redirects, availability wins over consistency (a new link may take a moment to reach every region)
- **Uniqueness:** each short code maps to exactly one long URL, forever; custom aliases never collide
- **Scale:** 1B links stored; 100M daily users; \~1B redirects/day (\~12k/s average, \~100k/s peak); \~1M creates/day (\~1,000× fewer than redirects)

### API

**Core**

- POST /urls {long_url, custom_alias?, expires_at?} → short_url (create)
- GET /{short_code} → 302 Found, Location: long URL (redirect); 404 if unknown, 410 if expired or taken down

**Below the line**

- DELETE /urls/{short_code} (needs accounts, which are out of scope)

Auth: none; creates are rate-limited per IP

### Entities

**Core**

- **url**: short_code PK, long_url, id (UNIQUE; NULL for custom aliases, and NULLs don't collide), created_at, expires_at, status (active / disabled)

**Used by the deep dives**

- **id sequence** (Postgres, on URL DB): INCREMENT BY 1000, so one nextval reserves a block of 1,000 ids
- **cache entry** (Redis, every region): short_code → long_url, expires_at, status

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create:** client → API gateway → URL service, which makes a short code, stores (code → long URL, expires_at) in URL DB and returns https://short.ly/{code}

**Core 2 · redirect:** GET /{code} → URL service looks the code up in URL DB and answers 302 with the long URL

**Why start here:** the shortest path that covers both core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. How do many servers make codes that are short and never collide?
2. Redirects are \~1,000× more frequent than creates and must be fast, yet every one hits the database
3. 1B links and \~100k redirects/s at peak; one database in one region is a single point of failure
4. Expired links must stop working, custom aliases need rules, and short links are used to hide phishing

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Unique short codes: a sequence + base62

![Step 1 · DD1 Unique short codes: a sequence + base62](diagrams/step-1.png)

#### DD1 · Unique short codes

**Problem:** codes must be short (7 characters), unique, and made by many servers at once without a round trip per create

**Options:** hash the long URL (collisions need check-and-retry); random 7 chars (collision checks grow as the table fills); counter + base62 (chosen): unique by construction, 62^7 ≈ 3.5T codes for 1B links

**Changed:** an id sequence on URL DB; the URL service makes codes from it

- The sequence has INCREMENT BY 1000: one nextval reserves a block of 1,000 ids, handed out from memory, so the DB sees one call per 1,000 creates
- Sequential codes are guessable, so the id first goes through a reversible scramble (Feistel cipher over 42 bits, cycle-walked below 62^7): still exactly one code per id
- code = base62 of that value, left-padded to 7 characters
- The insert is conditional on the code not existing (primary key), the final guard; if a custom alias already took that code, use the next id
- Custom alias: insert with the alias as the code; if it exists → 409 "alias taken"

**Trade-off:** I chose a Postgres sequence because creates are \~12/s, the sequence is durable and fails over with the DB, and it adds no component. A Redis counter or Snowflake-style ids also work and are better when ids must come from many databases or regions; I'd switch if we sharded writes.

**When things fail:** an instance crashes holding unused ids → those ids are never used; gaps are fine. A promoted replica continues the sequence; the primary key catches any id reissued

**In the interview:** "Each server takes a block of 1,000 ids from a Postgres sequence, scrambles the id with a small Feistel cipher, and base62-encodes it to 7 characters. The primary key is the final collision guard."

### Step 2 · DD2 Fast redirects: cache, CDN, separate services

![Step 2 · DD2 Fast redirects: cache, CDN, separate services](diagrams/step-2.png)

#### DD2 · Fast redirects

**Problem:** \~100k redirects/s at peak with p95 < 100 ms; popularity is very skewed (a few links get most clicks)

**Added:** separate Redirect service, Redis cache, CDN

- Reads and writes are split: the Redirect service is stateless and scales on its own; the Create service stays small
- Cache-aside: look the code up in Redis (code → long URL, expires_at, status); on a miss read the DB and fill with SET NX (TTL 24 h, or until expiry if sooner)
- CDN in front: 302s for popular codes are cached at the edge with s-maxage ≤ 5 min (never past expires_at) and max-age=0, so browsers don't keep them
- 302, not 301: browsers keep a 301 forever, so we could never expire or change the link
- Unknown codes are cached as "not found" for \~10 s, and the CDN rate-limits 404s per IP, so guessing codes can't hammer the DB

**Size:** 1B links × \~500 bytes ≈ 500 GB; the \~20% that get almost all clicks (\~100 GB) fit a Redis cluster

**Trade-off:** I chose cache-aside Redis plus a CDN because the hot set is \~100 GB and skewed, so hit rates are very high. Memcached works equally well; writing every new link into the cache is better only if fresh links get heavy traffic before their first miss.

**When things fail:** a Redis node is lost → its keys miss and fall back to URL DB; the CDN is down → traffic goes straight to the Redirect service, which is sized for full load

**In the interview:** "Redirects are a thousand times hotter than creates, so I split them into a stateless Redirect service with cache-aside Redis and a CDN caching 302s for a few minutes. I use 302, not 301, to keep control."

### Step 3 · DD3 Scale and availability: replicas, regions

![Step 3 · DD3 Scale and availability: replicas, regions](diagrams/step-3.png)

#### DD3 · Scale and availability

**Problem:** 1B links, 99.99% redirect availability, users worldwide

**Changed:** URL DB gets one in-region synchronous standby and an async read replica in every region; Redirect service and cache run in every region

- Size: 1B links × \~500 bytes ≈ 500 GB fits one Postgres primary; writes are \~12/s (peaks of a few hundred)
- Each region has Redirect instances, a Redis cache and a read replica; redirects stay in the region
- A fresh link may not have reached a region's replica yet: if the cache and the replica both miss, the Redirect service reads the primary before answering 404 (rare: new links, guessed codes, rate-limited)
- Creates go to the primary; the in-region synchronous standby has every confirmed link, so a failover loses nothing
- If writes or size grow 10×, shard by hash of short_code or move to a key-value store (DynamoDB, Cassandra)

**Trade-off:** I chose one sync standby plus async regional replicas because creates are rare and redirects tolerate a second of lag, with a primary read as fallback. A second sync standby in another region is better if a whole-region loss must lose zero links; I'd add it if that became a requirement.

**When things fail:**

- Primary down → the standby is promoted in \~30 s; creates fail briefly, redirects continue from replicas and caches
- A whole region down → DNS sends redirects to the next region. If it's the primary's region, a remote replica is promoted: the last seconds of creates may be lost, and the sequence is bumped (+1M) so no code is reused

**In the interview:** "One Postgres primary is enough at 500 GB and 12 writes/s. I add an in-region sync standby and an async replica plus cache per region; a fresh link that misses locally is read from the primary."

### Step 4 · DD4 Expiration, custom aliases, abuse

![Step 4 · DD4 Expiration, custom aliases, abuse](diagrams/step-4.png)

#### DD4 · Expiration, custom aliases, abuse

**Problem:** expired links must stop working promptly, aliases need rules, and short links are used to hide phishing

**Added:** checks on redirect and on create

- Every redirect checks expires_at and status (cache entries carry both): expired → 410 Gone. Rows are never deleted (\~500 GB total), so a code is never handed out again
- Cached 302s never outlive expires_at; the 410 itself is cached long in Redis and at the CDN
- Custom aliases: 3–30 characters of [A-Za-z0-9_-], reserved words blocked (api, admin, …)
- Abuse: on create, the long URL is checked against a malicious-URL list (e.g. Google Safe Browsing, not drawn); the gateway rate-limits creates per IP
- Takedown: status = disabled on the primary, the disabled entry is written into every region's cache (fills use SET NX, so a lagging replica can't bring the old URL back), then the CDN is purged

**Trade-off:** I chose to check expiry on every read and keep expired rows because storage is small and no job can fall behind. A cleanup job that deletes expired rows is better if storage grows a lot; I'd add one past several TB, keeping a tombstone so codes are never reused.

**When things fail:** Safe Browsing unreachable → creates are allowed and re-checked by a later batch; a region's cache write on takedown fails → retried, CDN purge still applies

**In the interview:** "Expiry needs no job: every redirect checks expires_at and status and answers 410, and cached 302s never outlive the expiry. Takedown flips status, overwrites each region's cache and purges the CDN."
