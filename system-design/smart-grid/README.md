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
- publish devices/{id}/reported {state, version}
- subscribe devices/{id}/desired → {settings + version, override + version}

**Users and operators**

- PUT /devices/{id}/desired {settings} → version
- GET /devices/{id} → desired, reported, connected, last_seen
- GET /usage?scope=device|home|region&id&from&to&step
- POST /grid-events {region, target_kw, start, end} → event_id (at most 4 h long)
- GET /grid-events/{id} → devices sent / applied (reported), measured reduction vs target
- POST /grid-events/{id}:cancel

### Entities

**Core**

- **device**: device_id PK, home_id, type, region and feeder (the grid segment it sits on), capabilities (max kW it can shed), opted in to grid events
- **shadow** (Cassandra, key device_id): desired settings {homeowner settings, version, opted_out_event_id}, desired override {event_id, override_version, action, expires_at, duration}, reported {state, versions applied, at} (connected and last_seen come from Redis: the connection registry and latest value)
- **grid_event**: event_id PK, region, target_kw, start, end, state, counts, control group device ids, created_by
- **event_device** (Cassandra, key (event_id, batch)): the chosen device ids of that batch, each with its frozen pre-event 15-min average; the planner updates it on add / release

**Telemetry**

- raw messages in Kafka, then Parquet files in object storage; rollups per device / home / feeder / region in a time-series DB; current values in Redis

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · telemetry:** devices POST a reading every 10 s; API servers insert a row

**Core 2 · usage:** dashboards query Postgres and sum rows per home or region

**Core 3 · commands:** a command is a row; devices poll for new rows every minute and apply them

**Core 4 · status:** devices POST "applied" back; operators count rows

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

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
- **Rollups:** the stream processor sums power per home, feeder and region in 10 s windows and emits each window \~2 s after it closes (a short watermark); a reading that arrives later updates the window again. Results go to Redis (current value, pushed to open dashboards over WebSocket) and to the time-series DB (history)
- **Late and offline data:** a device that was offline uploads its buffered readings with their original timestamps; those more than a few minutes late land in raw storage, and an hourly batch job recomputes the affected rollups from raw. Live readings go into windows by the broker's receive time, so a device's wrong clock can't make them late; the device's own timestamp is used only for buffered uploads, shifted by the clock offset measured from its first live message after reconnecting
- **Retention:** raw Parquet 30 days; 1-minute rollups 1 year, 1-hour rollups 2 years

**Size:** 1M messages/s × 200 B = 200 MB/s into Kafka (\~1 MB/s per partition); raw storage 200 MB/s × 86,400 ≈ 17 TB/day before compression, \~2–3 TB after, ≈ 80 TB for 30 days. Redis keeps the latest value per device (1M overwrites/s, pipelined, on a sharded cluster of \~10–20 nodes) plus home, feeder and region rollups; a home's live view reads its devices, operators read feeder and region rollups. The time-series DB gets 1-minute device rollups (10M × 1,440 ≈ 14B points/day, \~170k writes/s, \~10 TB/year compressed) and 10 s feeder and region rollups

