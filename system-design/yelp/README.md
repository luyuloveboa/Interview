# Yelp · system design, step by step

**Company tags:** `Uber` `Microsoft` `Yelp` `Palantir`

Whiteboard (Claude artifact): https://claude.ai/artifact/3wfjAomqgEMxQZDSuFvcKw · PDF: [yelp.pdf](yelp.pdf)

> Part 2 · Design: search in Elasticsearch; review and rating in one Postgres transaction

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to search for businesses by name, location (lat/long) and category
2. Users should be able to view businesses (and their reviews)
3. Users should be able to leave reviews on businesses (mandatory 1–5 star rating and optional text)

Covered in the deep dives: one review per user per business, search by place names

Out of scope: admin tools to add or edit businesses, map view, recommendations

### Non-functional requirements

- **Low latency:** search < 500 ms, business page < 200 ms (p95)
- **Availability over consistency:** search and business pages may lag up to a minute; a new review shows in search ranking within a minute
- **One review per user per business:** enforced, not best-effort
- **Scale:** 100M daily users, 10M businesses, \~1B reviews; \~500M searches/day (\~6k/s average, \~20k/s peak); \~1M new reviews/day (\~12/s); business pages: assume \~1 page view per search, so \~20k page views/s at peak

### API

**Core**

- GET /businesses/search?q=&category=&lat=&long=&radius=&location=&place_id=&cursor= → businesses (name, avg rating, distance), next_cursor; location = a place name (DD4), and an ambiguous one returns suggestions [{place_id, name, parent}] instead, which the client repeats with place_id; lat/long are still sent when known
- GET /businesses/{id} → details, avg_rating, review_count
- GET /businesses/{id}/reviews?cursor= → reviews, newest first
- POST /businesses/{id}/reviews {rating 1–5, text?} → review_id (409 with your existing review if you already reviewed it)

**Below the line**

- PUT / DELETE /reviews/{id} (edit or remove your review)

Auth: search and view are public; writing a review needs a logged-in user

### Entities

**Core**

- **business**: business_id PK, name, category, location (lat, long), address
- **review**: review_id PK, business_id FK, user_id FK, rating (CHECK 1–5), text, created_at
- **user**: user_id PK, name

**Used by the deep dives**

