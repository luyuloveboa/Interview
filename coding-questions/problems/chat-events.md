# Chat Message Events Aggregation

**Company tags:** `OpenAI`

A variant of LeetCode 362 Design Hit Counter. Each event has a `userId`, a `chatId` and an integer timestamp in
seconds; a query asks about one user's events in the window `[timestamp - m + 1, timestamp]` (inclusive). The system
runs for a long time, so memory must stay bounded: history that can never affect a future query must be dropped.
Queries are never earlier than the user's latest processed event.

| Version | Query | Event order |
|---|---|---|
| base | `getChatCount(user, t)`: number of events in the window | each user's timestamps strictly increase |
| FU1 | `getActiveChatCount(user, t)`: distinct chats whose **latest** event in the window is `INTERACT` (`END_CHAT` makes a chat inactive) | same as base |
| FU2 | same as FU1 | out of order; an event earlier than `maxSeen - m + 1` (per user) is ignored |

## base: count events in the window

### Thought process
1. **Naive:** keep every event in a list and scan it per query — O(total events) time and unbounded memory.
2. **Ordered storage:** per user a `TreeMap<Integer timestamp, String chatId>` (`events`). A user's timestamps are
   unique, so the timestamp itself is the key. A query is a range count:
   `e.subMap(t - m + 1, true, t, true).size()`.
3. **Where to evict — key observation:** evict in `processEvent`, by **event time**. Every later query is at or after
   this event, so every future window starts at ≥ `timestamp - m + 1`; anything older can never be counted again:
   `e.headMap(timestamp - m + 1).clear()`.
4. **Why not evict at query time?** The constraint only says queries are not earlier than the latest *event*; queries
   themselves need not increase (querying 15 then 14 is legal). Evicting by query time would delete events that a
   later, earlier-timed query still needs.
5. Edge cases: unknown user → 0; `m = 1` window is just `[t, t]`; window bounds are inclusive on both ends.

### Example
`m = 5`, user `u-1` (test `ex`):

| Call | Eviction (`headMap(t-m+1).clear()`) | `events[u-1]` after | Result |
|---|---|---|---|
| `processEvent(c-101, 10)` | `< 6`: none | `{10}` | |
| `processEvent(c-102, 11)` | `< 7`: none | `{10, 11}` | |
| `processEvent(c-101, 14)` | `< 10`: none | `{10, 11, 14}` | |
| `getChatCount(14)` | | window `[10,14]` | **3** |
| `getChatCount(15)` | | window `[11,15]` | **2** |
| `getChatCount(u-2, 15)` | | no map | **0** |
| `processEvent(c-103, 16)` | `< 12`: drops 10, 11 | `{14, 16}` | |
| `getChatCount(16)` | | `[12,16]` | **2** |
| `processEvent(c-104, 19)` | `< 15`: drops 14 | `{16, 19}` | |
| `getChatCount(19)` | | `[15,19]` | **2** |

Why event-time eviction matters (test `edge`, m = 3): event `a@1`; `getChatCount(a, 4)` = 0 (window `[2,4]`);
then `getChatCount(a, 1)` = 1. Had the query at 4 deleted `a@1`, the later query at 1 would wrongly return 0.

### Complexity
W = events kept per user ≤ m (unique, increasing timestamps all in `(t - m, t]`); U = number of users.
- Time: `processEvent` O(log W) amortized (each event is inserted and evicted once). `getChatCount` O(log W + W):
  `TreeMap.subMap(...).size()` iterates the sub-range in Java, so it is linear in the answer (≤ m).
- Space: O(U · m).

## FU1: count active chats (`INTERACT` vs `END_CHAT`)

### Thought process
1. A chat is active iff its latest event is `INTERACT` and that event lies in the window. Since events arrive in order
   and queries are ≥ the latest event, a chat's latest event *overall* is also its latest event ≤ query time.
2. **Idea:** keep **one entry per chat**: the time of its latest event, and only if that event is `INTERACT`. Then
   "active chats" = "entries in the window".
3. **One structure:** `latest: Map<userId, LinkedHashMap<chatId, timestamp>>`. Removing a chat and putting it back
   moves it to the end, and events arrive in time order, so each user's map is always **sorted by time, oldest
   first**. In `processEvent`:
   - `chats.remove(chatId)`: its previous event no longer decides.
   - If `INTERACT`: `chats.put(chatId, timestamp)` (goes to the end). `END_CHAT`: just leave it out.
   - Evict from the front while the oldest timestamp is `< timestamp - m + 1` (an iterator over `values()`), so
     expired chats are forgotten entirely (memory bounded by the window, not by the number of chats ever seen).
   - `getActiveChatCount` counts the values in `[timestamp - m + 1, timestamp]`.
   A `TreeMap<timestamp, chatId>` plus a `chatId -> timestamp` index also works, but that is two structures to keep
   in sync; the `LinkedHashMap` is both at once.
4. Edge cases: same chat twice → counted once; `END_CHAT` without a prior `INTERACT` → no-op; a chat re-opened after
   `END_CHAT` counts again; chat ids are per user.

### Example
`m = 5`, test `ex`:

