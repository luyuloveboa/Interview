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

- **url**: short_code PK, long_url, expires_at, status (active / unchecked / disabled; unchecked redirects like active, DD4)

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
- Custom alias: insert with the alias as the code; if it exists → 409 "alias taken", unless it already maps to the same long_url (a retry after a lost response) → return that link

**Size:** 62^7 ≈ 3.5T codes for 1B links; 1M creates/day ≈ 12/s, so one nextval (1,000 ids) every \~80 s

**When things fail:** an instance crashes holding unused ids → those ids are never used; gaps are fine. A promoted replica continues the sequence; the primary key catches any id reissued

**Trade-off:** I chose a Postgres sequence because creates are \~12/s, the sequence is durable and fails over with the DB, and it adds no component. A Redis counter or Snowflake-style ids also work and are better when ids must come from many databases or regions; I'd switch if we sharded writes.

**In the interview:** "I make codes from a Postgres sequence with increment by 1000, so one nextval reserves 1,000 ids a server hands out from memory. Sequential codes are guessable, so the id goes through a small Feistel cipher first, still one code per id, then base62, 7 characters. I chose a counter over hashing or random codes because it's unique by construction, and a Postgres sequence because it fails over with the database and adds no component; I'd switch to Snowflake-style ids if we sharded writes. The primary key is the final guard: if a custom alias already took that code, I use the next id, and a custom alias that exists gets a 409 unless it maps to the same long URL, which is a retry. A crashed server just leaves a gap. Here I'd do the math: 62 to the 7th is about 3.5 trillion codes for 1B links, and 1M creates a day is about 12 a second, so the sequence is barely touched."

### Step 2 · DD2 Fast redirects: cache, CDN

![Step 2 · DD2 Fast redirects: cache, CDN](diagrams/step-2.png)

#### DD2 · Fast redirects

**Problem:** \~100k redirects/s at peak with p95 < 100 ms; popularity is very skewed (a few links get most clicks)

**Added:** Redis cache, CDN

- One stateless URL service still serves both paths: creates are only \~12/s, so they don't need to scale on their own; the service scales with redirects
- Cache-aside: look the code up in Redis (code → long URL, expires_at, status); on a miss read the DB and fill with SET NX (TTL 24 h, or until expiry if sooner)
- CDN in front: 302s for popular codes are cached at the edge with s-maxage ≤ 5 min (never past expires_at) and max-age=0, so browsers don't keep them
- 302, not 301: browsers keep a 301 forever, so we could never expire or change the link
- Unknown codes are cached as "not found" for \~10 s, and the CDN rate-limits 404s per IP, so guessing codes can't hammer the DB

**Size:** 1B links × \~500 bytes ≈ 500 GB; the \~20% that get almost all clicks (\~100 GB) fit a Redis cluster. At an assumed \~99% hit rate (CDN + Redis), 100k/s × 1% ≈ 1k DB reads/s at peak, easy for Postgres by primary key

**When things fail:** a Redis node is lost → its keys miss and fall back to URL DB; the CDN is down → traffic goes straight to the URL service, which is sized for full load

**Trade-off:** I chose cache-aside Redis plus a CDN because the hot set is \~100 GB and skewed, so hit rates are very high. Memcached works equally well; writing every new link into the cache is better only if fresh links get heavy traffic before their first miss.

**In the interview:** "Creates are only 12 a second, so one stateless URL service serves both paths. It does cache-aside on Redis: on a miss read the database and fill with SET NX, for 24 hours or until expiry. A CDN caches 302s for popular codes for at most 5 minutes, never past expiry. I use 302, not 301, so we can still expire the link. Unknown codes are cached as not found for 10 seconds and 404s are rate-limited per IP, so guessing can't hammer the database. I chose cache-aside over writing every new link into the cache because traffic is skewed; I'd switch if fresh links got heavy traffic before their first miss. A lost Redis node falls back to the database. Here I'd do the math: 1B links at 500 bytes is 500 GB; the hot 20%, 100 GB, fits one Redis cluster, and at an assumed 99% hit rate, 100k redirects a second leave about 1k database reads a second."

