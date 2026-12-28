# Google Maps (routing and ETA) · system design, step by step

**Company tags:** `Google`

PDF: [google-maps.pdf](google-maps.pdf)

> Part 2 · Design: every Route server holds the whole road graph in memory, cut into cells whose shortcuts are recomputed every minute from live speeds; navigating phones' GPS is map-matched in a stream into a speed per road segment; ETA walks the route forward in time; the phone navigates on its own and refreshes every 2 min; vector tiles come from a CDN

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users see the map: panning and zooming loads map tiles that the phone draws
2. Users get a driving route from A to B with an ETA that accounts for live traffic
3. While navigating, users get turn-by-turn directions and a new route when they go off-route or traffic makes another route clearly faster
4. Users see live traffic on the map (road colors)

Below the line: place search and geocoding (assume a service turns text into a point), alternative routes, avoid tolls or highways, walking, cycling and transit, offline maps, incident reports, Street View, editing map data (the map team's own pipeline feeds us roads)

### Non-functional requirements

- **Fast:** a route or reroute < 1 s at p99 on the phone (server search \~5 ms); a tile < 100 ms from the CDN
- **Fresh traffic:** a new jam shows in new routes within \~2 min, in road colors within \~3 min, and for someone already driving at the next refresh (\~3 min typical, 4.5 at most)
- **Accurate ETA:** median error under 10% on finished trips, measured continuously
- **Available:** 99.99% for routing; navigation keeps working on the phone through network loss; old traffic data falls back to typical speeds, never stays stuck
- **Scale (assumed):** 500M route requests/day (\~5.8k/s average, \~20k/s peak); 5M people navigating at peak, a GPS point each second sent in 15 s batches → 5M points/s, \~333k requests/s; 300M map sessions/day × \~40 tiles = 12B tile requests/day (\~140k/s average, \~500k/s peak); world road graph \~200M intersections, \~500M directed road segments

### API

**Core**

- GET {CDN}/tiles/{z}/{x}/{y}.pbf → vector tile · GET {CDN}/traffic/{z}/{x}/{y} → segment_id → congestion level
- POST /routes {origin, destination, heading?} → {polyline, steps, segment_ids, eta, distance}
- POST /routes/refresh {position, heading, destination, remaining segment_ids} → {eta, faster_route?} (every 2 min while navigating)
- POST /pings {session_id, points: [lat, lng, ts, speed, heading, accuracy], arrival?: {city, first_eta_s, actual_s}} → 204 (every 15 s while navigating; arrival goes in one final call with no points)

**Below the line**

- GET /places?q= · POST /routes with alternatives or avoid options · offline region downloads

Auth: an API key per app, OAuth for signed-in users; pings carry a random per-trip session_id, never the user id

### Entities

**Core**

- **road segment** (Map DB): segment_id (stable across builds), from_node, to_node, length, road class, speed limit, one-way, name, geometry; turn restrictions as (from_segment, to_segment) pairs
- **route** (returned, not stored): polyline, steps (maneuver, road name, distance), segment_ids, eta

**Used by the deep dives**

- **graph file** (DD1, object store, nightly): nodes, edges, each node's cell at two levels, border points per cell
- **live speed** (DD2, object store snapshot each minute, in memory on Route servers): segment_id → speed, sample count
- **speed profile** (DD3): segment_id × hour of week (168) → typical speed
- **vector tile** (DD4, object store): /tiles/{z}/{x}/{y}.pbf, roads with segment_id, buildings, labels

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · map:** the app asks Tile service for each 256 px tile; it queries the tile's roads from PostGIS and renders a PNG

**Core 2 · route:** Route service loads the road graph from Map DB at start and runs A* with travel time = length ÷ current speed of each segment; ETA = sum of segment times; it returns the polyline, steps and ETA

**Core 3 · navigate:** the phone follows the steps against its GPS; off the line for a few fixes → it asks for a new route from where it is

**Core 4 · traffic:** phones send a GPS point every second; Location service inserts it into Map DB; a job every minute snaps each point to the nearest road and averages speed per segment; routes and road colors read that table

**Why start here:** the shortest path that covers all four; then fix the problems one at a time

**Problems:**

1. A* across a country settles millions of intersections, about a second or more per route; 20k routes/s at peak won't fit
2. 5M GPS points/s can't go into one SQL database, and snapping each point to the nearest road puts highway cars on the frontage road beside them
3. ETA uses today's speeds for the whole trip, so a 2-hour drive into rush hour is wrong; a driver already on a route never hears about a new jam
4. Rendering every tile on request: 500k tiles/s at peak × \~50 ms each ≈ 25k cores, all hitting PostGIS

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Fast routes: cells with shortcuts

![Step 1 · DD1 Fast routes: cells with shortcuts](diagrams/step-1.png)

#### DD1 · A route in \~5 ms on a 500M-segment graph

**Problem:** plain A* explores almost everything between A and B; for long trips that's millions of nodes per query, and travel times change every minute, so anything precomputed must be cheap to redo

**Changed:** a nightly Map build job cuts the graph into cells and writes a graph file to the object store; every Route server loads the whole file into memory and keeps shortcuts per cell

- **Cells:** the build partitions the graph at two levels, \~10k intersections per level-1 cell (\~20k cells) and \~500k per level-2 cell (\~400 cells), cutting where few roads cross (rivers, ridges, borders). A border point is the end of a segment that crosses a cell edge
- **Shortcuts:** for each cell, the best travel time from every border point to every other, computed inside the cell; level 1 from road segments, level 2 from level-1 shortcuts. \~3 GB in all
- **Query:** a two-sided search (from A and from B) uses real road segments only in the cells holding A or B, and shortcuts everywhere else, the coarsest level that doesn't contain A or B; it settles tens of thousands of nodes instead of millions. The winning path's shortcuts are unpacked into real segments by a small search inside each cell, giving the polyline and the steps
- **Live weights:** every minute each server applies the new speeds (DD2) to a second copy of the weights, recomputes every cell's shortcuts bottom-up (cells are independent, so it's parallel), then swaps a pointer; searches in flight finish on the old copy
- **Edge cases:** turn restrictions and turn costs live on segment pairs, so the search runs over segments, not intersections; origin and destination snap to the nearest segments within 50 m (both directions, heading if given) from an in-memory grid; a closed road gets infinite time; no path (an island without a ferry) → 404 "no route"
- **New map data:** the nightly graph file is checked on a fixed set of 10k test trips (reject if the median ETA moves > 5%), then servers load it in a rolling restart; segment_ids are stable, so live speeds still apply

