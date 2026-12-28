# Calendar Service · system design, step by step

**Company tags:** `Notion`

PDF: [calendar-service.pdf](calendar-service.pdf)

> Part 2 · Design: Postgres sharded by organization, so every query is a local join; times are GiST-indexed ranges and the organizer is an attendee too, so a week view or free/busy is one indexed lookup on attendee rows; a recurring event keeps its RRULE as the truth and materializes one row per instance 12 months ahead; a time change is one UPDATE over the attendees, with version checks and an outbox for notices; one worker per shard extends series, sends notices and scans instances by start time for reminders

The transactional outbox works as in [Webhook Delivery](../webhook-delivery/README.md); push and email with idempotency keys go through [Notification System](../notification-system/README.md); per-item delayed jobs, the alternative for reminders, are in [Job Scheduler](../job-scheduler/README.md). This design focuses on what differs: time-range queries in SQL, recurring rules, and one change that reaches thousands of people.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Users have calendars (one primary); they create, edit and delete events with a time, time zone, location and attendees
2. Attendees (same organization, another organization, or any email address) get an invite and RSVP: accepted, tentative or declined; the organizer sees the answers
3. View every event visible to me in a time window (day, week or month view): on calendars I own or that I'm invited to
4. Free/busy for a group of users over a window, and the common free slots
5. Recurring events with exceptions: one instance moved, cancelled or declined
6. Reminders by push or email N minutes before an event

Below the line: calendar sharing and delegation, rooms, working hours, search, attachments, video links, the device sync protocol

### Non-functional requirements

- **Correct:** a window view returns every instance that overlaps it exactly once; I see my own edits immediately; two edits never silently overwrite each other
- **Fast:** week view p99 < 200 ms; free/busy for 10 people p99 < 300 ms
- **Large events:** an edit to a 10k-attendee event commits in well under a second; everyone sees it on their next read (other organizations within seconds); notices go out within \~2 min of the last edit in a burst
- **Reminders:** sent at the due minute (within \~30 s), at least once, duplicates dropped
- **Scale (assumed):** 30M users in 200k organizations (largest 300k users), 10M daily active. 200M window reads/day (\~2.3k/s, peak \~7k/s); 10M free/busy queries/day (peak \~350/s, \~8 users each); 4M new single events + 0.3M new series a day, 6M edits and 15M RSVPs a day (peak \~900 writes/s); 5 attendees on average, the largest 100k; 50M active series; 50M reminders/day

### API