- **business** + rating_sum, review_count, updated_at (indexed, read by the re-index cron); **review** + UNIQUE (business_id, user_id) (DD2); **reindex state** (one row: last run's timestamp) (DD1)
- **search doc** (Elasticsearch): name, category, geo_point, avg rating, review_count, place_ids
- **place** (Elasticsearch): place_id, name, parent (e.g. the neighborhood's city), type (city / neighborhood), boundary polygon

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · search:** Search service runs SQL on Business DB: name LIKE '%q%', category = ?, and lat/long inside a box around the user

**Core 2 · view:** Business service reads the business and its reviews; the average rating is AVG(rating) over its reviews

**Core 3 · review:** Business service inserts the review (it serves pages and reviews; one service on one DB)

**Why start here:** the shortest path that covers all three core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. LIKE '%q%' and a lat/long box can't use indexes well: every search scans millions of rows, with no relevance ranking or typo tolerance
2. AVG over thousands of reviews on every page view is wasted work, and two quick submits create two reviews from one user
3. Popular business pages are read millions of times, and some have tens of thousands of reviews
4. People search "pizza" near "Mission District", a named area, not a lat/long and radius

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Search: Elasticsearch + re-index cron

![Step 1 · DD1 Search: Elasticsearch + re-index cron](diagrams/step-1.png)

#### DD1 · Search by text, location and category

**Problem:** \~20k searches/s at peak, combining text, distance and category; LIKE plus a lat/long box scans the table

**Added:** Elasticsearch, refreshed by a re-index cron inside the Search service

- One document per business: name, category, geo_point, average rating, review_count
- One query: full-text match on name and category (name boosted, typo-tolerant), category filter, geo_distance filter (e.g. 5 km), ranked by relevance, distance and a smoothed (Bayesian) rating; the geo filter uses a BKD index, so only nearby businesses are examined
- Paging: the cursor holds the last hit's sort values (search_after, ties by business_id); results stop at \~100
- Re-index cron: every \~30 s, on one Search instance (the one holding a Postgres advisory lock), it reads businesses with updated_at > the last run's timestamp, kept in a one-row table in the Business DB (minus a few seconds, so slow commits aren't missed; the timestamp moves only after every upsert is acknowledged, so after an outage it catches up), and upserts their docs by business_id, with updated_at as the ES version (external_gte, so a re-tag at the same updated_at still applies), so a late write from a stalled old holder never replaces a newer doc. A review bumps its business's updated_at (DD2), so new averages show within a minute
- Size: 10M docs × \~1 KB ≈ 10 GB, one primary shard; \~15–20 replicas at \~1–2k queries/s each cover 20k/s

**Trade-off:** I chose a polling cron because \~12 changes/s is tiny, it needs no new infrastructure and it meets the one-minute freshness. CDC (Debezium → Kafka) also works and is better at thousands of changes/s or seconds-level freshness; I'd switch if the poll query got expensive.

**When things fail:**

- The cron's instance dies → its advisory lock is released, another Search instance takes it and resumes from the stored timestamp; until then search is only stale
- An ES node or zone lost → replicas elsewhere keep serving; the whole cluster down → search fails fast, pages and reviews keep working

**In the interview:** "I put search in Elasticsearch, one document per business with name, category, geo point, average rating and review count. One query does a typo-tolerant match on name and category, a category filter and a geo distance filter, ranked by relevance, distance and a smoothed rating. A re-index cron in the Search service runs every 30 seconds on the one instance holding a Postgres advisory lock, reads businesses with updated_at newer than its last run minus a few seconds, and upserts their docs. A review bumps updated_at, so new averages show within a minute. I chose polling over CDC with Kafka because it needs no new infrastructure; I'd switch at thousands of changes a second or seconds-level freshness. If that instance dies, another takes the lock and resumes from the stored timestamp. Here I'd do the math: 1M reviews a day is about 12 changes a second, tiny; 10M docs at 1 KB is 10 GB, one shard, and 15 to 20 replicas cover 20k queries a second."

### Step 2 · DD2 Reviews: stored rating, one per user

![Step 2 · DD2 Reviews: stored rating, one per user](diagrams/step-2.png)

#### DD2 · Reviews: rating kept up to date, one per user

**Problem:** AVG over every review on each view is too slow, and a user must never end up with two reviews of one business (double clicks, two devices)

**Changed:** the business row keeps rating_sum and review_count; reviews get a unique constraint

- In one transaction: insert the review and UPDATE business SET rating_sum = rating_sum + r, review_count = review_count + 1, updated_at = now(); average = sum / count
- Contention is low: \~12 reviews/s overall, a few a minute even for popular businesses, and the row lock lasts milliseconds
- Edit and delete (below the line) adjust the sum the same way (new − old, or − old), in the same transaction with the same updated_at bump
- UNIQUE (business_id, user_id): a second insert fails → 409 with the existing review, "you already reviewed this; edit it instead". A check-then-insert in code alone would race
- Retries: a retried POST hits the same UNIQUE row, so it can't create a second review; its 409 carries the existing review, which the client shows

**Trade-off:** I chose a stored sum and count in the review's transaction because it's exact, one short row lock, and \~12 reviews/s is nothing. A periodic batch recompute also works and is better when one business takes hundreds of writes/s; I'd switch (or split the counter) if that row showed lock contention.

**When things fail:** the transaction fails → neither the review nor the rating changes; the client retries

**In the interview:** "I keep rating_sum and review_count on the business row. One transaction inserts the review, adds its rating to the sum, and bumps the count and updated_at, so the average is sum over count, always exact. For one review per user, a UNIQUE constraint on business and user does the enforcing, because a check-then-insert in code would race across two devices; a second insert gets a 409 saying edit instead. A retried POST hits the same constraint, so its 409 carries the existing review and the client just shows it. I chose a stored sum in the same transaction over a periodic batch recompute because it's exact with one short row lock; I'd switch, or split the counter, if one business took hundreds of writes a second. Here I'd do the math: 1M reviews a day is about 12 a second, a few a minute even on popular businesses, so contention is nothing."

### Step 3 · DD3 Fast business pages: cache, cursors

![Step 3 · DD3 Fast business pages: cache, cursors](diagrams/step-3.png)

#### DD3 · Fast business pages

**Problem:** popular businesses are viewed millions of times, and some have tens of thousands of reviews

**Added:** Redis cache for business pages; cursor pagination for reviews; read replicas

- Business service caches the details + first page of reviews in Redis with a \~1 min TTL; a miss takes a short rebuild lock (SET NX, \~2 s) so one request rebuilds from a read replica while others wait briefly
- Invalidation: after any review commit (insert, edit, delete), the Business service deletes the page key once. If a lagging replica refills the old page, the TTL fixes it within a minute
- The author sees their own review at once: the POST returns it and the client shows it
- Reviews come newest first, paged by a cursor (created_at, review_id) on an index (business_id, created_at DESC, review_id DESC), never OFFSET
- Page reads go to read replicas; the primary takes writes. Photos come from a CDN (not drawn)
- Size: 1B reviews × \~0.5 KB ≈ 500 GB plus indexes, under 1 TB: one primary with read replicas holds it, and writes are \~12/s, so no sharding. \~20k page views/s at peak. With a 1-minute TTL at most 20k × 60 = 1.2M keys are live; assuming \~10 KB each (details + first page of reviews) that's \~12 GB, one Redis node. A hot page costs one rebuild a minute whatever its traffic; each page misses about once a minute, plus once per new review on it (\~12/s across all pages), and misses go to replicas

**Trade-off:** I chose delete-on-write plus a 1-minute TTL because it's one line in the write path and pages may lag anyway. CDC-driven invalidation with a delayed second delete also works and is better when many services write the same data or stale pages must clear in seconds; I'd switch if writes started bypassing the Business service.

**When things fail:**

- Redis down → reads go to replicas: slower, still correct
- The delete fails → the page is stale for at most one TTL (\~1 min)

**In the interview:** "A business page is the same for everyone, so the Business service caches the details plus the first page of reviews in Redis with a one-minute TTL. On a miss, a short SET NX lock lets one request rebuild from a read replica while others wait. After a review commits, the same service deletes the page key once; if a lagging replica refills the old page, the TTL fixes it within a minute. Reviews are paged newest first by a created_at and review_id cursor, never OFFSET. I chose delete-on-write plus a TTL over CDC-driven invalidation because it's one line in the write path and pages may lag a minute anyway; I'd switch if writes started bypassing the Business service. Here I'd do the math: about 20k page views a second at peak; with a one-minute TTL at most 1.2M keys are live, about 12 GB at 10 KB each, one Redis node, and each hot page costs one rebuild a minute."

### Step 4 · DD4 Search by place names

![Step 4 · DD4 Search by place names](diagrams/step-4.png)

#### DD4 · Search by place names

**Problem:** people search near "Mission District, SF", a named area with a real boundary, not a lat/long and a radius

**Added:** a places index in Elasticsearch; the re-index cron tags businesses with place ids

- A places index holds cities and neighborhoods with their boundary polygons, from a public dataset, updated rarely
- When the re-index cron indexes a business, it looks up the places containing its location (city, neighborhood) and stores their ids on the doc. A search by place becomes a term filter on place_ids
- The user types the place in a separate "Near" box (as on Yelp), sent as location=; Search service resolves it in the places index, then filters by that place_id instead of a radius. Distance is measured from the user's lat/long if sent, else from the place's center
- No place matches → fall back to lat/long + radius if sent; an ambiguous name ("Mission") → offer the top matches
- When the places dataset changes (rare), the cron runs one full pass over all 10M businesses by business_id range, upserting with the same updated_at version (external_gte lets it apply)

**Trade-off:** I chose precomputed place ids because each polygon check runs once per indexed business, not on every search. Filtering each search by the polygon (geo_shape) also works and is better when boundaries change often or users draw their own areas; I'd switch if place data changed daily.

**When things fail:** places index unavailable → fall back to lat/long + radius

**In the interview:** "People search near a named area, so I add a places index in Elasticsearch with cities and neighborhoods and their boundary polygons, from a public dataset. When the re-index cron indexes a business, it looks up the places containing its location and stores their ids on the doc. The user types the place in a separate Near box; the Search service resolves it in the places index and filters by that place_id instead of a radius. An ambiguous name returns the top matches to pick from; no match, or the places index being down, falls back to lat, long and radius. I chose precomputed place ids over filtering each search by the polygon because the check runs once per business, not on every search; I'd switch if boundaries changed daily or users drew their own areas. Here I'd do the math: tagging is one polygon lookup per business, 10M done once, versus a polygon check on each of 20k searches a second."