**Size:** graph in memory: 200M nodes × 8 B = 1.6 GB, 500M segments × 16 B = 8 GB, road shapes for polylines \~20 GB, shortcuts 3 GB × 2 copies, profiles 3.4 GB (DD3) → \~40 GB per server. Peak 70k searches/s (20k new + 8k off-route + 42k refresh, DD3) × 5 ms = 350 cores; at \~50% busy that is 700 cores, plus \~6 s of customization a minute (\~10%) → \~25 servers of 32 cores

**When things fail:** a Route server dies → the load balancer drops it and the phone retries on another; nothing is lost because servers are stateless. A new server loads 40 GB from the object store in \~2 min before taking traffic. A bad graph build fails the test trips and the old one stays

**Trade-off:** I chose cells with shortcuts recomputed every minute because traffic changes weights constantly and a full recompute takes seconds. Contraction hierarchies answer faster but take far longer to rebuild after weight changes; they're better for static weights like walking. Routing tiles loaded from the object store on demand are better when the graph can't fit in memory or routes run on the phone.

**In the interview:** "Every Route server holds the whole road graph in memory, about 40 GB, so any server answers any route. Plain A* across a country settles millions of nodes, which is too slow. So a nightly build cuts the graph into cells at two levels, about 10k and 500k intersections, cutting where few roads cross. For each cell we store the best travel time between every pair of its border points: shortcuts. A query uses real roads only in the cells around A and B and jumps across everything in between on shortcuts, so it settles tens of thousands of nodes, about 5 ms. Shortcuts depend on travel times, so every minute each server recomputes all of them from live speeds in about 6 seconds and swaps them in. Turn restrictions sit on segment pairs; an unreachable point returns no route. Contraction hierarchies are faster per query but slow to rebuild, so they suit static weights like walking. Here I'd do the math: 70k searches a second at peak times 5 ms is 350 cores; at half load that's about 25 servers of 32 cores."