**When things fail:** a broker dies → its devices reconnect to another broker within seconds (random backoff, so 100k devices don't reconnect at once) and send their buffer. Stream processor restarts → it resumes from Kafka offsets and its checkpointed window state, so rollups don't double count

**Trade-off:** I chose MQTT brokers plus Kafka because the same connection carries commands back and Kafka absorbs bursts after an outage. Devices posting HTTP batches every minute is simpler and cheaper on connections, but gives no fast path back to the device; I'd use it only for telemetry-only devices like plain meters.

**In the interview:** "Devices hold MQTT connections to about 100 brokers, and the same connection is our path back for commands. Brokers forward telemetry to Kafka, partitioned by device, so a slow consumer never pushes back on devices. A stream processor sums power per home, feeder and region in 10-second windows and emits each about 2 seconds after it closes, into Redis for live dashboards and the time-series DB. Live readings use the broker's receive time, so a wrong device clock can't make them late; buffered uploads from offline devices that are minutes late go to raw storage and an hourly job recomputes those rollups. If a broker dies, its devices reconnect elsewhere with random backoff. I chose this over HTTP batches every minute, which are simpler but have no fast path back; I'd use those only for telemetry-only meters. Here I'd do the math: 10M devices every 10 seconds is 1M messages a second at 200 bytes, 200 MB a second, and about 80 TB of raw for 30 days."

### Step 2 · DD2 Commands: desired and reported state

![Step 2 · DD2 Commands: desired and reported state](diagrams/step-2.png)

#### DD2 · Apply the latest command exactly once, even after an outage

**Problem:** a queue of commands replays stale or conflicting ones after an outage, and polling makes commands slow

**Changed:** each device has one desired state with a version and one reported state; we push the whole desired state, never a list of commands; a reconciler resends until they match

- **Shadow:** desired has two parts with their own versions: the homeowner's settings, and an optional grid override (DD3) that only the planner writes; reported = what the device says it is doing, with the versions it applied. Stored in Cassandra by device_id
- **Write path:** the API first adds the device to the reconciler's pending set (harmless if the write loses, since the reconciler drops devices that already match), then writes the settings part with version + 1 (a conditional write on the old version, so two homeowner apps can't both win), then the API looks up the device's broker in the connection registry and publishes the whole desired state on devices/{id}/desired
- **Device:** applies each part only if its version is higher than the last one it applied for that part, so duplicates and reordering are harmless. It always enforces its own safety limits (battery never below 20%, thermostat only within the homeowner's comfort band) whatever it is told, then publishes reported with the version
- **Effective state:** the device computes it: the grid override while it is active and the homeowner opted in, otherwise the homeowner's settings. When the override expires, the device falls back by itself. A homeowner who changes a setting during an event opts that device out of it: the same versioned settings write sets opted_out_event_id to the active override's event_id, and the device ignores any override with that event_id, so a reboot or reconnect doesn't re-apply it; the closed loop (DD3) replaces the lost cut
- **Offline devices:** on reconnect, the device asks for its current desired state and applies it; there is no backlog to replay, so a device offline for a week jumps straight to the latest settings
- **Reconciler:** the pending set is a Redis sorted set by send time; the reconciler reads reported messages from Kafka, updates the shadow and removes devices whose versions caught up. Every 30 s, for connected devices pending more than 30 s, it first drops those whose shadow already shows reported versions equal to desired, then resends to the rest; after 3 tries it marks the device "not applying" for the dashboard. No full scan of 10M rows

**Size:** a few thousand homeowner changes per second, trivial. Connection registry: 10M entries in Redis, updated on every connect. A command round trip: API → broker → device → broker ≈ 200–500 ms on a good link

**When things fail:** the publish is lost (broker died) → the device reconnects, fetches desired, converges. Shadow store unavailable → new commands fail with an error; devices keep running on their last state

**Trade-off:** I chose desired / reported state with versions because only the latest intent matters for a device, so outages and duplicates can't apply something stale. A durable command queue per device fits actions that must each happen once, like "run a self-test"; I'd add one for those few action types only.

**In the interview:** "Each device has a shadow in Cassandra: a desired state with two versioned parts, the homeowner's settings and an optional grid override, plus a reported state. The API adds the device to the reconciler's pending set, writes the settings with a conditional version bump so two apps can't both win, then publishes the whole desired state through the device's broker. The device applies a part only if its version is higher than what it applied, so duplicates and reordering are harmless, and it enforces its own safety limits. An offline device fetches its desired state on reconnect, with no backlog to replay. The reconciler removes devices once reported catches up, and resends every 30 seconds, up to 3 tries. I chose this over a command queue because only the latest intent matters; I'd add a queue only for one-off actions like a self-test. Here I'd do the math: a few thousand changes a second is trivial, and a round trip of 200 to 500 ms fits the 2-second target."

### Step 3 · DD3 Grid events: fan-out, fail-safe, closed loop

![Step 3 · DD3 Grid events: fan-out, fail-safe, closed loop](diagrams/step-3.png)

#### DD3 · Cut 200 MW in 60 s, safely

**Problem:** a grid event must reach 1M devices in seconds, must end even if we fail, and must actually cut the requested load

**Changed:** a planner picks enough devices, writes expiring overrides in bulk, and sends each broker one batch for its own devices; it then watches measured load and adds devices if the cut falls short

- **Pick:** when the event's start time arrives, the planner reads each opted-in, connected device's average power over the 15 min before the event (the stream processor keeps it in Redis next to the latest value) and flexibility, and picks devices (largest first, spread across feeders) until the expected cut is target × 1.2. In this example the region's opted-in fleet is mostly thermostats shedding \~0.25 kW each, so 240 MW takes \~1M devices. It stores each chosen device's 15-min pre-event average in event_device as a frozen baseline, and holds back a control group: a few thousand similar opted-in devices left out on purpose (their baselines frozen too). A device already in another active event, whose homeowner changed settings in the last hour, or that is near its safety limit, is skipped
- **Write:** the override is the same for every device in the event: {event_id, override_version, action, expires_at, duration}. override_version is a number that only grows across all events (a counter in the grid_event store), so every new event and every cancel beats anything a device has applied. The planner owns this field, so it writes it with plain (unconditional) writes. Expiry is enforced on the device: it ends the override at the earlier of expires_at and "received + duration" on its own monotonic clock, with a hard maximum of 4 h, so a wrong clock or our whole system failing can't keep it on. The server sends duration as the time left (expires_at − now by the server's clock) in every batch and every reconnect fetch, and drops an override that has already ended, so a device that reconnects late never restarts it
- **Fan-out:** the planner groups the chosen devices by broker (connection registry) and works per batch of \~1k devices: add the batch to the pending set, write those shadows and the batch's event_device row, then send the broker one message with the device ids and the shared override; the broker publishes to each device locally. Batches run in parallel across brokers, so delivery overlaps the writes
- **Closed loop:** every 10 s the stream processor sums each chosen device's drop from its frozen baseline (a rolling average would absorb the cut within 15 min), then subtracts the control group's change since each device's baseline time (scaled per device; control-group devices are never added), so natural drops like a compressor cycling off don't count as cut. Only devices that reported in the window count; a device silent for more than 30 s counts as not cut, so a broker outage never looks like a bigger cut. If that cut is short after 30 s, the planner adds more devices; if it overshoots a lot, it releases some. Opted-out devices don't count toward the cut
- **End:** whenever an override ends, by expiry or cancel, devices return to normal with a random delay of 0–5 min (the jitter is after the end, so the cut lasts the whole event), so 1M devices don't all turn back on in the same second (a rebound spike). Cancel = a new override_version with action "none" for this event's devices, sent the same way; the event stays active until the cancel writes finish, and new events skip devices of active events, so plain writes can't cancel a newer event
- **Guard rails:** operator role, a per-operator region limit (above it, a second approver), and an audit log

