# Robot Grid

**Company tags:** `Shopify`

> The statement is reconstructed from candidate reports; the command syntax, coordinate system and what a
> blocked move does may differ. Confirm them first.

A robot on a `width x height` grid with obstacles. x grows east, y grows north, `(0,0)` is the south-west
corner. Commands: `F` (one step forward), `L` / `R` (turn 90 degrees), each with an optional count
(`F3`, `R2`); whitespace is ignored.

| Version | Requirement |
|---|---|
| base | `run(start, heading, program)`: final position, heading, and the list of blocked moves (wall or obstacle). A blocked step leaves the robot in place and skips the rest of that command; later commands still run |
| FU1 | Several robots that must never share a cell: programs run in turns, one unit (step or turn) per robot per turn; a robot whose next cell is taken waits. Parse errors with positions, reported per robot |
| FU2 | `pathTo(robot, target)`: the shortest command string that reaches the target, avoiding obstacles and the other robots |

## base

### Thought process
1. `Dir` enum in clockwise order with `dx, dy`; `left()` / `right()` are `ordinal -/+ 1 mod 4`, so there is
   no switch on headings anywhere.
2. Parse the whole program before moving: a typo at the end should not leave the robot half-way. Counts are
   saturated while reading digits, so `F99999999999` is a clean error, not an overflow. `F0` is an error.
3. Execute: turns apply `count % 4` times; a step checks bounds, then obstacles (a `Set<Pos>` of records). On
   a block, record `(command index, where the robot stood, wall|obstacle)` and break out of that command.

### Complexity
O(program length + total steps) time; the obstacle set is O(obstacles) memory.

## FU1: several robots, turns, parse errors

### Thought process
1. Each program becomes a queue of commands with a "units left" counter (`F3` = three `F` units, counted
   down lazily so `F1000000` costs nothing up front). A turn walks the robots in the order they were added and lets each do one unit. Moving robots one by one
   (not all at once) means a robot that moves away frees its cell for the robots behind it in the same
   turn, so a convoy moves together, and two robots can never end in one cell.
2. Wall or obstacle: blocked as in base, drop the rest of that command. Cell taken by a robot: wait (keep
   the unit).
3. Deadlock (a turn where nobody did anything: two robots facing each other, or waiting on a parked
   robot): the first waiting robot gives up its current command, recorded as blocked by that robot. Every
   turn either does a unit or drops one, so the run always ends.
4. `Commands.parse` throws `CommandException` with the position. A bad program is reported in `errors` and
   that robot does not move; the others still run. Unknown robot ids are errors too.

Trade-off: dropping only one waiting robot's move per deadlock loses as little as possible; dropping every
waiting robot's move is simpler but loses more. Interview answer: "turns in a fixed order, one unit each,
wait on robots, and break a no-progress turn by dropping one move, so it always terminates".

### Complexity
At most one turn per unit (every turn does or drops at least one), and a turn visits every robot with a
linear occupant scan: O(total units x robots^2); a `Map<Pos, id>` for occupancy makes it O(total units x robots).

## FU2: shortest path

### Thought process
1. State = `(x, y, heading)`; each step and each 90-degree turn costs 1, so plain BFS finds the program with
   the fewest units. Other robots are fixed obstacles at their current cells (planning for one robot while
   the others stand still).
2. Neighbours in fixed order `F, L, R` so ties are deterministic; keep parent pointers, rebuild the unit
   string, compress runs (`FFF` -> `F3`, `LL` -> `L2`).
3. Target outside the grid, an obstacle or another robot's cell -> empty; at the target already -> `""`.
   Any final heading is accepted.

Trade-off: if the cost were "number of tokens" (`F5` costs 1), BFS is no longer right; use 0-1 BFS or
Dijkstra. If the others move at the same time, plan in (cell, time) space or plan one robot at a time and
reserve cells. Interview answer: "BFS over cell plus heading, because turns cost as much as steps".

### Complexity
O(4 x width x height) states and edges.

## Running it as an AI-assisted round

- Split before prompting: (1) data types and parser, (2) single-robot executor, (3) turn loop, (4) BFS.
  Write the tests for blocked moves and the head-on deadlock yourself first; they pin down the rules.
- Prompt 1: "Java 17, no libraries. Write a `Commands.parse(String)` for `F`, `L`, `R` with optional counts
  1..1000000, whitespace ignored. Throw `CommandException(position, message)`; never overflow on long digit
  runs. Include tests for `F0`, `3F`, `F 3`, lowercase."
- Prompt 2: "Add a `Fleet` that runs programs in turns, one unit per robot per turn in insertion order. A
  robot whose next cell is occupied waits. If a turn makes no progress, the first waiting robot drops its
  current command. Show me the loop before writing tests."
- Prompt 3: "Add `pathTo(id, target)`: BFS over (x, y, heading), unit cost per step and turn, other robots
  as obstacles, return the compressed command string or empty."
- Check: the run terminates on head-on robots; a convoy moves in one turn; `R5 = R`; the BFS result,
  executed by `run`, really reaches the target with no blocks (the random test does this).
- Say out loud: what a blocked step does to the rest of `F3`, the deadlock rule, and the path cost metric.
