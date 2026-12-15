# Calendar Service · system design, step by step

**Company tags:** `Notion`

PDF: [calendar-service.pdf](calendar-service.pdf)

> Part 2 · Design: Postgres sharded by organization, so every query is a local join; times are ranges with GiST indexes, and the organizer is an attendee too, so "everything I see this week" is one indexed lookup on my attendee rows, edge overlaps included and no duplicates, and free/busy is the same join merged with range_agg; a recurring event keeps its RRULE as the truth and materializes one row per instance (per event, not per attendee) 12 months ahead, exceptions being marked instance rows; an edit is one event row plus, only for a time change, one UPDATE over its attendees, with version checks against lost updates and an outbox that fans out notices; reminders are a per-shard scan of instances by start time, so no reminder rows need keeping in sync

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

Below the line: calendar sharing and delegation (a UNION branch over a calendar_access table), rooms, working hours, search, attachments, video links, the device sync protocol

### Non-functional requirements

- **Correct:** a window view returns every instance that overlaps it exactly once; I see my own edits immediately; two edits never silently overwrite each other
- **Fast:** week view p99 < 200 ms; free/busy for 10 people p99 < 300 ms
- **Large events:** an edit to a 10k-attendee event commits in well under a second; everyone sees it on their next read (other organizations within seconds); notices go out within \~2 min of the last edit in a burst
- **Reminders:** sent at the due minute (within \~30 s), at least once, duplicates dropped
- **Scale (assumed):** 30M users in 200k organizations (largest 300k users), 10M daily active. 200M window reads/day (\~2.3k/s, peak \~7k/s); 10M free/busy queries/day (peak \~350/s, \~8 users each); 4M new single events + 0.3M new series a day, 6M edits and 15M RSVPs a day (peak \~900 writes/s); 5 attendees on average, the largest 100k; 50M active series; 50M reminders/day

### API

- POST /calendars/{id}/events {title, start, end, time_zone, location?, description?, rrule?, attendees, reminders?} → {event_id, version}
- PATCH /events/{id} {changes, version, scope: this / following / all, original_start?} → {version} or 409 · DELETE /events/{id}?scope=&original_start=
- PUT /events/{id}/rsvp {response, time_version, original_start?, seen_start?} → 200 or 409 (the time changed, look again)
- GET /users/me/events?from=&to= → instances in the window with my RSVP
- POST /freebusy {users, from, to, min_slot?} → busy intervals per user, and common free slots of at least min_slot

### Entities

All on Postgres; the core DDL is in DD1.

- **user**, **calendar** (owner, primary or not)
- **event**: the organizer's calendar, title, location, description, span (time range), time zone, rrule, busy / free, cancelled, version, time_version
- **attendee**: (event, email) with user_id when it's one of our users, rsvp, the time_version it answers, reminder offsets, a copy of the event's span
- **occurrence**: one row per instance: original start, actual time range, cancelled, modified (an exception), overridden title
- **occurrence_rsvp**: an attendee's answer (by email) for one instance only
- **outbox**: (event_id, version, kind) rows written in the edit's transaction

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create and invite:** the API inserts the event and one attendee row per invitee, then emails each invitee

