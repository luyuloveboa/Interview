# Crossword Solver · system design, step by step

**Company tags:** `OpenAI`

PDF: [crossword-solver.pdf](crossword-solver.pdf)

> Part 2 · Design: every clue gets ranked candidate answers from a clue table and a clue model, and every word list lookup is an AND of in-memory bitsets per (length, position, letter); a depth-first search fills the most constrained slot first, propagates crossing letters, tries answers by score and keeps the best fill found before a deadline; solves run as coalesced jobs on a worker pool, solved puzzles are cached, and better fills stream to the user as they are found

Leased jobs work as in [Job Scheduler](../job-scheduler/README.md), and batching model calls on GPUs as in [Batch Inference](../ai-batch-inference/README.md); this design focuses on what differs: candidate lookup by letter pattern, the fill search, and serving a puzzle that a million people open in the same hour.

**About the question:** it is reported often but with few details, so the statement here is reconstructed. Assumptions: American-style grids (every white cell is in an across and a down entry, no rebus or cryptic clues); the input is a typed grid and clue text, not a photo; "solve" means return the most likely full grid, with a confidence per entry, within a time limit; the clue model already exists and we only serve it.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Submit a puzzle: grid size, black squares, across and down clues, optionally letters already filled in
2. Get back a filled grid with a confidence per entry; if no full fill is found in time, the best partial fill
3. See better fills as they are found, and get the final answer within a time limit
4. A puzzle that was already solved comes back at once; a user's own letters are checked against it