| Call | `latest[u-1]` after (oldest first) | Result |
|---|---|---|
| `(c-101, 10, INTERACT)` | `{c-101:10}` | |
| `getActiveChatCount(10)` | | **1** |
| `(c-102, 11, INTERACT)` | `{c-101:10, c-102:11}` | |
| `getActiveChatCount(11)` | | **2** |
| `(c-101, 12, END_CHAT)` | c-101 removed → `{c-102:11}` | |
| `getActiveChatCount(12)` | | **1** |
| `(c-103, 14, INTERACT)` | `{c-102:11, c-103:14}` | |
| `getActiveChatCount(14)` / `(15)` | windows `[10,14]` / `[11,15]` | **2** / **2** |

### Complexity
W = entries per user ≤ min(m, number of chats) (one entry per chat, all in the last m seconds).
- Time: `processEvent` O(1) amortized (hash remove + put; each eviction is paid for by its insert);
  `getActiveChatCount` O(W) (scan the user's entries).
- Space: O(U · W) ⊆ O(U · m): ≤ W entries per user.

## FU2: out-of-order events with bounded lateness

### Thought process
1. **What breaks:** a late event may be *older* than a chat's newest event, so it must not replace it — "one entry per
   chat" is no longer valid. Also, a query's window may end before `maxSeen` (a query is only ≥ the latest *accepted*
   event, which may itself be a late one), so events newer than the window must not count either.
2. **Store all accepted events** in event-time order: `TreeMap<Integer, String[]{chatId, eventType}>` per user.
   `maxSeen` (the newest accepted event) needs no field of its own: it is `e.lastKey()`, since eviction never removes
   the newest entry.
3. **Reject too-late events:** `!e.isEmpty() && timestamp < e.lastKey() - m + 1` → return. Otherwise insert.
4. **Eviction bound:** every later accepted event is ≥ `maxSeen - m + 1`, and a query is ≥ some accepted event, so no
   future window starts before `maxSeen - 2m + 2`: `e.headMap(e.lastKey() - 2*m + 2).clear()`. Per user ≤ ~2m events kept.
5. **Query:** walk `subMap(t - m + 1, t).descendingMap()` newest → oldest with a `HashSet seen`; the first time a chat
   appears is its latest event in the window, and it counts iff that event is `INTERACT`.
6. Interpretation choice: "queries are not earlier than the most recently processed event" is read as "not earlier
   than the most recent **accepted** event". Timestamps are assumed unique per user (a duplicate would overwrite).

### Example
`m = 5`, test `edge` (one user):

| Call | Accepted? (`>= maxSeen-4`) | `maxSeen` = `lastKey()` | Stored events after |
|---|---|---|---|
| `(a, 20, I)` | yes (nothing stored yet) | 20 | `{20:aI}` |
| `(b, 15, I)` | 15 < 16 → **ignored** | 20 | `{20:aI}` |
| `(b, 16, I)` | yes (boundary) | 20 | `{16:bI, 20:aI}` |
| `(a, 18, END)` | yes | 20 | `{16:bI, 18:aE, 20:aI}` |
| `(b, 19, END)` | yes | 20 | `{16:bI, 18:aE, 19:bE, 20:aI}` |
| `(c, 1, I)` | ignored | 20 | unchanged |
| `(d, 17, I)` | yes | 20 | `{16:bI, 17:dI, 18:aE, 19:bE, 20:aI}` |

Queries, scanning newest-first:
- After `(b,16)`: `get(20)`, `[16,20]`: 20 aI ✓, 16 bI ✓ → **2**.
- After `(a,18,END)`: 20 aI ✓ (a's latest), 18 aE skipped (a seen), 16 bI ✓ → **2** — the older END doesn't close a.
- After `(b,19,END)`: 20 aI ✓, 19 bE ✗ (b decided), rest seen → **1**. Still **1** after the ignored `c@1`.
- After `(d,17)`: `get(18)`, `[14,18]`: 18 aE ✗, 17 dI ✓, 16 bI ✓ → **2** (a's INTERACT at 20 is outside the window).
- `get(24)`, `[20,24]`: 20 aI ✓ → **1**.

### Complexity
W = events kept per user ≤ 2m − 1.
- Time: `processEvent` O(log W) amortized; `getActiveChatCount` O(log W + W) (descending scan + HashSet).
- Space: O(U · m) for stored events, plus O(W) temporary `seen` set per query.

## Talking points
- Evict by **event time**, not query time — query times are not guaranteed to be monotonic. If the interviewer says
  queries are also increasing per user, base can evict at query time (the original Hit Counter approach).
- Java's `subMap(...).size()` is O(range), not O(log n). For base, an `ArrayDeque`/array of increasing timestamps with
  binary search gives O(log m) counts; with m small (seconds) the TreeMap is fine.
- FU1's "one entry per chat, delete on supersede" trick relies on in-order arrival; FU2 shows exactly why it fails
  with late events, and why the retention bound doubles to ~2m.
- Clarify: duplicate timestamps per user, whether a too-late event should be rejected loudly, and whether chat ids
  are global or per user (code: per user).