**Core 2 · view:** SELECT events WHERE start_at >= :from AND start_at < :to AND (calendar is mine OR I'm an attendee)

**Core 3 · RSVP and free/busy:** RSVP updates the attendee row; free/busy loads each user's events and merges them in the app

**Core 4 · recurrence and reminders:** a recurring meeting is written as one row per instance for 2 years; a cron sends reminders for events starting soon

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. The view misses a meeting that started before the window (an 11 pm–1 am call, a 3-day offsite), shows an event twice when it's on my calendar and I'm invited, and the OR across two tables can't use one index; 16 TB doesn't fit one Postgres
2. One row per instance can't express "every Monday, forever", "change all" rewrites hundreds of rows per attendee, and edits to single instances are lost when the series changes
3. A time change to a 10k-person meeting sends 10k emails inside the request and races with RSVPs; the cron misses or repeats reminders when it restarts or an event moves

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Schema, window query and free/busy

![Step 1 · DD1 Schema, window query and free/busy](diagrams/step-1.png)

#### DD1 · Every event in a window exactly once, and free/busy for a group, from indexes

**Problem:** "overlaps the window" needs both ends of an event; a user's events come from two places (calendars they own, invites), and an OR across two tables uses no single index; the answer must have no gaps and no duplicates and stay fast for users with years of history

**Changed:** times are tstzrange columns with GiST indexes; the organizer is always an accepted attendee, so attendee rows (each carrying a copy of the event's span) cover everything a user owns or is invited to, and the window query is one indexed lookup on them; data is sharded by organization so both queries are local joins

```sql
CREATE EXTENSION btree_gist;   -- lets one GiST index hold a bigint and a range
CREATE TABLE users (user_id bigint PRIMARY KEY, org_id bigint NOT NULL,
                    email text NOT NULL UNIQUE, time_zone text NOT NULL);
CREATE TABLE calendars (calendar_id bigint PRIMARY KEY, owner_id bigint NOT NULL REFERENCES users,
                        name text NOT NULL, is_primary boolean NOT NULL DEFAULT false);
CREATE INDEX calendars_owner ON calendars (owner_id);
CREATE TABLE events (
  event_id     bigint PRIMARY KEY,                           -- globally unique, not a per-shard sequence
  calendar_id  bigint NOT NULL REFERENCES calendars,         -- the organizer's calendar
  organizer_id bigint REFERENCES users,                      -- null on a mirror of another org's event (DD3)
  title        text NOT NULL,
  location     text, description text,
  span         tstzrange NOT NULL CHECK (NOT isempty(span)), -- [start, end) in UTC; series: first start to last end
  time_zone    text NOT NULL,                                -- tz database name, used to expand the rule
  rrule        text,                                         -- null = single event (DD2)
  materialized_until timestamptz,                            -- DD2
  busy         boolean NOT NULL DEFAULT true,                -- false = "show as free"
  cancelled    boolean NOT NULL DEFAULT false,
  version      int NOT NULL DEFAULT 1,                       -- +1 on every edit (DD3)
  time_version int NOT NULL DEFAULT 1,                       -- = version of the last time change (DD3)
  origin_event_id bigint, origin_org_id bigint, origin_version int);  -- set on a mirror of another org's event (DD3)
CREATE UNIQUE INDEX events_mirror ON events (origin_event_id, calendar_id) WHERE origin_event_id IS NOT NULL;
CREATE INDEX events_to_extend ON events (materialized_until) WHERE rrule IS NOT NULL;   -- DD2
CREATE TABLE attendees (
  event_id     bigint NOT NULL REFERENCES events ON DELETE CASCADE,
  email        text NOT NULL,
  user_id      bigint REFERENCES users,                      -- null: not in the organizer's org (DD3)
  rsvp         text NOT NULL DEFAULT 'needs_action'
               CHECK (rsvp IN ('needs_action', 'accepted', 'tentative', 'declined')),
  time_version int NOT NULL DEFAULT 1,                       -- the event time this answer is for (DD3)
  reminder_minutes int[],                                    -- null = {10}
  span         tstzrange NOT NULL,                           -- copy of events.span
  PRIMARY KEY (event_id, email));
CREATE UNIQUE INDEX attendees_event_user ON attendees (event_id, user_id);
CREATE INDEX attendees_user_span ON attendees USING gist (user_id, span) WHERE user_id IS NOT NULL;
CREATE TABLE occurrences (       -- one row for a single event; one per instance of a series (DD2)
  event_id       bigint NOT NULL REFERENCES events ON DELETE CASCADE,
  original_start timestamptz NOT NULL,                       -- the instance's start per the rule
  during         tstzrange NOT NULL,                         -- its actual time
  cancelled      boolean NOT NULL DEFAULT false,
  modified       boolean NOT NULL DEFAULT false,             -- an exception (DD2)
  title          text,                                       -- override; null = the event's
  PRIMARY KEY (event_id, original_start));
CREATE INDEX occurrences_event_during ON occurrences USING gist (event_id, during);
CREATE INDEX occurrences_start ON occurrences (lower(during)) WHERE NOT cancelled;   -- DD4
CREATE TABLE occurrence_rsvp (   -- "decline only this one" (DD2)
  event_id bigint, original_start timestamptz, email text, rsvp text NOT NULL,  -- by email, like attendees
  PRIMARY KEY (event_id, original_start, email),
  FOREIGN KEY (event_id, original_start) REFERENCES occurrences ON DELETE CASCADE,
  FOREIGN KEY (event_id, email) REFERENCES attendees ON DELETE CASCADE);
CREATE TABLE outbox (            -- written in the edit's transaction (DD3)
  event_id bigint NOT NULL, version int NOT NULL, kind text NOT NULL,
  removed_emails text[],                                     -- attendees this edit took off
  cursor_email text, done_at timestamptz,                    -- email fan-out progress
  mirrors_done_at timestamptz,                               -- all other-org mirrors updated
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (event_id, version));
```

Window query (:u = me as bigint, :w = tstzrange(:from, :to), computed from my local day boundaries):

```sql
SELECT e.event_id, o.original_start, o.during, coalesce(o.title, e.title) AS title,
       coalesce(r.rsvp, a.rsvp) AS my_rsvp
FROM attendees a                            -- one row per (event, me): my events and my invites
JOIN events e      ON e.event_id = a.event_id AND NOT e.cancelled
JOIN occurrences o ON o.event_id = a.event_id AND o.during && :w AND NOT o.cancelled
LEFT JOIN occurrence_rsvp r ON r.event_id = o.event_id AND r.original_start = o.original_start
                           AND r.email = a.email
WHERE a.user_id = :u AND a.span && :w
ORDER BY lower(o.during);
```

Free/busy (:users = bigint[]; range_agg and multiranges need Postgres 14+), the same join for several users:

```sql
WITH busy AS (
  SELECT u.user_id, o.during * :w AS during                  -- clipped to the window
  FROM unnest(:users) AS u(user_id)
  JOIN attendees a   ON a.user_id = u.user_id AND a.span && :w
  JOIN events e      ON e.event_id = a.event_id AND e.busy AND NOT e.cancelled
  JOIN occurrences o ON o.event_id = a.event_id AND o.during && :w AND NOT o.cancelled
  LEFT JOIN occurrence_rsvp r ON r.event_id = o.event_id AND r.original_start = o.original_start
                             AND r.email = a.email
  WHERE coalesce(r.rsvp, a.rsvp) <> 'declined')             -- unanswered counts as busy
SELECT u.user_id, coalesce(range_agg(b.during), '{}') AS busy  -- merged intervals per user
FROM unnest(:users) AS u(user_id) LEFT JOIN busy b ON b.user_id = u.user_id
GROUP BY u.user_id;
-- common free slots: replace the final SELECT with
-- SELECT s FROM unnest(tstzmultirange(:w) - (SELECT coalesce(range_agg(during), '{}') FROM busy)) s
-- WHERE upper(s) - lower(s) >= :min_slot;
```

- **Edges:** `span && :w` means start < window end and end > window start. Ranges are half-open, so a meeting ending at 9:00 is not in a window starting at 9:00, while the 11 pm–1 am call shows on both days and a 3-day offsite shows in every day it covers
- **No duplicates:** (event_id, user_id) is unique, so my own event that I'm also invited to, or an invite at two of my addresses, is one row; an instance is unique by (event_id, original_start)
- **Why GiST:** a btree on (user_id, start_at) can only bound start_at < :to, so it scans the user's whole history unless events have a maximum length (multi-week events and endless series break that). GiST on (user_id, span) prunes on the id and both ends of the range in one scan; btree_gist lets the bigint sit in it. Bind ids as bigint: btree_gist has no int4 = int8 operator, so an int literal silently drops user_id from the index condition (300 ms instead of 0.6 ms in a test)
- **Why copy span onto attendees:** without it the lookup does \~2k event fetches per view (every event I was invited to in 3 years) and filters by time. The cost: a time change rewrites every attendee row (DD3), which it already does to reset RSVPs
- **Shard by organization:** a directory maps org → shard; users, calendars, events, attendees and instances of an org live together, so both queries are local joins. Free/busy for users of other orgs runs the same SQL on their shards in parallel and merges the multiranges; an invite to another org is mirrored there (DD3)
- **Reads on the primary:** \~440 window reads/s per shard at \~1 ms each is cheap, and I see my own edit at once; the two replicas are for failover, and a commit waits for either one (synchronous_standby_names = ANY 1), so one replica down never stalls writes

**Size:** per year: events 4.3M/day × 1 KB ≈ 4.3 GB/day; attendees 21.5M rows/day × \~250 B ≈ 5.4 GB/day; instances \~30M rows/day (DD2) × \~175 B ≈ 5.3 GB/day; ≈ 15 GB/day (row sizes include indexes) ≈ 5.5 TB/year, 3 years online ≈ 16 TB → 16 shards × \~1 TB (older years go to an archive). Peak per shard: 7k ÷ 16 ≈ 440 window reads/s, 350 × 8 ÷ 16 ≈ 175 per-user free/busy lookups/s, \~56 writes/s. The largest org (300k users, 1% of users) is \~160 GB, so it fits on a shard

**When things fail:** a shard primary dies → the synchronous replica that has the commit is promoted in \~30 s, so no committed edit is lost, and only that shard's orgs see errors meanwhile; one shard is slow during a cross-org free/busy → after 300 ms that user is returned as "unknown" instead of failing the whole query; an org outgrows its shard → copy it to a new shard by logical replication (ids are global, so nothing collides), pause its writes for seconds, flip the directory

**Trade-off:** I chose one event row plus attendee rows, sharded by organization, over a copy per attendee sharded by user, because every query stays a local join and most edits are one row (only a time change touches every attendee). Per-user copies are better for a consumer product where invites cross users at random; I'd switch if cross-org invites dominated.

**In the interview:** "Times are tstzrange columns and the organizer is always an accepted attendee, so everything I own or am invited to is in my attendee rows, each with a copy of the event's span. My window is one GiST lookup on user and span, joined to instances by overlap. Ranges are half-open, so the 11 pm call shows on both days, and the unique event and user pair means no duplicates. Free/busy is the same join for several users, merged with range_agg. Data is sharded by organization, so both are local joins; a slow shard in a cross-org free/busy returns that user as unknown after 300 ms. I chose this over a copy per attendee sharded by user because most edits stay one row; I'd switch if cross-org invites dominated. Here I'd do the math: about 15 GB a day is 16 TB for 3 years, so 16 shards of 1 TB; peak 7k reads a second is about 440 per shard at 1 ms, easy on the primary."

### Step 2 · DD2 Recurring events with exceptions

![Step 2 · DD2 Recurring events with exceptions](diagrams/step-2.png)

#### DD2 · RRULE as the truth, instances materialized per event

**Problem:** "weekly on Monday at 9:00, forever" can't be rows; but expanding rules at read time would push every view and free/busy query out of SQL, and storing instances per attendee would multiply every series edit by the attendee count

**Changed:** events.rrule (the standard RRULE, e.g. FREQ=WEEKLY;BYDAY=MO;UNTIL=…) is the truth; the occurrences table holds one row per instance for 12 months ahead, per event and not per attendee; exceptions are instance rows marked modified

- **Time zones:** the rule is expanded in the event's time_zone, so "9:00 every Monday" stays 9:00 local across daylight saving and the UTC instant moves by an hour in March and November. Expanding in UTC would move the meeting
- **Span:** a series' span is [first start, last end), or [first start, infinity) without UNTIL or COUNT; the DD1 queries use it only to pick candidate events, and the occurrences join keeps the instances inside the window, so the queries don't change
- **Exceptions:** move one instance → its row gets a new during and modified = true, original_start stays (it is the instance's identity, the RECURRENCE-ID), and every attendee but the organizer gets a needs_action occurrence_rsvp row for it (one INSERT … SELECT from attendees, upserting, O(attendees) like any time change; keyed by email, so attendees from other orgs, whose user_id is null here, are covered and their answers can come back), since both the series answer and any earlier per-instance answer were for the old time; cancel one → cancelled = true; a new title → the override column. A move outside the span widens the span in the same transaction, on the event and its attendee copies (one UPDATE, RSVPs kept). "Decline only this one" is an occurrence_rsvp row; the series answer covers the rest
- **Rule edit ("all"):** one transaction: bump version, then upsert the generated instances, `INSERT … ON CONFLICT (event_id, original_start) DO UPDATE SET during = excluded.during WHERE NOT occurrences.modified`, then delete instances whose original_start the new rule no longer produces. Exceptions on surviving instances stay, and so do their per-instance RSVPs unless the instance's time changed; the foreign key removes those of deleted instances, and the UI warns that those exceptions will be lost; a start-time change gives every instance a new original_start, so all exceptions are dropped (the UI warns)
- **"This and following":** set UNTIL on the old series just before the chosen instance, create a new series from it with the attendees copied, in one transaction on the shard; exceptions after the split are dropped (the UI warns)
- **Horizon:** the materializer picks series with materialized_until < now + 11 months (partial index on materialized_until WHERE rrule IS NOT NULL) and extends them to now + 13 months, one series per transaction with the same upsert, so a rerun is harmless; it locks the events row first (SELECT … FOR UPDATE, which a rule edit's UPDATE also takes), so it can't write instances of a rule that changed under it. A view past the horizon (someone opens 2029) expands the rule in the API for the part after materialized_until and applies any modified rows; free/busy covers the horizon only

**Size:** 50M active series × \~60 instances a year (mostly weekly, some daily) ≈ 3B rows for the 12-month horizon × \~175 B ≈ 525 GB, \~33 GB per shard; per attendee it would be × 5 = 15B rows. New series: 0.3M/day × \~60 = 18M rows/day, plus the rolling extension 50M × 60 ÷ 365 ≈ 8M/day, plus 4M singles ≈ 30M instance rows/day (\~350/s). A rule edit on a daily series rewrites ≤ \~400 instance rows plus, if the time changes, one row per attendee (DD3), instead of \~400 per attendee

**When things fail:** the materializer crashes → each series is its own transaction and the upsert is idempotent, so it resumes; it falls behind → there are still 11 months materialized; a time zone's DST rules change in the tz database → re-materialize series WHERE time_zone = that zone with the same job

**Trade-off:** I chose materializing instances per event for 12 months over expanding rules at read time, because window, free/busy and reminder queries stay plain indexed SQL and a rule edit costs hundreds of rows, not hundreds per attendee. Read-time expansion is better when series are edited far more than read, or queries look years ahead.

**In the interview:** "The RRULE stays the truth, and I materialize one row per instance, per event and not per attendee, 12 months ahead. I expand in the event's time zone, so 9:00 every Monday stays 9:00 local across daylight saving. An exception is that instance's row flagged modified; original_start stays as its identity. A rule edit is one transaction that upserts instances, never overwriting modified rows, then deletes ones the new rule no longer produces; a start-time change drops exceptions and the UI warns. The materializer extends each series in its own transaction with the same upsert, so a crash just resumes, and if it falls behind there are still 11 months. I chose this over read-time expansion because window, free/busy and reminder queries stay plain indexed SQL; read-time wins if series are edited far more than read. Here I'd do the math: 50M series times about 60 instances is 3B rows, about 525 GB, 33 GB per shard; per attendee it would be 15B rows."

### Step 3 · DD3 Editing an event with thousands of attendees

![Step 3 · DD3 Editing an event with thousands of attendees](diagrams/step-3.png)

#### DD3 · Big edits commit fast, RSVPs never answer the wrong time, notices go out once

**Problem:** a 10k-person meeting is edited while people RSVP; the edit must not block on 10k emails, two editors must not overwrite each other, and an "accept" sent for the old time must not count for the new one

**Changed:** version checks on the event; RSVPs tied to the time they answer; notices leave through an outbox and a notifier that pages through attendees; other orgs get a versioned mirror

- **What an edit touches:** title, location, description → one events row, and all 10k attendees see it on their next read since nothing is copied. A time change → events, its instances, and one UPDATE over its attendees in the same transaction: new span, rsvp = needs_action (except the organizer) and time_version = the new version; \~0.1–0.2 s for 10k rows, 1–2 s for the 100k all-hands
- **Lost updates:** `UPDATE events SET …, version = version + 1 WHERE event_id = :id AND version = :seen`; 0 rows → 409, the client reloads and reapplies. Two organizers or a delegate can't overwrite each other
- **RSVP race:** `UPDATE attendees SET rsvp = :r WHERE event_id = :id AND user_id = :me AND time_version = :seen`. The edit and the RSVP write the same row, so the row lock orders them, and under READ COMMITTED the second re-checks its WHERE on the newest row: an accept for the old time matches 0 rows → 409, and the app shows the new time. A per-instance answer is an upsert, `INSERT … SELECT … FROM occurrences WHERE lower(during) = :seen_start FOR SHARE ON CONFLICT … DO UPDATE`, so it is ordered with a move of that instance the same way: it lands first and the move resets it to needs_action, or it matches 0 rows → 409. No counters live on the event row (10k replies would make it hot); the organizer's summary is `SELECT rsvp, count(*) FROM attendees WHERE event_id = :id GROUP BY rsvp`, a few ms, cached for 10 s
- **Notices:** the edit inserts an outbox row (event_id, version, kind) in its transaction. The notifier waits until the event has had no newer row for 60 s, at most 5 min (organizers edit in bursts → one notice), then pages through attendees by primary key, 1k at a time, saving its cursor, and hands each to the notification system with key (event_id, version, email), which drops repeats. A newer version mid-way → it restarts with that one. Removed attendees are listed in the outbox row, since their rows are gone, and skipped versions' lists are merged in, so no removal goes unannounced. Replies to the organizer are an hourly digest for events over 50 attendees
- **Other organizations:** each attendee who is our user in another org gets a mirror on their own shard (the event with origin_event_id and origin_version, its instances, their attendee row), so their queries stay local. The notifier sends mirror updates at once, without the 60 s wait and cancels included, and sets mirrors_done_at when all are applied; the importer applies only a newer origin_version and resets the RSVP only when time_version changed. Their RSVP comes back through their shard's outbox (each RSVP bumps the mirror's own version, so it gets its own row) and is applied with the same time_version check. Non-users get an iCalendar email with SEQUENCE = time_version; replies come back by email with the same check

**Size:** notices: 21.5M invites + 6M edits × 5 attendees ≈ 50M a day (\~600/s, peak \~2k/s); a 100k-person update is 100 pages, out in under a minute at the notification system's rate. Events with ≥ 1k attendees are \~0.1% of events (\~4k/day, \~250 per shard); even if each gets a time change, that is \~10 an hour per shard, each one UPDATE of ≤ 100k attendee rows, under 2 s

**When things fail:** the notifier dies mid fan-out → the outbox row is still unsent and the cursor saved, so at most one page is resent and dropped by its key; a mirror shard is down → mirrors_done_at stays null, so the notifier keeps retrying that shard while the email fan-out finishes on its own, and the version check makes a late or repeated update harmless; the 1–2 s attendee UPDATE of the 100k event → RSVPs to that event wait on row locks for that long, nobody else notices

**Trade-off:** I chose one event row with attendee rows, so only time changes are O(attendees), over a copy per attendee, where every edit is O(attendees) but reads never join. For events past \~100k people I'd invite a group instead: one (event, group) row, a UNION branch over my groups, and attendee rows created only when someone answers.

**In the interview:** "A big-event edit is one events row unless the time changes. A time change also runs one UPDATE over its attendees in the same transaction: new span, RSVP back to needs_action, time_version bumped. A stale version gets a 409, so no lost updates. An RSVP only matches if its time_version is the one the user saw; the edit and the RSVP lock the same row, so an accept for the old time matches zero rows. Notices go through an outbox row in the edit's transaction; the notifier waits for 60 seconds of quiet, then pages through attendees 1k at a time with a saved cursor, and the notification key drops repeats if it dies mid-way. I chose this over a copy per attendee, where every edit is O of attendees; past 100k people I'd invite a group instead. Here I'd do the math: the 10k-row UPDATE takes 0.1 to 0.2 seconds, 1 to 2 for the 100k all-hands, and about 50M notices a day is about 600 a second."

### Step 4 · DD4 Reminders at scale

![Step 4 · DD4 Reminders at scale](diagrams/step-4.png)

#### DD4 · Every reminder at its minute, with no reminder rows to keep in sync

**Problem:** 50M reminders a day bunch up before :00 and :30; meetings move, get cancelled or declined after their reminder was planned, and a stored reminder job would have to follow every one of those changes

**Changed:** no reminder rows: each minute, a scanner per shard asks which instances start at minute + offset, for each offset in use, and reads current state

```sql
-- once per offset in use on the shard (a small table the API adds to, < 50 rows); :due = minute + offset
SELECT a.user_id, o.event_id, o.original_start, lower(o.during) AS start_at
FROM occurrences o
JOIN events e    ON e.event_id = o.event_id AND NOT e.cancelled
JOIN attendees a ON a.event_id = o.event_id AND a.user_id IS NOT NULL
LEFT JOIN occurrence_rsvp r ON r.event_id = o.event_id AND r.original_start = o.original_start
                           AND r.email = a.email
WHERE NOT o.cancelled AND lower(o.during) >= :due AND lower(o.during) < :due + interval '1 minute'
  AND :offset = ANY (coalesce(a.reminder_minutes, '{10}'))
  AND coalesce(r.rsvp, a.rsvp) <> 'declined';
```

- **Current state for free:** a moved meeting is found at its new minute, a cancelled or declined one isn't found; nothing to delete or update
- **One scanner per shard:** it holds pg_try_advisory_lock on the shard, so a standby takes over when its session dies; a cursor row holds the last minute done, advanced after all of that minute's reminders are handed off. Start times are whole minutes, so it runs at m − 5 s
- **Delivery:** each reminder goes to the notification system with key (event_id, original_start, start_at, user_id, offset), which drops repeats; start_at is in the key because a moved instance keeps its original_start, and its reminder at the new time must not be dropped as a repeat of the old one. One that would arrive after the meeting started is dropped
- **Late changes:** an edit, new event, accept or reminder change whose reminder is already due or due within 30 s sends it at once if the meeting hasn't started. The scanner reads minute m no earlier than m − 5 s, so anything committed earlier is caught by the scan, whatever the cursor says, and no reminder goes out more than 30 s early; when both send, the key drops the second

**Size:** 50M a day ≈ 580/s; the busiest minute holds \~2% (1M) → \~62k per shard, returned by the per-offset index range scans in about a second, and handed off within 30 s to meet the target, \~33k/s into the notification system for that burst. Each shard runs < 50 small queries a minute

**When things fail:** the scanner dies mid-minute → the standby takes the lock and redoes that minute from the cursor, repeats dropped by the key; it was down for 5 minutes → it replays the missed minutes in order and skips meetings that already started; a shard fails over → the scanner reconnects to the new primary and continues from the cursor, which is replicated with the data

**Trade-off:** I chose scanning instances by start time over one delayed job per attendee and instance (the Job Scheduler pattern), because there is no reminder state to keep in sync with edits and the index already exists. Delayed jobs are better when reminder times are arbitrary absolute times ("remind me at 7:42") rather than offsets from a start.

**In the interview:** "I keep no reminder rows: each minute, one scanner per shard asks which instances start at that minute plus each offset in use, so a moved meeting is found at its new minute and a cancelled or declined one isn't. The scanner holds an advisory lock so a standby takes over, and a cursor row records the last minute done. Each reminder is handed off keyed by event, original start, actual start, user and offset; the actual start keeps a moved instance's new reminder from being dropped as a repeat. If the scanner dies mid-minute, the standby redoes that minute and the key drops repeats. I chose this over a delayed job per attendee and instance because there's no reminder state to keep in sync; delayed jobs win for times like 'remind me at 7:42'. Here I'd do the math: 50M a day is about 580 a second, but the busiest minute holds about 1M, 62k per shard; all 1M handed off within 30 seconds is about 33k a second."
