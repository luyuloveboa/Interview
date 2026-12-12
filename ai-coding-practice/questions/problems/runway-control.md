# Runway Control

**Company tags:** `Canva`

> The statement is reconstructed from candidate reports; whether an emergency may interrupt an operation in
> progress, how separation is measured and what "delay" means may differ. Confirm them first.

Planes request to land or take off no earlier than a time. Consecutive operations on a runway must start at
least `separation` apart. Compute when each operation gets the runway.

| Version | Requirement |
|---|---|
| base | One runway; landings have priority; minimum separation; compute the schedule |
| FU1 | Several runways; emergency landings that preempt |
| FU2 | Thread-safe controller for concurrent requests; cancel and delay scheduled operations |

## base

### Thought process
1. Simulate the runway. Sort requests by time; keep two heaps of waiting requests (landings, takeoffs) ordered
   by `(requested time, input order)`.
2. Loop: `t = free time of the runway`; if nothing waits, jump `t` to the next request. Move every request with
   `time <= t` into its heap; serve a landing if any, else a takeoff; `free = t + separation`.
3. Non-preemptive: a takeoff that started at 0 is not interrupted by a landing at 1 (it waits until 5). Landing
   priority only applies among requests already waiting. Takeoffs can starve under a stream of landings; the fix
   is a maximum wait (aging), worth mentioning.

### Complexity
O(n log n).

## FU1: several runways, emergencies

### Thought process
1. One waiting heap ordered by `(type priority, requested time, arrival order)` with EMERGENCY > LAND > TAKEOFF.
2. `t = max(earliest free runway, previous decision time)`; jumping ahead when nothing waits; give it to the
   lowest-numbered runway free at `t`. The `max` with the previous decision matters: a runway idle since 0 must
   not take an operation at a time that already passed (an easy bug to miss).
3. The controller stores requests and recomputes the whole plan. Preemption falls out of the priority: an
   emergency requested at `e` goes before everything that has not started by `e`, pushing those later. Because
   decisions are made in time order and a decision at `t` only sees requests made by `t`, operations starting
   before `e` keep their slots.

### Complexity
`schedule` O(n log n + n x runways).

## FU2: concurrency, cancel, delay

### Thought process
1. Every call passes `now`; the controller keeps `clock = max(now seen)` so out-of-order callers cannot move time
   back. Each call first **commits** planned operations with `start < clock`: they move to history, update
   each runway's free time and can never be cancelled, delayed or preempted. Then it applies the change and
   re-plans only pending operations from `max(runway free, clock)`.
2. An operation planned exactly at `clock` is not committed, so an emergency arriving at that moment can still
   take its slot.
3. `cancel` removes a pending operation (false if unknown, cancelled or started). `delay(id, by)` sets its
   earliest time to its current planned start + `by`, keeping its arrival order; others may move up.
4. One lock (`synchronized` on every public method): commit-then-replan must be atomic, and re-planning a few
   hundred pending flights is cheap. Returned lists are immutable snapshots.
5. Tests: the online FU2 plan (requests made at their own time) equals FU1's batch plan; random
   requests / cancels / delays never change a committed slot; 8 threads hammering the controller keep every
   live id exactly once, separation per runway and no start before its request.

### Complexity
Each call O(p log p + p x runways) for p pending operations; committing is O(committed this call).

## Running it as an AI-assisted round
- Split first: one-runway simulation, priority comparator, runway choice, commit / replan state, tests. Write
  the invariants before prompting: separation per runway, never before the request, each live id once,
  committed slots never move.
- Prompt: "Java 17. Given `record Request(id, type, time)`, write a greedy simulation for k runways with `sep`
  between starts: t = max(min runway free, last decision), jump ahead if nothing waits, serve the best waiting
  request by (EMERGENCY, LAND, TAKEOFF), then time, then arrival order."
- Prompt: "Wrap it in a thread-safe controller: calls take `now`; commit slots with start < clock and never move
  them; cancel / delay only uncommitted ones. Add a random test asserting committed slots never change."
- Check: an idle runway scheduling into the past, preempting a plane already on the runway, `now` going
  backwards with concurrent callers, the lock released between commit and replan.
- Say out loud: non-preemptive once started, landing priority only among waiting planes, takeoff starvation
  and aging, why one lock is enough, recomputing the plan is simpler than patching it.