### Step 3 · DD3 Scale and availability: replicas, regions

![Step 3 · DD3 Scale and availability: replicas, regions](diagrams/step-3.png)

#### DD3 · Scale and availability

**Problem:** 1B links, 99.99% redirect availability, users worldwide

**Changed:** URL DB gets one in-region synchronous standby and an async read replica in every region; URL service and cache run in every region

- Each region has URL service instances, a Redis cache and a read replica; redirects stay in the region
- A fresh link may not have reached a region's replica yet: if the cache and the replica both miss, the URL service reads the primary before answering 404 (rare: new links, guessed codes, rate-limited). These fallback reads share a per-region budget (assumed \~200/s, a token bucket split across that region's URL service instances); over it, answer 404 and cache it 10 s. Only links created a second or so ago need the fallback, so a flood of random codes can't load the primary
- Creates go to the primary; the in-region synchronous standby has every confirmed link, so a failover loses nothing
- If writes or size grow 10×, shard by hash of short_code or move to a key-value store (DynamoDB, Cassandra)

**Size:** 1B links × \~500 bytes ≈ 500 GB fits one Postgres primary; writes are \~12/s (peaks of a few hundred)

**When things fail:**

- Primary down → the standby is promoted in \~30 s; creates fail briefly, redirects continue from replicas and caches
- A whole region down → DNS sends redirects to the next region. If it's the primary's region, a remote replica is promoted: the last seconds of creates may be lost, and the sequence is bumped (+1M) so no code is reused

**Trade-off:** I chose one sync standby plus async regional replicas because creates are rare and redirects tolerate a second of lag, with a primary read as fallback. A second sync standby in another region is better if a whole-region loss must lose zero links; I'd add it if that became a requirement.

**In the interview:** "One Postgres primary is enough for writes. For availability it gets an in-region synchronous standby, so a failover loses no confirmed link, and every region gets an async read replica, URL service and Redis, so redirects stay local. A fresh link may not have reached the local replica, so if cache and replica both miss, the URL service reads the primary before answering 404, within a per-region budget so random codes can't flood it. I chose async regional replicas over a second sync standby in another region because creates are rare and redirects tolerate a second of lag; I'd add one if losing a region had to lose zero links. A dead primary's standby is promoted in about 30 seconds. If the primary's whole region goes, a remote replica is promoted, losing the last seconds of creates, and the sequence is bumped by 1M so no code is reused. Here I'd do the math: 1B links at 500 bytes is about 500 GB and writes are about 12 a second, easy for one primary."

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

**When things fail:** Safe Browsing unreachable → creates are allowed as unchecked, and a later batch reads a partial index on that status, re-checks them and sets active, or takes them down as above; a region's cache write on takedown fails → retried, CDN purge still applies

**Trade-off:** I chose to check expiry on every read and keep expired rows because storage is small and no job can fall behind. A cleanup job that deletes expired rows is better if storage grows a lot; I'd add one past several TB, keeping a tombstone so codes are never reused.

**In the interview:** "Expiry needs no job: every redirect checks expires_at and status, and an expired link gets a 410. Cached 302s never outlive expires_at, and the 410 itself is cached long. Rows are never deleted, so a code is never handed out again. I chose that over a cleanup job because storage is small and a job can fall behind; I'd add one past several TB, keeping a tombstone. Custom aliases are 3 to 30 characters from a fixed set, with reserved words like admin blocked. On create, the long URL is checked against a malicious-URL list like Safe Browsing and the gateway rate-limits per IP; if Safe Browsing is down, creates go through and a later batch re-checks them. Takedown sets status disabled on the primary, writes the disabled entry into every region's cache, so a lagging replica can't bring the old URL back, and purges the CDN. Here I'd do the math: 1B rows at 500 bytes is about 500 GB, so keeping expired rows forever is cheap."