### Step 2 · DD2 Live traffic: map-matched GPS in a stream

![Step 2 · DD2 Live traffic: map-matched GPS in a stream](diagrams/step-2.png)

#### DD2 · 5M GPS points/s into a speed per segment every minute

**Problem:** 5M points/s, each needing the right road; nearest-road snapping is wrong at interchanges and next to parallel roads; a few phones on a quiet road give noisy speeds; Route servers need the result within \~2 min

**Changed:** Location service only validates and writes to Kafka; Traffic workers (Flink) map-match and aggregate; every minute they write a full snapshot of live speeds to the object store, which Route servers pull

- **Ping:** the phone samples GPS each second and sends a batch every 15 s with a random per-trip session_id, plus its previous batch's last 2 points for continuity; Location service drops points with accuracy worse than 50 m and writes the batch to Kafka keyed by the \~10 km cell of its first point (a big metro spreads over many keys, so no single task gets hot)
- **Map matching:** each worker holds its cells' roads plus a 1 km margin from the graph file, so a batch crossing a cell edge still matches. For a batch it finds candidate segments within 30 m of each point and picks the connected path that best fits the points, their heading and speed (a Viterbi search over candidates). This keeps a highway car off the frontage road. The output is a speed per matched segment for this batch: distance covered on it ÷ time spent on it (partial segments count), so no per-trip state is needed across batches
- **Speed per segment:** keyed by segment_id, a 2-minute window sliding every minute takes the median speed over trips (widened to 5 min when it has < 3 trips); with at least 3 trips it's the live speed, with fewer it blends toward the typical speed (DD3) by sample count. Traffic-light waits stay in, which is right for ETA
- **Publish:** every 60 s each worker writes the full live speeds of its segments (those with trips in the window) to speeds/{minute}/part-{n} in the object store; Route servers poll every 10 s and, for each part-{n}, take its newest file (DD1). A segment missing from it uses its profile, so a cleared jam can't stick and a steady jam is still republished every minute; a part older than 5 min is ignored. A new Route server just reads the newest snapshot
- **Privacy:** no user id on points; the phone skips its first 500 m and stops sending 500 m before the destination; Kafka keeps points 1 day, only for checkpoint replay

**Size:** 5M points/s ÷ 15 per batch ≈ 333k requests/s ÷ \~10k per host ≈ 35 Location hosts; 5M × \~20 B = 100 MB/s into Kafka (300 MB/s with 3 replicas). Matching at \~20 µs a point = 100 cores; a car crosses a segment about every 10 s → 500k segment samples/s. \~10M segments with live data × 6 B ≈ 60 MB a minute; 25 Route servers pull 1.5 GB a minute (\~25 MB/s). Lag: 15 s batch + \~60 s for the 2-min median to flip + up to 60 s to the next publish + 10 s poll + 6 s customization ≈ 1.5–2.5 min, \~2 min typical; Kafka 1 day × 100 MB/s ≈ 9 TB (×3 replicas)

**When things fail:** a worker dies → Flink restarts it from its last checkpoint in \~1 min; its part of the snapshot stops updating, and past 5 min Route servers use typical speeds for those segments. Location service is unreachable → the phone keeps up to 2 min of points and retries, then drops older ones. One odd phone (a train beside the highway, a parked car) is outvoted by the median over 3+ trips

**Trade-off:** I chose a stream job because matching and grouping by segment need a shuffle at 5M points/s, and a minute-level answer is enough. A batch job every few minutes is simpler and fine if a \~10 min traffic delay were acceptable; I'd switch only if freshness stopped mattering.

