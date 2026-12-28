# Smart Grid Device Control · system design, step by step

**Company tags:** `OpenAI`

PDF: [smart-grid.pdf](smart-grid.pdf)

> Part 2 · Design: devices hold MQTT connections; telemetry flows through Kafka into live rollups; every device has a desired / reported state record; fleet commands are expiring overrides, planned and checked against measured load

Generic metrics storage (TSDB, rollups, retention) is covered in [Metrics Monitoring](../metrics-monitoring/README.md); this design focuses on device connections, commands and grid events.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Devices in homes (batteries, thermostats, EV chargers, solar inverters) report telemetry: power, state of charge, temperature
2. Homeowners and grid operators see live usage per device, home and region, and history
3. Send commands: to one device (a homeowner changes a setting) or to a fleet (a grid event: "cut 200 MW of load in region X within 60 s")
4. Know whether a command took effect: desired vs reported state per device, offline devices catch up when they reconnect, operators see how many devices complied and how much load actually dropped

Below the line: billing, firmware updates, forecasting which devices to use, device onboarding

### Non-functional requirements

- **Scale (assumed):** 10M devices, telemetry every 10 s → 1M messages/s, \~200 bytes each (200 MB/s)
- **Fresh:** a device's reading shown ≤ 5 s after the device sends it; each 10 s home, feeder and region window on dashboards ≤ 5 s after it closes; a single-device command applied in ≤ 2 s when the device is online
- **Fleet speed:** a grid event reaches 1M devices in ≤ 10 s, so load drops within 60 s
- **Correct and safe:** a device never applies an older command over a newer one; a grid override ends by itself even if our system is down; a device never breaks its own safety limits (battery floor, comfort band)
- **Durable:** telemetry kept 2 years (raw for 30 days, then 1-minute and 1-hour rollups)

### API

**Device (MQTT over TLS, one client certificate per device)**

- publish devices/{id}/telemetry {ts, metrics}
- publish devices/{id}/reported {state, versions applied}
- subscribe devices/{id}/desired → {settings + version, override + version}

**Users and operators**

- PUT /devices/{id}/desired {settings} → version
- GET /devices/{id} → desired, reported, sync, connected, last_seen
- GET /usage?scope=device|home|region&id&from&to&step
- POST /grid-events {event_id (UUID made by the client), region, target_kw, start, end} → state (at most 4 h long; a retry with the same event_id returns the same event)
- GET /grid-events/{id} → devices sent / applied (reported), measured reduction vs target
- POST /grid-events/{id}:cancel

### Entities

**Core**

- **device** (Cassandra): device_id PK, home_id, type, region and feeder (the grid segment it sits on), opted in to grid events
- **shadow** (Cassandra, key device_id): desired settings {homeowner settings, version, updated_at, opted_out_event_id}, desired override {event_id, override_version, action, expires_at} (duration is computed on send), reported {state, versions applied, at}, sync (pending / not applying; applied is worked out on read, DD2) (connected and last_seen come from Redis: the connection registry and latest value)
- **grid_event** (Cassandra, inserted IF NOT EXISTS, so a retry can't reset it): event_id PK, region, target_kw, start, end, state, measured_kw (the planner's latest measured cut); sent and applied counts sit in a counter table keyed event_id (Cassandra counters need their own table)
- **event_device** (Cassandra, key (event_id, batch)): the chosen device ids of that batch, each with its frozen pre-event 15-min average; the planner updates it on add / release

**Telemetry**

- raw messages in Kafka, then Parquet files in object storage; rollups per device / home / feeder / region in Cassandra tables keyed (scope id, day), with TTLs (1-minute 1 year, 1-hour 2 years); current values in Redis, plus one sorted set per region: opted-in device_ids scored by 15-min average power (DD3)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · telemetry:** devices POST a reading every 10 s; API servers insert a row

**Core 2 · usage:** dashboards query Postgres and sum rows per home or region

**Core 3 · commands:** a command is a row; devices poll for new rows every minute and apply them

**Core 4 · status:** devices POST "applied" back; operators count rows

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. 1M inserts/s and region sums over raw rows: Postgres can't keep up, and dashboards are minutes behind
2. Commands wait up to a minute; a queue of old commands replays after an outage, so a device can apply stale or conflicting ones
3. A grid event means 1M command rows and 1M devices polling; nothing ends the event if our system fails, and nobody checks whether load really dropped

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Telemetry ingest and live usage