- POST /calendars/{id}/events {event_id (UUID from the client, so a retry returns the same event), title, start, end, time_zone, location?, rrule?, attendees, reminders?} → {event_id, version}
- PATCH /events/{id} {changes, version, scope: this / following / all, original_start?} → {version} or 409 · DELETE /events/{id}?scope=&original_start=
- PUT /events/{id}/rsvp {response, time_version, original_start?, seen_start?, token? (non-users, DD3)} → 200 or 409 (the time changed, look again)
- GET /users/me/events?from=&to= → instances in the window with my RSVP
- GET /events/{id}/attendees?cursor=&original_start=? → pages of 1k {email, rsvp} (organizer only; original_start gives that instance's answers)
- POST /freebusy {users, from, to, min_slot?} → busy intervals per user, and common free slots of at least min_slot

### Entities

All on Postgres; the key columns and indexes are in DD1.

- **user**, **calendar** (owner, primary or not)
- **event**: organizer's calendar, title, location, span (time range), time zone, rrule, busy (false = show as free), cancelled, version, time_version
- **attendee**: (event, email), user_id if one of our users, rsvp, the time_version it answers, reminder offsets, a copy of the span
- **occurrence**: one row per instance (a single event has one): original start, actual range, cancelled, modified
- **occurrence_rsvp**: an attendee's answer (by email) for one instance only

Used by the deep dives:

- **directory** (DD1): org → shard; **worker cursor** (DD3, DD4): per shard, the notifier's saved page and the scanner's last minute handed off
- **outbox** (DD3): (event_id, version, kind, original_start?, removed attendees, created_at) rows written in the edit's transaction
- **event mirror columns** (DD3): origin_event_id and origin_version on a mirror of another org's event

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create and invite:** the API inserts the event and one attendee row per invitee, then emails each invitee

**Core 2 · view:** SELECT events WHERE start_at >= :from AND start_at < :to AND (calendar is mine OR I'm an attendee)

**Core 3 · RSVP and free/busy:** RSVP updates the attendee row; free/busy merges each user's events in the app

**Core 4 · recurrence and reminders:** a recurring meeting is written as one row per instance for 2 years; a cron sends reminders for events starting soon

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. The view misses a meeting that started before the window (an 11 pm–1 am call), shows an event twice when it's mine and I'm invited, and the OR can't use one index; 16 TB doesn't fit one Postgres
2. One row per instance can't express "every Monday, forever", and "change all" rewrites hundreds of rows and loses single-instance edits
3. A time change to a 10k-person meeting sends 10k emails inside the request and races with RSVPs; the cron misses or repeats reminders on restarts and moves

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Schema, window query and free/busy

![Step 1 · DD1 Schema, window query and free/busy](diagrams/step-1.png)

#### DD1 · Every event in a window exactly once, and free/busy for a group, from indexes

**Problem:** "overlaps the window" needs both ends of an event; my events come from calendars I own and from invites, and an OR across two tables uses no single index

**Changed:** times are tstzrange columns ([start, end) in UTC); the organizer is always an accepted attendee, so attendee rows, each with a copy of the event's span, cover everything I own or am invited to. Indexes: attendees GiST (user_id, span) and unique (event_id, user_id); occurrences GiST (event_id, during)

Window query: start from my attendee rows (`a.user_id = :u AND a.span && :w`), join the event and its instances overlapping the window (`o.during && :w`), skip cancelled ones, and prefer a per-instance RSVP over the series answer.

- **Edges and duplicates:** ranges are half-open, so a meeting ending at 9:00 is not in a window starting at 9:00, while the 11 pm–1 am call shows on both days. (event_id, user_id) is unique, so my own event that I'm also invited to is one row
- **Why GiST and the span copy:** a btree on (user_id, start_at) can only bound start < :to, so it scans my whole history; GiST prunes on the id and both ends in one scan. The cost of the copy: a time change rewrites every attendee row (DD3), which it does anyway to reset RSVPs
- **Free/busy:** the same join for a list of users, skipping declined answers and "show as free" events, merged per user with range_agg; free slots are the window minus everyone's busy ranges, kept when at least min_slot
- **Shard by organization:** a small directory table (org → shard), cached in the API; an org's rows live together, so both queries are local joins. Cross-org free/busy runs on the other shards in parallel. Reads go to the primary, so I see my own edit at once

**Size:** events 4.3M/day (4M singles + 0.3M series) × \~1 KB ≈ 4.3 GB; attendees 4.3M × 5 = 21.5M × \~250 B ≈ 5.4 GB; instances \~30M/day (0.3M new series × 60 = 18M, plus 50M series × 60 ÷ 365 ≈ 8M extended, plus 4M singles) × \~175 B ≈ 5.3 GB; total ≈ 15 GB/day ≈ 5.5 TB/year, 3 years online ≈ 16 TB → 16 shards × \~1 TB. Peak per shard: 7k ÷ 16 ≈ 440 window reads/s at \~1 ms each, \~56 writes/s. The largest org (\~160 GB) fits on a shard

**When things fail:** a shard primary dies → the synchronous replica is promoted in \~30 s, no committed edit lost, only that shard's orgs see errors; a slow shard in a cross-org free/busy → that user comes back "unknown" after 300 ms

**Trade-off:** I chose one event row plus attendee rows, sharded by organization, over a copy per attendee sharded by user, because every query stays a local join and most edits are one row. Per-user copies are better for a consumer product where invites cross users at random; I'd switch if cross-org invites dominated.

**In the interview:** "Times are tstzrange columns and the organizer is always an accepted attendee, so everything I own or am invited to is in my attendee rows, each with a copy of the event's span. My window is one GiST lookup on user and span, joined to instances by overlap. Ranges are half-open, so the 11 pm call shows on both days, and the unique event and user pair means no duplicates. Free/busy is the same join for several users, merged with range_agg. Data is sharded by organization, so both are local joins; a slow shard in a cross-org free/busy returns that user as unknown after 300 ms. I chose this over a copy per attendee sharded by user because most edits stay one row; I'd switch if cross-org invites dominated. Here I'd do the math: about 15 GB a day is 16 TB for 3 years, so 16 shards of 1 TB; peak 7k reads a second is about 440 per shard at 1 ms, easy on the primary."

### Step 2 · DD2 Recurring events with exceptions

![Step 2 · DD2 Recurring events with exceptions](diagrams/step-2.png)

#### DD2 · RRULE as the truth, instances materialized per event

**Problem:** "weekly on Monday at 9:00, forever" can't be rows; read-time expansion pushes every query out of SQL; instances per attendee multiply every series edit

**Changed:** events.rrule is the truth; occurrences hold one row per instance for 12 months ahead, per event and not per attendee; exceptions are instance rows marked modified; a new shard worker (one per shard, with a standby) runs the materializer loop

- **Time zones:** the rule is expanded in the event's time_zone, so "9:00 every Monday" stays 9:00 local across daylight saving; a series' span runs from its first start to its last end (or is open-ended), so DD1 doesn't change
- **Exceptions:** move one instance → new during, modified = true, and original_start stays as its identity (the RECURRENCE-ID); every attendee except the organizer gets a needs_action occurrence_rsvp row for it (one INSERT … SELECT … ON CONFLICT (event_id, original_start, email) DO UPDATE SET rsvp = needs_action, so an earlier per-instance answer is reset, not a unique-key abort), since their answers were for the old time; a move outside the span widens the span on the event and its attendee copies. Cancel one → cancelled = true. "Decline only this one" is an occurrence_rsvp row
- **Rule edit ("all"):** one transaction: bump version, upsert the generated instances `ON CONFLICT (event_id, original_start) DO UPDATE … WHERE NOT modified`, delete instances the new rule no longer produces. A start-time change gives every instance a new original_start, so exceptions are dropped (the UI warns). "This and following" sets UNTIL on the old series before the chosen instance and creates a new series from it, in one transaction
- **Horizon:** the materializer extends series below 11 months to 13 months, one series per transaction with the same upsert, after locking the events row, so a rerun is harmless and a concurrent rule edit can't be overwritten. A view or free/busy window past the horizon expands the rule in the API

**Size:** 50M active series × \~60 instances a year ≈ 3B rows × \~175 B ≈ 525 GB, \~33 GB per shard; per attendee it would be × 5 = 15B rows.

**When things fail:** the materializer crashes → each series is its own idempotent transaction, so it resumes; it falls behind → there are still 11 months materialized

**Trade-off:** I chose materializing instances per event over expanding rules at read time, because window, free/busy and reminder queries stay plain indexed SQL. Read-time expansion is better when series are edited far more than read, or queries look years ahead.

**In the interview:** "The RRULE stays the truth, and I materialize one row per instance, per event and not per attendee, 12 months ahead. I expand in the event's time zone, so 9:00 every Monday stays 9:00 local across daylight saving. An exception is that instance's row flagged modified; original_start stays as its identity. A rule edit is one transaction that upserts instances, never overwriting modified rows, then deletes ones the new rule no longer produces; a start-time change drops exceptions and the UI warns. The materializer extends each series in its own transaction with the same upsert, so a crash just resumes, and if it falls behind there are still 11 months. I chose this over read-time expansion because window, free/busy and reminder queries stay plain indexed SQL; read-time wins if series are edited far more than read. Here I'd do the math: 50M series times about 60 instances is 3B rows, about 525 GB, 33 GB per shard; per attendee it would be 15B rows."

### Step 3 · DD3 Editing an event with thousands of attendees

![Step 3 · DD3 Editing an event with thousands of attendees](diagrams/step-3.png)

#### DD3 · Big edits commit fast, RSVPs never answer the wrong time, notices go out once

**Problem:** a 10k-person meeting is edited while people RSVP: no blocking on 10k emails, no lost updates, and an "accept" for the old time must not count for the new one

**Changed:** version checks; RSVPs tied to the time they answer; an outbox and a notifier loop in the shard worker; versioned mirrors for other orgs

- **Edit and lost updates:** title or location → one events row, seen by everyone on their next read. A time change → events, its instances and one UPDATE over its attendees in the same transaction: new span, rsvp = needs_action (the organizer's row stays accepted, DD1), time_version = the new version. Every edit is `UPDATE … WHERE version = :seen`; 0 rows → 409, reload and reapply
- **RSVP race:** `UPDATE attendees SET rsvp = :r WHERE event_id = :id AND user_id = :me AND time_version = :seen`. Edit and RSVP lock the same row, and the second re-checks its WHERE on the newest row, so an accept for the old time matches 0 rows → 409. A per-instance answer first locks its instance: `SELECT … FROM occurrences WHERE event_id = :id AND original_start = :os AND lower(during) = :seen_start FOR SHARE` (0 rows → 409), then upserts occurrence_rsvp. A move of that instance UPDATEs the same row, so the two serialize: an RSVP that waited re-checks against the new start and gets 409, and a move that waited resets the answer to needs_action (DD2)
- **Notices:** the edit inserts an outbox row (event_id, version, kind, and original_start when one instance changed). The notifier waits for 60 s with no newer row for the same event and instance (at most 5 min), so a burst of edits is one notice, then pages through attendees 1k at a time with a saved cursor and hands each to the notification system with key (event_id, version, email). A newer row for the same instance mid-way restarts it with that one; removed attendees are listed in the outbox row, skipped versions' lists included
- **Other orgs and non-users:** our users in another org get a mirror (event keyed by origin_event_id, instances, their attendee row) on their own shard, while their attendee row here has no user_id, so only the mirror shows and reminds them. The notifier writes the mirror at once, and it is applied only if its origin_version is newer; their RSVP comes back through their shard's outbox with the same time_version check. Non-users get an iCalendar email with SEQUENCE = time_version and Accept / Tentative / Decline links; each opens a page that sends the RSVP with a signed token (org_id, event_id, email, time_version, original_start?, seen_start?). It runs the same RSVP path (the series UPDATE, or the per-instance one when original_start is set), matched on email instead of user_id, on org_id's shard, so an old link gets "the time changed, see the new invite"

**Size:** 21.5M invites + 6M edits × 5 attendees ≈ 50M notices a day (\~600/s, peak \~2k/s); a 100k-person update is 100 pages, out in under a minute. The time-change UPDATE takes \~0.1–0.2 s for 10k attendees, 1–2 s for the 100k all-hands

**When things fail:** the notifier dies mid fan-out → the standby resumes from the saved cursor and the key drops the resent page; a mirror shard is down → the notifier retries it while email goes on, and the version check makes late updates harmless

**Trade-off:** I chose one event row with attendee rows, so only time changes are O(attendees), over a copy per attendee, where every edit is O(attendees) but reads never join. Past \~100k people I'd invite a group instead: one (event, group) row, with attendee rows created only when someone answers.

**In the interview:** "A big-event edit is one events row unless the time changes. A time change also runs one UPDATE over its attendees in the same transaction: new span, RSVP back to needs_action except the organizer's, time_version bumped. A stale version gets a 409. An RSVP only matches if its time_version is the one the user saw; the edit and the RSVP lock the same row, so an accept for the old time matches zero rows. Non-users answer through a signed link with the same check. Notices go through an outbox row in the edit's transaction; the notifier waits for 60 seconds of quiet, then pages through attendees 1k at a time with a saved cursor, and the notification key drops repeats if it dies mid-way. I chose this over a copy per attendee, where every edit is O of attendees; past 100k people I'd invite a group instead. Here I'd do the math: the 10k-row UPDATE takes 0.1 to 0.2 seconds, 1 to 2 for the 100k all-hands, and about 50M notices a day is about 600 a second."

### Step 4 · DD4 Reminders at scale

![Step 4 · DD4 Reminders at scale](diagrams/step-4.png)

#### DD4 · Every reminder at its minute, with no reminder rows to keep in sync

**Problem:** 50M reminders a day bunch up before :00 and :30, and meetings move, get cancelled or declined after their reminder was planned

**Changed:** no reminder rows: the cron becomes a third loop in the shard worker. Each minute, for each reminder offset in use (< 50), it reads the instances that start at minute + offset (index on lower(during)) joined to attendees whose offsets match, skipping cancelled ones and declined answers

- **Current state for free:** a moved meeting is found at its new minute, a cancelled or declined one isn't; nothing to update
- **One scanner per shard:** the worker holds an advisory lock on the shard, so the standby takes over when it dies; a cursor row holds the last minute fully handed off. Due minute m is scanned at m minus 5 s, so a change committed before the scan is in it, and a later change to a reminder due at m is due within 30 s, so it goes through the outbox (next bullet)
- **Delivery:** key (event_id, original_start, start_at, user_id, offset) drops repeats; start_at is in it because a moved instance keeps its original_start, and its new reminder must not look like a repeat. A change whose reminder is due within 30 s writes an outbox row (kind = reminder) in the edit's transaction, so a crash can't lose it; the notifier sends those rows at once, with no 60 s wait, and the key drops the scanner's copy

**Size:** 50M a day ≈ 580/s; the busiest minute holds \~2% (1M) → \~62k per shard, handed off within 30 s, \~33k/s for that burst

**When things fail:** the scanner dies mid-minute → the standby redoes that minute from the cursor, repeats dropped by the key; it was down 5 minutes → it replays the missed minutes and skips meetings that already started

**Trade-off:** I chose scanning instances by start time over one delayed job per attendee and instance (the Job Scheduler pattern), because there is no reminder state to keep in sync with edits. Delayed jobs are better for absolute times ("remind me at 7:42").

**In the interview:** "I keep no reminder rows: each minute, one scanner per shard asks which instances start at that minute plus each offset in use, so a moved meeting is found at its new minute and a cancelled or declined one isn't. The scanner holds an advisory lock so a standby takes over, and a cursor row records the last minute done. Each reminder is handed off keyed by event, original start, actual start, user and offset; the actual start keeps a moved instance's new reminder from being dropped as a repeat. If the scanner dies mid-minute, the standby redoes that minute and the key drops repeats. I chose this over a delayed job per attendee and instance because there's no reminder state to keep in sync; delayed jobs win for times like 'remind me at 7:42'. Here I'd do the math: 50M a day is about 580 a second, but the busiest minute holds about 1M, 62k per shard; all 1M handed off within 30 seconds is about 33k a second."

**If there's time:** an hourly digest of replies for organizers of events over 50 attendees