**In the interview:** "Phones send a GPS point each second in 15-second batches, with a random per-trip id, never the user id. Location service only validates and writes them to Kafka, keyed by a 10 km cell, so no metro overloads one task. The worker map-matches each batch: the connected road path that best fits the points, heading and speed, which keeps a highway car off the frontage road. That gives a speed per segment for the batch, with no per-trip state. Keyed by segment, a 2-minute sliding window takes the median over at least 3 trips; fewer blend toward the typical speed. Every minute workers write a full snapshot of live speeds, so a steady jam stays and a cleared one falls back to its profile; Route servers pull it and recompute shortcuts. Parts older than 5 minutes are ignored. I chose a stream over a batch job so a jam shows in about 2 minutes, not 10. Here I'd do the math: 5M points a second is 333k requests a second and 100 MB/s into Kafka; the snapshot is 10M segments times 6 bytes, 60 MB a minute."

### Step 3 · DD3 ETA in time, navigation and rerouting

![Step 3 · DD3 ETA in time, navigation and rerouting](diagrams/step-3.png)

#### DD3 · An ETA for when you get there, and a new route when it's clearly better

**Problem:** a segment you reach in an hour will not have today's speed then; a driver on a route must hear about a new jam or a cleared road, without flapping between routes, and without the server tracking 5M sessions

**Changed:** Traffic workers also keep a typical speed per segment and hour of week; Route service computes ETA by walking the route in time and answers stateless refreshes; the phone navigates on its own

- **Profiles:** for each segment with enough data (\~20M of them), the typical speed for each of 168 hours of the week; each hour, profile[segment][hour of week] = 0.8 × old + 0.2 × that hour's mean live speed; written to the object store daily; other segments use a road-class default
- **ETA walk:** start the clock at now and step along the route; each segment's speed = w × live + (1 − w) × profile[hour when you get there], with w = 1 − minutes ahead ÷ 60 (0 past an hour); add turn costs; the search itself uses departure-time weights, which is close enough for nearly all trips
- **Phone navigates:** it has the polyline, steps and segment_ids, so voice prompts run from local GPS through tunnels and dead zones; off the line by > 40 m for 3 fixes in a row → POST /routes from here with its heading, so the new route doesn't start with a U-turn
- **Refresh every 2 min (jittered):** the phone sends its remaining segment_ids (\~4 KB); any Route server prices them with current speeds and runs a fresh search from the position. It offers the new route only if it saves ≥ 10% and ≥ 2 min, else returns the updated ETA. No session state on the server
- **Herding:** if many drivers take the same detour and it jams, the next minute's speeds show it; the 10% and 2 min bar keeps them from flapping back
- **Accuracy:** on arrival the phone sends one final ping call with no points, carrying the city, its first ETA and the actual trip time; Traffic workers track median error per city and hour. If there's time: a learned correction trained on those trips

**Size:** refresh: 5M sessions ÷ 120 s ≈ 42k/s, each a 5 ms search plus a walk over \~1k segments → \~210 cores, and 42k × 4 KB ≈ 170 MB/s in; off-route: one per session per \~10 min ≈ 8k/s; with 20k new routes that is the 70k searches/s in DD1. Profiles: 20M × 168 × 1 B = 3.4 GB on each Route server

**When things fail:** the phone loses network → it keeps navigating the last route with the last ETA, and refreshes when back. A Route server dies mid-refresh → the phone retries another; nothing was held on the server. Live speeds missing → profile; profile missing → road-class default

**Trade-off:** I chose a time-walked ETA on top of departure-time search because it fixes the ETA for long trips at almost no cost and stays explainable. A fully time-dependent search is better when route choice itself must dodge rush hour hours ahead; I'd add it for trips over \~2 hours if their ETA error stayed high.

**In the interview:** "The phone gets the whole route, its steps and segment ids, and navigates on its own: voice prompts come from local GPS, so tunnels don't break it. If it's more than 40 meters off the line for 3 fixes in a row, it asks for a new route from where it is, with its heading, so we don't start with a U-turn. ETA walks the route forward in time: a segment reached soon uses its live speed, one reached an hour out uses its typical speed for that hour of the week, blended in between. Every 2 minutes the phone sends its remaining segments; any Route server prices them with fresh speeds, runs a new search, and only offers a new route if it saves 10% and 2 minutes, so drivers don't flap. The server keeps no session state. A fully time-dependent search would help very long trips; I'd add it if their error stayed high. Here I'd do the math: 5M sessions refreshing every 2 minutes is 42k searches a second, the biggest share of the 70k a second at peak."