![Step 1 · DD1 Telemetry ingest and live usage](diagrams/step-1.png)

#### DD1 · Take 1M messages/s and keep dashboards 5 s fresh

**Problem:** one database can't take 1M writes/s and also sum millions of rows per region for every dashboard refresh

**Changed:** devices keep MQTT connections to a broker fleet; telemetry goes into Kafka; a stream processor keeps rollups; dashboards read precomputed values, not raw rows

- **Brokers:** MQTT is light on battery and cellular data, and a persistent connection also gives us a path back to the device (DD2). \~100 brokers × \~100k connections. A device authenticates with its own certificate and may only publish to its own topics
- **Kafka:** brokers forward telemetry to Kafka partitioned by device_id (\~200 partitions), so a slow consumer never pushes back on devices
- **Rollups:** the stream processor sums power per home, feeder and region in 10 s windows and emits each window \~2 s after it closes (a short watermark); a reading that arrives later updates the window again. Results go to Redis (current value, pushed to open dashboards over WebSocket) and to Cassandra rollup tables keyed (scope id, day) (history). The same job also writes 1-minute rollups per device, home, feeder and region, and builds the 1-hour ones from those rows after each hour ends; of the 10 s windows only feeder and region ones go to Cassandra (kept 30 days, like raw); home windows stay in Redis, since \~3M homes (assumed) would add \~300k writes/s, and a home's history is the 1-minute rollup
- **Late and offline data:** live readings go into windows by the broker's receive time, so a device's wrong clock can't make them late. A device that was offline uploads its buffered readings with their own timestamps, shifted by the clock offset measured from its first live message; the stream processor writes the device's 1-minute rows from them, then recomputes its 1-hour rows and its home's rows (one task per home) from the 1-minute rows in Cassandra. All of these overwrite by key, so a re-sent buffer never counts twice; the closed live windows stay as they are, and raw storage keeps every reading
- **Retention:** raw Parquet 30 days; 1-minute rollups 1 year, 1-hour rollups 2 years

**Size:** 1M messages/s × 200 B = 200 MB/s into Kafka (\~1 MB/s per partition); raw storage 200 MB/s × 86,400 ≈ 17 TB/day before compression, \~2 to 3 TB after, ≈ 80 TB for 30 days. Redis keeps the latest value per device (1M overwrites/s, pipelined, on a sharded cluster of \~10 to 20 nodes) plus home, feeder and region rollups. Cassandra gets 1-minute device rollups (10M × 1,440 ≈ 14B points/day, \~170k writes/s; at an assumed \~20 B per point after compression ≈ 280 GB/day, \~100 TB/year), 1-minute home rollups (\~3M homes, \~50k writes/s) and 10 s feeder and region rollups