Below the line: building puzzles (the fill engine helps, but it's another product), reading a photo of a grid, rebus and cryptic puzzles, training the clue model

### Non-functional requirements

- **Fast:** a solved puzzle returns in < 100 ms; a new 15×15 puzzle shows a first full fill in \~1 s at p50, and the final answer by the time limit (10 s by default)
- **Accurate:** ≥ 95% of letters right on daily-style puzzles, and the confidence says honestly which entries are guesses
- **Always answers:** a hard puzzle, a slow model or a lost worker gives a partial or lower-confidence answer, never a hang
- **Scale (assumed):** 10M solve requests/day (\~115/s on average, \~1,000/s in the hour after the daily puzzles publish); \~200k distinct puzzles/day, plus \~500k requests/day to fill around a user's own letters; grids 15×15 (\~78 entries) up to 21×21 (\~140 entries); word list 500k entries of length 3–21 (words and phrases); clue table 10M past (clue, answer) pairs

### API

- POST /solves {rows, cols, blacks, clues: {across, down}, givens?, mode: best | fill_around_givens, time_limit_ms? (default 10 s for best, 1 s for fill_around_givens, capped at 30 s)} → {job_id, state, grid?} (grid at once on a cache hit)
- GET /solves/{job_id} → state (queued / running / paused / done / partial), grid, confidence per entry (the client marks its own letters that disagree with the grid)
- GET /solves/{job_id}/stream → server-sent events, one per better fill

### Entities

- **puzzle**: puzzle_key = hash(rows, cols, black cells, normalized clues by slot), slots (number, direction, cells, clue)
- **solve_job** (Postgres): job_id, puzzle_key, givens_hash (empty for mode best), solver_version, lane (interactive / batch), state, deadline, lease_until, attempt, result uri
- **solution** (Redis, object store behind): (puzzle_key, givens_hash, solver_version) → letters per cell, answer and confidence per entry, score, quality (complete / degraded / partial)
- **clue_answer** (Postgres): normalized clue hash → list of (answer, times seen)
- **clue_candidates** (Redis cache): (normalized clue, length, model version) → top 200 (answer, log-probability); answers are strings, not word ids, because ids shift with each daily word list build
- **word list**: versioned file of (word, frequency), loaded into every solver's memory with its pattern index

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · submit:** the API takes the grid and clues and solves inside the request

**Core 2 · candidates:** a clue seen before gets its past answers; any other clue accepts every word of the right length

**Core 3 · fill:** plain backtracking: fill slots in clue-number order, try words in list order, scan the word list for words that match the letters already placed

**Core 4 · return:** the first full fill goes back; the user's letters are just more fixed cells

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Most clues are new, so they have no ranked answers and the first valid fill is mostly wrong words; scanning 500k words at every step of the search is far too slow
2. Clue-number order and first-found fill thrash for minutes on hard grids, return a valid but wrong grid, and give nothing if time runs out
3. Solving inside the request ties up servers on hard puzzles, and at release a million people solve the same daily puzzle a million times

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ranked candidates and pattern lookup

![Step 1 · DD1 Ranked candidates and pattern lookup](diagrams/step-1.png)

#### DD1 · Every slot gets ranked answers, and every pattern query takes microseconds

**Problem:** the search asks, hundreds of thousands of times a second, "which words of length 7 fit ?A??E?S, best first"; a scan is 500k string compares, and without a score per answer the search can't tell a likely word from a valid one

**Changed:** a candidate library (in the API now, in the solver workers after DD3) gives each clue a ranked list from the clue table and a clue model; every solver holds the word list as bitsets, so a pattern query is an AND of a few bitsets

- **Pattern index:** words are grouped by length and numbered 0..N−1 within their length. For each (length, position, letter) there is one bitset with a bit set for every word that has that letter there. "?A??E?S" is the AND of three bitsets; the popcount of the result is the number of matching words, which the search needs too (DD2). Built once a day from the word list and loaded into every solver
- **Candidates from the clue table:** the clue is normalized (lowercase, punctuation dropped except "?" and quotes, which mark wordplay) and looked up exactly; answers of the right length get a boost by how often they were the answer. Repeated clues are common, so this alone gets many entries right
- **Candidates from the model:** a clue encoder turns the clue into a vector; the answers of the right length have precomputed vectors, and a dot product with all of them gives a probability per answer. The top 200 are kept; every other word of that length gets a small floor probability, so an answer the model missed can still be placed when its crossings force it
- **Batching and cache:** a puzzle's 80–140 clues go to the model in one batch; results are cached by (normalized clue, length, model version) as answer strings, which a solver maps to its own word ids, so a repeated clue never reaches the GPU and the cache survives the daily word list build
- **New answers:** the list is rebuilt from newly published answers every day; an answer still missing is covered by one wildcard candidate per slot, heavily penalized and tried last, that takes whatever letters its crossings force and is scored by a letter n-gram model, so the branch doesn't die and the crossings stay right

**Size:** index = 26 bits × (500k entries × \~9 letters) ≈ 117M bits ≈ 15 MB per solver. The biggest length bucket has \~70k words, a bitset of \~1,100 64-bit words, so an AND of three takes about a microsecond. Clues: 200k puzzles × \~80 = 16M clue lookups/day; with \~40% clue cache hits, \~9.6M model calls/day ≈ 110/s, \~330/s at peak; one GPU scores a few thousand clues/s, so 2 GPUs (one spare). Cache: top 200 × \~12 bytes (answer string + score) ≈ 2.4 KB per clue, 9.6M new/day × 7-day TTL ≈ 160 GB in a Redis cluster of a few nodes

**When things fail:** the model is slow or down → solve with the clue table and word frequencies only, and mark the result low confidence; the cache is down → go straight to the model; a bad index build → solvers keep the previous version; cached candidates are answer strings, so they hold for either version

**Trade-off:** I chose bitsets per (length, position, letter) because they take 15 MB, answer any pattern with a few ANDs and give the count for free. A map from every partial pattern to its words is one lookup, but a word of length L has 2^L patterns; I'd add it only if short-word lookups dominated a profile.

**In the interview:** "Every slot gets ranked answers, and every pattern query is a few bitset ANDs. For each length, position and letter there's a bitset of matching words, so '?A??E?S' is the AND of three bitsets, and the popcount counts the matches. Candidates come from the clue table and from a clue model's top 200. Other words get a small floor, and a penalized wildcard per slot covers answers missing from the list. If the model is down, I use the clue table and word frequencies, marked low confidence. I chose bitsets over a map of every partial pattern because a word of length L has 2 to the L patterns; I'd add that map only if short words dominated a profile. Here I'd do the math: 26 letters times 500k words times about 9 positions is 117M bits, 15 MB per solver, and an AND takes a microsecond. With 40% cache hits, 16M clue lookups a day become about 110 model calls a second, 330 at peak, so 2 GPUs."

### Step 2 · DD2 The fill search

![Step 2 · DD2 The fill search](diagrams/step-2.png)

#### DD2 · Most constrained slot first, propagate, branch and bound, stop at the deadline

**Problem:** there are many valid fills and only one right one; the search must find a high-scoring fill fast, improve it, recover from an early wrong guess, and stop on time with something useful

**Changed:** the grid is a constraint problem (slots are variables, crossings are constraints, the score of a fill is the sum of its answers' log-probabilities), solved by depth-first search with propagation, branch and bound and a deadline

- **State:** each slot has a live set (a bitset over its length bucket, starting with every word, cut by any givens) and its candidate scores from DD1
- **Propagation:** each crossing cell keeps the set of letters still possible in both of its slots; a slot's live set is the AND over its cells of the words with an allowed letter there; repeat until nothing changes. A slot with an empty set falls back to its wildcard (DD1), whose penalty lets the bound cut the branch unless no real word fits
- **Which slot next:** the slot with the fewest live answers above 1% probability, ties to the one whose best answer is most confident; a slot with no answer above 1% counts by its live popcount, so a clue the model knows nothing about waits for crossings. Early on that picks confident clues, later the slots pinned by crossings
- **Which answer:** live answers in score order. After placing one, only its crossing slots are re-checked (forward checking); a branch the bound cuts is undone from a trail of changed sets, and the next answer is tried
- **Early mistakes:** a confident wrong first answer would hide the right grid under a huge subtree, so the search runs in rounds that allow 0, 1, 2… choices other than a slot's top live answer (limited discrepancy), which reaches "the model was wrong on one entry" quickly
- **Branch and bound:** the bound of a branch is its score plus the best live score of every empty slot; branches that can't beat the 20th-best full fill kept are cut. Kept fills are deduplicated by fill hash, since seeds and rounds find the same fill again, so the 20 kept fills are a real top 20 for the confidence below. The first full fill usually comes in < 1 s, then keeps improving
- **Stop and answer:** stop at the deadline or when no better fill has come for 20% of the time limit (2 s of a 10 s solve, 1 min of a 5-minute pre-solve), counted from the first full fill; with none yet, run to the deadline. The answer is the best fill; an entry's confidence is the share of the top 20 full fills that agree on it, weighted by exp(score − best score) and capped by the clue model's probability for it (or its weakest crossing's, if higher), so forced agreement on a guess isn't reported as certain; wildcard entries are always low. With no full fill, return the partial fill that placed the most cells (ties by score), with blanks
- **Givens:** default mode returns the best fill and marks user letters that disagree; fill_around_givens fixes them first, which cuts most branches

**Size:** a step is one placement plus forward checks on \~7 crossings, each a bitset AND: \~10–20 µs, so 50k–100k steps/s per core. Memory per search: 140 slots × \~9 KB live sets ≈ 1.2 MB plus the trail. A typical 15×15 needs a few hundred thousand steps; a hard 21×21 runs to its deadline

**When things fail:** givens leave a slot with no word in the list → its wildcard keeps them and the entry is flagged for the user to check; no full fill by the deadline → the best partial with the hard cells blank; an answer not in the word list → its slot's wildcard takes the letters the crossings force, so the crossings stay right and that entry comes back low confidence

**Trade-off:** I chose depth-first search with discrepancy rounds and branch and bound because it finds a fill fast, improves until the deadline and needs memory for one path. Beam search parallelizes better but can drop the right fill and never backtracks; I'd switch if the top few answers per slot almost always held the right one.

**In the interview:** "The grid is a constraint problem, and a fill scores the sum of its answers' log-probabilities. Propagation cuts each slot's live bitset to words that agree at every crossing. I fill the most constrained slot next, trying answers by score. A confident wrong first answer could bury the right grid, so the search runs rounds allowing 0, 1, 2 deviations from a slot's top answer. Branch and bound cuts anything that can't beat the 20th-best fill, and confidence is how much those top 20 agree. I stop at the deadline or after 20% of the time limit with no improvement; with no full fill, I return the best partial with blanks. Beam search parallelizes better, but it can drop the right fill and never backtracks; I'd switch only if the top few answers almost always held the right one. Here I'd do the math: a step is a placement plus about 7 bitset ANDs, 10 to 20 microseconds, so 50k to 100k steps a second per core."

### Step 3 · DD3 Solving as a service

![Step 3 · DD3 Solving as a service](diagrams/step-3.png)

#### DD3 · One solve per puzzle, streamed while it runs

**Problem:** a hard puzzle ties up an API server for its whole deadline, and the daily puzzle would be solved once per reader instead of once

**Changed:** the API only looks up and enqueues; jobs are coalesced by puzzle, run on a solver pool with a lease, and their results are cached and streamed

- **Cache first:** the API canonicalizes the puzzle into puzzle_key and looks up (puzzle_key, givens_hash, solver_version). For mode best, givens_hash is empty, so every reader of the daily puzzle hits the same entry; the user's letters are compared with it in the API and conflicts are marked. Every solution carries its quality flag; only a complete one gets the 30-day TTL, a degraded or partial one gets 1 hour and a queued batch re-solve that replaces it
- **Coalescing:** on a miss the API inserts a job; a unique index on (puzzle_key, givens_hash, solver_version) over open jobs makes a second request join the existing job instead of starting another. An interactive request that joins a queued or paused batch job promotes it to the interactive lane; time_limit_ms is not in the key, so each waiter gets the job's latest fill at its own deadline
- **Pre-solve:** partner apps upload their puzzles before release; these run in the batch lane with a 5-minute limit, so release-hour requests are cache hits and get a better answer than a 10 s solve
- **Lanes:** the lane is a column on the job row, and a worker leases with FOR UPDATE SKIP LOCKED ordered by lane, then age (\~8 jobs/s needs no separate queue): interactive jobs (a user is waiting, 10 s; fill_around_givens 1 s on 2 cores) go first; batch jobs (pre-solves, re-solves after a model or solver update) use only idle cores; at each 1 s lease renewal a batch worker that sees queued interactive jobs saves its latest fill and releases the job (paused)
- **Workers:** a worker leases a job (3 s lease, renewed every second), looks up the puzzle's candidates in one batch and runs 4 searches on 4 cores with different tie-breaking seeds; they share the top 20 fills in memory so each cuts with the shared 20th-best score. Search run times vary a lot between seeds, so the fastest of 4 usually wins
- **Streaming:** each better fill (ranked as in DD2: cells placed, then score) goes to Redis under job:{id}:latest, never the solution key, with a compare-and-set that refuses a lower-ranked fill or an older attempt; the API polls that key every \~250 ms and streams each change as a server-sent event until the job is done or partial or the request's deadline passes; GET /solves reads the same key
- **Final:** the worker writes the solution to the object store and the solution key (compare-and-set: replaces only a lower quality, or the same quality with a lower score), then marks the job done or partial in Postgres and sets that state on job:{id}:latest
- **Versioning:** solver_version (model and search only) is in the cache key, so an update never mixes versions; the daily word list build is left out, since new words don't make a complete fill wrong; on a miss the API tries the previous solver_version's key (one extra GET) and, on a hit, serves it and queues a batch re-solve, so an upgrade doesn't turn every cached puzzle into an interactive solve

**Size:** 10M requests/day vs \~200k distinct puzzles + \~500k fill-around-givens jobs ≈ 700k jobs, so \~93% of requests never reach a solver. Compute: 200k × 4 cores × \~3 s ≈ 2.4M core-seconds/day (\~28 cores) + 500k × 2 core-seconds ≈ 1M (\~12 cores) ≈ 40 cores on average, \~120 at peak → 4 machines of 32 cores, 6 for headroom and a zone loss. Pre-solves cost ≤ 4 cores × 5 min = 1,200 core-seconds each and run on the \~150 idle cores (\~13M core-seconds/day), so \~10k/day fit; more need extra machines. Streams: \~1k open × 4 polls/s ≈ 4k Redis GETs/s. Release hour: \~1,000/s, nearly all Redis hits. Cache: \~2 KB per solution, (200k puzzles + 500k fill-around-givens)/day × 30 days ≈ 42 GB in Redis, older ones in the object store

**When things fail:** a worker dies → its lease lapses within 3 s and another worker reruns the job with only the time left, starting from job:{id}:latest as its best fill (its score is the bound only if it is a full fill), so it never pushes or caches anything worse than users saw; if the deadline passes first, the job is marked partial with the latest streamed fill. The solver pool is overloaded → interactive deadlines shrink to 3 s and batch jobs pause, so answers get rougher but stay on time; those are cached as degraded and re-solved later. The model is down → fills are cached as degraded the same way. Redis is lost → misses go to the object store, then to coalesced jobs

**Trade-off:** I chose leased jobs in Postgres with coalescing and a solution cache because solves are seconds long and most requests repeat a few puzzles. Solving inside the request is simpler and fine while traffic is low and every puzzle is new; I'd keep it until hard puzzles start holding API servers or a daily puzzle is solved more than once.

**In the interview:** "The API never solves in the request; it checks the cache and enqueues. The key is the canonical puzzle key, givens hash and solver version; in best mode the givens hash is empty, so every reader of the daily puzzle hits one entry. On a miss, a unique index over open jobs makes a second request join the existing job. Partner puzzles are pre-solved before release. Workers lease jobs from Postgres, interactive lane first, and run 4 seeded searches sharing one bound; each better fill goes to Redis and streams as server-sent events. If a worker dies, its 3-second lease lapses and another resumes from the latest fill with the time left. Solving in the request is fine while every puzzle is new; I switch once hard puzzles hold API servers. Here I'd do the math: 10M requests against about 700k jobs means 93% never reach a solver; 200k puzzles at 4 cores for 3 seconds, plus fill-around jobs, is about 40 cores, 120 at peak."