### Step 4 · DD4 Map tiles: prebuilt vector tiles on a CDN

![Step 4 · DD4 Map tiles: prebuilt vector tiles on a CDN](diagrams/step-4.png)

#### DD4 · 500k tiles/s without rendering on request

**Problem:** rendering on request costs \~25k cores and hammers PostGIS, yet the map changes only a little each day; traffic colors change every minute and must not force base tiles to change

**Changed:** the Map build job also writes vector tiles to the object store; a CDN serves them; Tile service is gone. Route servers serve a thin traffic layer through the same CDN

- **Vector tiles:** zoom 0–14, each tile holds roads (with segment_id), buildings, water and labels as geometry, simplified per zoom (minor roads dropped at low zoom). The phone draws them on the GPU, rotates and tilts, picks the label language, and over-zooms past 14 from the zoom-14 data
- **Build:** each night the job finds tiles whose features changed since the last build and rewrites only those; empty ocean tiles are one shared object
- **Caching:** Cache-Control max-age 1 day with stale-while-revalidate and stale-if-error; ETag = content hash, so an unchanged tile revalidates as a 304; a tiered CDN (origin shield) fetches each tile from the origin about once per region; the phone keeps an LRU disk cache
- **Traffic layer:** GET /traffic/{z}/{x}/{y} at zoom 8, 10 and 12 returns only the segments that aren't free-flowing, as (segment_id, level) pairs of \~5 B, from the speeds Route servers already hold; zoom 8 holds major roads only; cached 30 s, and the phone refetches visible traffic tiles every 30 s. The phone colors the base tile's roads by segment_id, using the nearest traffic zoom at or below its own
- **The route line** is drawn by the phone from the route's polyline, not from tiles

**Size:** 12B tile requests/day ≈ 140k/s average, \~500k/s peak; at a 99% hit rate the object store sees \~5k/s. Zoom 0–14 is \~358M tile positions (4^14 = 268M at zoom 14, ×4/3 for all zooms); most are ocean or nearly empty, so the world is on the order of 100 GB. Raster PNGs to zoom 18 would be \~92B tiles (4^18 × 4/3), and every style change would mean re-rendering. Traffic: a dense zoom-12 tile has \~20k segments, \~20% slow at rush hour → 4k × 5 B ≈ 20 KB; if \~200k distinct traffic tiles are viewed a minute across \~5 shield regions with a 30 s cache, that's \~33k origin hits/s at \~0.2 ms ≈ 7 cores. Road colors: \~2 min speed lag + up to 30 s cache + up to 30 s refetch ≈ 3 min

**When things fail:** the object store is slow or down → the CDN serves stale tiles; a CDN PoP fails → requests go to the next PoP. A bad tile build (feature count off by > 1%) is not uploaded; if one slips through, restore the previous object versions and purge those paths. Route servers down for traffic tiles → the map shows no colors, base map unaffected

**Trade-off:** I chose prebuilt vector tiles because map data changes slowly, they're small, and the phone can restyle and rotate without new tiles. Raster tiles are better for satellite imagery and very weak clients; rendering on request with a cache is better when styles change per customer.

**In the interview:** "Map data changes slowly, so tiles are built ahead, not rendered per request. The nightly build writes vector tiles, zoom 0 to 14, with roads, buildings and labels as geometry simplified per zoom, and rewrites only tiles whose features changed. The phone draws them on the GPU, rotates them, picks the label language and over-zooms past 14. Tiles sit in the object store behind the CDN with a one-day max-age and a content-hash ETag; if the origin is slow, the CDN serves stale. Traffic is a separate thin layer: only the slow segments with their congestion level, about 20 KB for a dense city tile, served by Route servers from the speeds they already hold and cached 30 seconds, so base tiles never churn. Empty ocean tiles are one shared object. I chose vector over raster because raster to zoom 18 is about 92B images and restyling means re-rendering; raster suits satellite imagery. Here I'd do the math: 300M map sessions times 40 tiles is 12B a day, about 500k a second at peak; at a 99% hit rate the object store sees about 5k a second."