**When things fail:** a broker dies → its devices reconnect to another broker within seconds (random backoff, so 100k devices don't reconnect at once) and send their buffer. Stream processor restarts → it resumes from Kafka offsets and its checkpointed window state, so rollups don't double count

**Trade-off:** I chose MQTT brokers plus Kafka because the same connection carries commands back and Kafka absorbs bursts after an outage. Devices posting HTTP batches every minute is simpler and cheaper on connections, but gives no fast path back to the device; I'd use it only for telemetry-only devices like plain meters. Rollup history goes in Cassandra tables, not a separate time-series DB, because reads are one key's time range; a TSDB (Metrics Monitoring) is better for ad-hoc aggregation across many series, and I'd add it if operators needed arbitrary group-bys.

**In the interview:** "Devices hold MQTT connections to about 100 brokers, and the same connection is our path back for commands. Brokers forward telemetry to Kafka, partitioned by device, so a slow consumer never pushes back on devices. A stream processor sums power per home, feeder and region in 10 second windows and emits each about 2 seconds after it closes, into Redis for live dashboards; Cassandra keeps 1-minute and 1-hour rollups for history. Live readings use the broker's receive time, so a wrong device clock can't make them late; buffered uploads from offline devices go into their device and home rollups instead of the closed live windows. If a broker dies, its devices reconnect elsewhere with random backoff. I chose this over HTTP batches every minute, which are simpler but have no fast path back; I'd use those only for telemetry-only meters. Here I'd do the math: 10M devices every 10 seconds is 1M messages a second at 200 bytes, 200 MB a second, about 17 TB a day, 2 to 3 compressed, so about 80 TB of raw for 30 days."

### Step 2 · DD2 Commands: desired and reported state

![Step 2 · DD2 Commands: desired and reported state](diagrams/step-2.png)

#### DD2 · Apply the latest command exactly once, even after an outage

**Problem:** a queue of commands replays stale or conflicting ones after an outage, and polling makes commands slow

**Changed:** each device has one desired state with a version and one reported state; we push the whole desired state, never a list of commands; a reconciler loop in the API servers resends until they match; shadows go into Cassandra next to DD1's rollups, and device rows move there from Postgres, so there is one database

- **Shadow:** desired has two parts with their own versions: the homeowner's settings, and an optional grid override (DD3) that only the planner writes; reported = what the device says it is doing, with the versions it applied
- **Write path:** the API adds the device and its new version to the pending set (harmless if the write loses), writes the settings part with version + 1 and sync = pending as a conditional write on the old version, so two homeowner apps can't both win, then looks up the device's broker in the connection registry and publishes the whole desired state on devices/{id}/desired
- **Device:** applies each part only if its version is higher than the last one it applied, so duplicates and reordering are harmless, and always enforces its own safety limits (battery never below 20%, thermostat only within the comfort band). It runs the override while active and opted in, else the homeowner's settings. A homeowner change during an event sets opted_out_event_id in the same versioned write, so the device ignores that event's override even after a reboot. On reconnect it fetches its current desired state: no backlog to replay
- **Reconciler (a loop in the API servers):** the pending set is a Redis sorted set of (device, part, version) by send time; the API servers consume reported messages from Kafka, update the shadow and remove the device's entries up to the versions it reported, so a newer command stays and is resent; once both parts have caught up GET shows applied: it compares the versions, so nothing more is written. Every 30 s one leader instance (a Redis lease) resends to connected devices pending more than 30 s whose shadow still differs; after 3 tries it marks the device "not applying". No full scan of 10M rows

**Size:** a few thousand homeowner changes per second, trivial. Connection registry: 10M entries in Redis. A command round trip: API → broker → device → broker ≈ 200 to 500 ms on a good link

**When things fail:** the publish is lost (broker died) → the device reconnects, fetches desired, converges. Shadow store unavailable → new commands fail with an error; devices keep running on their last state

**Trade-off:** I chose desired / reported state with versions because only the latest intent matters for a device, so outages and duplicates can't apply something stale. A durable command queue per device fits one-off actions like "run a self-test"; I'd add one for those only.

**In the interview:** "Each device has a shadow in Cassandra: a desired state with two versioned parts, the homeowner's settings and an optional grid override, plus a reported state. The API adds the device to the reconciler's pending set, writes the settings with a conditional version bump so two apps can't both win, then publishes the whole desired state through the device's broker. The device applies a part only if its version is higher than what it applied, so duplicates and reordering are harmless, and it enforces its own safety limits. An offline device fetches its desired state on reconnect, with no backlog to replay. The reconciler removes devices once reported catches up, and resends every 30 seconds, up to 3 tries. I chose this over a command queue because only the latest intent matters; I'd add a queue only for one-off actions like a self-test. Here I'd do the math: a few thousand changes a second is trivial, and a round trip of 200 to 500 ms fits the 2-second target."

### Step 3 · DD3 Grid events: fan-out, fail-safe, closed loop

![Step 3 · DD3 Grid events: fan-out, fail-safe, closed loop](diagrams/step-3.png)

#### DD3 · Cut 200 MW in 60 s, safely

**Problem:** a grid event must reach 1M devices in seconds, must end even if we fail, and must actually cut the requested load

**Changed:** a planner loop in the API servers (one leader per event, a Redis lease, like DD2's reconciler) picks enough devices, writes expiring overrides in bulk, and sends each broker one batch for its own devices; it then watches measured load and adds devices if the cut falls short

- **Pick:** about 1 min before the start time, the planner reads the region's sorted set in Redis from the top. The stream processor, which already maps each device to its region, keeps it: opted-in devices only, scored by average power over the last 15 min, updated each minute. For each page it batch-reads the devices' shadows, feeders and last_seen, and picks connected devices, largest first and spread across feeders, until the expected cut is target × 1.2. Here the fleet is mostly thermostats shedding \~0.25 kW, so 240 MW takes \~1M devices. Each chosen device's 15-min average goes into event_device as a frozen baseline. Devices already in an active event, changed by their homeowner in the last hour (settings updated_at), or near a safety limit are skipped. Picks and later adds for a region run under one region lease in Redis, so a device is in at most one active event. At the start time it only fans out
- **Expiring override:** {event_id, override_version, action, expires_at, duration}, the same for every device. override_version only grows across all events (a counter row in Cassandra, bumped with a lightweight transaction since events are rare), so every new event and every cancel wins; only the planner writes it, with plain writes. The device ends the override at the earlier of expires_at and "received + duration" on its own monotonic clock, at most 4 h, so a wrong clock or our whole system failing can't keep it on; the server always sends duration as the time left. An override doesn't survive a reboot: a rebooted device runs the homeowner's settings until it reconnects and fetches desired, whose duration is the time left, so it resumes only if the event is still on. At the end devices return with a random 0 to 5 min delay, so there is no rebound spike. Cancel = a new override_version with action "none", sent the same way; the event stays active until those writes finish, and new events skip devices of active events, so a plain cancel write never lands on a newer event
- **Fan-out:** the planner groups the devices by broker (connection registry) and, per batch of \~1k, adds them to the pending set, writes their shadows (override, sync = pending) and the event_device row, then sends the broker one message with the ids and the shared override; the broker publishes locally. Batches run in parallel across brokers
- **Closed loop:** every 10 s the planner reads the chosen devices' latest power and last_seen from Redis (pipelined) and sums each one's drop from the frozen baseline it wrote to event_device (a rolling average would absorb the cut within 15 min), then writes the total to measured_kw on the grid_event row, which GET /grid-events reads. A device silent for more than 30 s counts as not cut, so a broker outage never looks like a bigger cut; opted-out devices don't count. Short after 30 s → the planner adds devices; a big overshoot → it releases some. The planner adds to the event's sent counter as batches go out; the API servers that consume reported messages add, once a second, how many devices' reported override_version moved to the event's (Kafka keeps a device on one consumer, so each counts once). Counter adds from many servers don't lose updates, and one add a second per server keeps the row cool

**Size:** 240 MW ÷ \~0.25 kW per thermostat ≈ 1M plain shadow writes in \~5 s ≈ 200k writes/s spread over the cluster, fine for Cassandra (no Paxos). Each broker gets \~10 batches of 1k and publishes \~10k messages, a few seconds, overlapping the writes, so 1M devices get the override in under 10 s. 1M acks arrive within \~10 to 20 s, before DD2's 30 s resend. The closed loop reads \~1M latest values every 10 s ≈ 100k reads/s, \~5k to 10k per Redis node. The pick is done before the start: \~1M to 2M members of one region's sorted set in pages of 10k is ≤ 200 range reads, and checking those devices' shadows and last_seen at \~200k/s takes ≤ 10 s, inside the 1 min lead; keeping the sets fresh is 10M updates a minute ≈ 170k/s across the Redis nodes. An event that starts at once picks first (≤ 10 s) and then fans out in under 10 s, still well inside the 60 s

**When things fail:** a broker dies mid fan-out → its devices reconnect, fetch desired (which already holds the override) and apply it. The planner's API server dies → the event's overrides are already in the shadows and devices expire them on time; another API server takes the lease and resumes the closed loop from the grid_event row and the event's event_device rows

**Trade-off:** I chose expiring overrides inside the desired state because they reuse DD2's path and end safely without us. "Stop now / resume now" messages are more direct, but a lost "resume" leaves homes without heat; I'd only use them for sub-second frequency response.

**In the interview:** "A planner loop in the API servers, one leader per event through a Redis lease, picks devices a minute before the start: it reads the region's Redis sorted set of opted-in devices, largest 15-minute average first, takes connected ones spread across feeders, until the expected cut is the target times 1.2, and it freezes each baseline. The override carries a growing version, so new events and cancels win, and the device ends it on its own clock, so our failure can't keep it on. Every 10 seconds the planner reads their latest power from Redis and measures the drop against the frozen baselines; silent devices count as not cut, and if it's short after 30 seconds the planner adds devices. I chose expiring overrides over stop and resume messages, because a lost resume leaves homes without heat. Each broker gets its devices in batches of 1k with one shared override and publishes locally; a device that missed it fetches it on reconnect. Here I'd do the math: 240 MW at 0.25 kW is about 1M devices: 200k writes a second for 5 seconds, delivered in under 10."

**If there's time:**

- A control group of similar devices left out of the event, to subtract natural load changes from the measured cut
- Operator roles, a per-operator region limit with a second approver, and an audit log
- An hourly recompute of feeder and region rollups from raw, for late buffered uploads