**Size:** 240 MW ÷ \~0.25 kW per thermostat ≈ 1M plain shadow writes in \~5 s ≈ 200k writes/s spread over the cluster, fine for Cassandra (no Paxos). Each broker gets \~10 batches of 1k and publishes \~10k messages, a few seconds, overlapping the writes, so 1M devices get the override in under 10 s. Acknowledgements: each device publishes reported as soon as it applies, so 1M acks arrive within \~10–20 s, before DD2's 30 s resend timeout

**When things fail:** a broker dies mid fan-out → its devices reconnect, fetch desired (which already holds the override) and apply it. Planner dies → the event's overrides are already in the shadows and devices expire them on time; a standby planner resumes the closed loop from the grid_event row and the event's event_device rows

**Trade-off:** I chose expiring overrides inside the desired state because they reuse DD2's path and end safely without us. A dedicated push channel that sends "stop now / resume now" messages is more direct, but a lost "resume" leaves homes without heat or charging; I'd only use it for sub-second frequency response, which runs on the device anyway.

**In the interview:** "The planner picks opted-in, connected devices by 15-minute average power, until the expected cut is the target times 1.2, freezing baselines and holding back a control group. The override carries a global override_version so new events and cancels always win, and the device ends it itself at the earlier of expires_at and a duration on its own clock, so our failure can't keep it on. Brokers get batches of 1k ids and publish locally. Every 10 seconds I measure the drop against frozen baselines, minus the control group's change; silent devices count as not cut, and if it's short after 30 seconds the planner adds devices. Devices return with 0 to 5 minutes of jitter, avoiding a rebound spike. I chose expiring overrides over stop and resume messages, because a lost resume leaves homes without heat; I'd use those only for sub-second frequency response. Here I'd do the math: 240 MW at 0.25 kW is about 1M devices: 200k writes a second for 5 seconds, delivered in under 10."
