# Log Attack Detection

**Company tags:** `Fireworks AI`

> The statement is reconstructed from candidate reports. Confirm first: the line format (here
> `<epochSeconds> <ip> <path> <status>`), whether every 401 counts as a failed login or only `/login`
> (every 401 here), the window boundary (last W seconds = `(t - W, t]` here) and "more than N" vs "at least N".

Parse access log lines and report the IPs that had more than N failed logins (status 401) within any
sliding window of W seconds.

| Version | Requirement |
|---|---|
| base | Parse lines, flag IPs with more than N 401s in a W-second window |
| FU1 | Several detectors: brute force, path scanning (more than N distinct 404 paths), request bursts; malformed lines skipped and counted |
| FU2 | Streaming input, out of order by up to L seconds; report the first detection time per (rule, IP) |

## base

### Thought process
1. Parse each line into `Event(time, ip, path, status)`. Sort by time (stable) since a log file is not
   guaranteed sorted.
2. Per IP a deque of the times of its 401s. On a new 401 at t: pop from the front while `front <= t - W`,
   push t, flag the IP if the size is > N. Each event is pushed and popped once.
3. Return the flagged IPs sorted. Edge cases: exactly N (not flagged), an event exactly W old (gone),
   many events in the same second.

### Complexity
O(n log n) for the sort, then O(n) amortized; memory O(n) worst case: a deque is only trimmed when its
own IP sends another 401, so an idle IP keeps its last few times (FU2 discusses the sweep).

## FU1: multiple rules, robust parsing

### Thought process
1. All three detectors have the same shape: per IP, among matching events in the last W seconds, count
   events or distinct keys and compare to N. So one `WindowRule(name, filter, distinctKey, N, W)` with
   factories: brute force (401, count), path scan (404, distinct path), burst (all, count). No class
   hierarchy needed; a new rule is one factory line.
2. Distinct counting: per IP, the deque plus `Map<key, occurrences in window>`; when an event expires,
   decrement its key and delete at 0. The distinct count is the map size. (A plain set is the classic
   bug: an expiring copy would remove a path that is still in the window.)
3. Parser never throws: returns `Optional.empty()` and counts the reason (field count, timestamp, ip,
   path, status). Accepts any whitespace, CRLF, an optional HTTP method, epoch or ISO-8601 time; skips blank
   and `#` lines without counting them as malformed.
4. `Analyzer` sorts the parsed events and feeds every rule; resets rule state per call.

### Complexity
O(n log n + n * R) for R rules; memory O(events in window) per rule.

## FU2: streaming with lateness

### Thought process
1. Rules need time order. Hold events in a min-heap by (time, arrival seq) and release them once
   `time <= watermark = maxSeen - L`. Inside the bound, the rules see exactly the sorted order.
2. An event older than the current watermark is too late: processing it would break the order the
   rules rely on, so drop and count it (`droppedLate`). Alternative: a side output or recomputation.
3. First detection: `putIfAbsent((rule, ip), time of the triggering event)` when the rule fires.
   Because release order equals sorted order, this equals the batch answer.
4. `finish()` at end of stream drains the heap. Detection latency is about L seconds; that is the
   trade-off for correctness under disorder.
5. Not thread-safe: one consumer thread per analyzer (or a lock around `accept`); the rules need a single
   ordered stream anyway, so partition by IP across analyzers to scale out.
6. Long-running: per-IP state for idle IPs never shrinks; sweep IPs whose newest event is older than
   `watermark - W` periodically.

### Complexity
O(log B) per event for the buffer (B = events within L seconds), plus O(R) amortized rule work; memory
O(B + events in window per rule).

## Running it as an AI-assisted round

- Split before prompting: (1) parser + Event, (2) one sliding-window rule, (3) the rule set and report,
  (4) the watermark buffer. Fix the format, window boundary and threshold semantics yourself first.
- Prompt 1: "Java 17. Write LogParser.parse(String) -> Optional<Event> for '<epoch|ISO-8601> <ip> [METHOD]
  <path> <status>'. Never throw; count rejects by reason. Give me 10 malformed lines as tests."
- Prompt 2: "Write WindowRule(name, Predicate<Event>, Function<Event,String> distinctKey or null, threshold, windowSec)
  with per-IP deque; window is (t-W, t]; distinct keys use a count map, not a set. Add a brute-force
  checker that recounts the window for each event, and a randomized test."
- Prompt 3: "StreamingAnalyzer: heap by (time, seq), watermark = maxSeen - L, drop older events, finish() drains."
- Check: off-by-one at the window edge, set-vs-count-map for distinct paths, events at the same second,
  the late-drop condition (strictly older than the watermark), state reset between runs.
- Decide and say out loud: drop vs reprocess late events, detection latency vs lateness, memory cleanup
  for idle IPs, and that one generic rule beats three detector classes.
