# AI Dubbing Workflow · system design, step by step

**Company tags:** `ElevenLabs`

PDF: [dubbing-workflow.pdf](dubbing-workflow.pdf)

> Part 2 · Design: every source line, translation and audio clip is an append-only version that records the hash of the exact inputs it was made from; an edit writes the new version and, in the same transaction, flags only that segment's dependents (machine outputs are regenerated, human work goes back for review); edits use compare-and-set per cell and stream to collaborators through a per-project change log; renders run in one worker pool, are keyed by their input hash and attached only if the cell still wants that hash, and the dubbed track is re-mixed one minute at a time

Leases and retries work as in [Job Scheduler](../job-scheduler/README.md), GPU pools with priority lanes as in [Video Generation Scheduling](../video-generation-scheduling/README.md), and assignment alerts as in [Notification System](../notification-system/README.md); this design focuses on what differs: what each artifact was made from, what goes stale when something changes, and many people editing one project.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Upload a video; it is transcribed, split into segments (speaker, start, end), machine-translated and AI-voiced into the chosen languages
2. Editors correct source text, translations and timing in a shared segment grid; voice actors upload re-recorded lines
3. When a source line, a translation or the timing changes, the affected translations and audio are flagged; machine outputs are regenerated, human work is sent back for review
4. Assign work per language and role, track a review state per segment and language, and see others' edits live
5. Export a dubbed audio track per language

Below the line: glossaries, the ML models themselves, voice cloning and consent, lip-sync video, separating music and effects (assume ingest gives us a background stem without dialogue), billing

### Non-functional requirements

- **No silent staleness:** anything made from an older input is flagged within seconds, and an export never contains unreviewed stale audio
- **No lost work:** an edit is never silently overwritten; every version is kept and can be restored
- **Fast feedback:** collaborators see an edit in < 1 s; a re-voiced line plays within \~2 s
- **Pay only for changes:** GPU work grows with what changed, not with the size of the video
- **Scale (assumed):** 3k new videos/day, 20 min each, \~300 segments of \~4 s; 8 target languages on average → 2,400 segment-language cells per video, 7.2M cells/day; 5k editors and voice actors online at peak, each committing \~1 edit/min → \~83 edits/s

### API

- POST /projects {video_uri, source_lang, target_langs} → project_id
- GET /projects/{id}/cells?lang=&state=&assignee= → segments with their cell per language
- PATCH /segments/{seg_id} {lang? (absent = source line), text?, start_ms?, end_ms?, base_rev} → new rev, or 409 with the current version
- GET /segments/{seg_id}/versions?lang= → versions (rev, text, author, time), for history and restore
- POST /segments/{seg_id}/langs/{lang}/takes {upload_uri, base_rev} (voice actor)
- POST /segments/{seg_id}/langs/{lang}/review {approve | reject, base_rev}
- POST /projects/{id}/assignments {user_id, lang, role, segment range} · PATCH /projects/{id} {voices?, allow_drafts?}
- POST /projects/{id}/exports {lang} → track uri · GET or WS /projects/{id}/changes?after_seq=

Auth: the org's SSO → user_id, org_id; the project's creator hands out assignments, and an edit, take or review needs one that covers that cell (for a source line, one in the source language)

### Entities

- **project** (SQL, sharded by project_id; everything below lives on the project's shard): project_id, org_id, created_by, video uri, source_lang, target_langs, voice settings per (speaker, lang), pinned models, allow_drafts (export gate, DD2), last change seq
- **segment**: segment_id, speaker_id, current source rev, live / deleted
- **source_version** (append-only): (segment_id, rev), text, start_ms, end_ms, origin (asr / human), author
- **translation_version** (append-only): (segment_id, lang, rev), text, optional timing override, origin (machine / human), input_hash (source text, target lang, model)
- **audio_take**: take_id, segment_id, lang, kind (tts / recorded), translation rev, input_hash (translation text, slot length; TTS also voice settings, model), clip uri, duration
- **cell** (segment_id, lang): current translation rev, current take_id, review state (draft / approved / rejected / needs_review / needs_rerecord / render_failed), stale flags, wanted render hash (translation, audio), version (for compare-and-set)
- **change** (append-only per project): (project_id, seq), cell or segment, what changed; **assignment**: project, lang, role, segment range, user_id
- **render job** (one row per input hash, on the project's shard; DD3): hash, kind (ingest / MT / TTS / mix), lane, state (queued / done / failed), lease, attempts; **voice-change outbox** (DD1): project, speaker, new voice settings, done

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** a worker transcribes the video, splits it into segments, translates and voices every segment into every language, and writes one row per segment, like the spreadsheet

**Core 2 · edit:** editors overwrite cells in place; last write wins; voice actors upload a file into a cell

**Core 3 · propagate:** a Regenerate button re-runs translation and voicing for the whole video, keeping cells marked as human-edited

**Core 4 · review:** a status column and an assignee column that people fill in by hand

**Core 5 · export:** the worker mixes all clips over the background stem into one track per language

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. Cells are overwritten in place, with no history and no record of which translation and clip came from which source line, so a source edit leaves 8 translations and 8 clips silently out of date
2. Two editors saving one cell overwrite each other, nobody sees others' edits until reload, and review state is free text that anyone can set
3. Regenerate re-renders 2,400 clips and re-mixes 8 whole tracks for a one-word change, and a slow job can finish after a newer edit and overwrite it

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Versions, dependencies and what goes stale

![Step 1 · DD1 Versions, dependencies and what goes stale](diagrams/step-1.png)

#### DD1 · Every artifact knows what it was made from

**Problem:** with values overwritten in place we can't tell what is out of date, so the choice is between silent staleness and regenerating everything

**Changed:** source lines, translations and clips are append-only versions; each derived version stores the hash of the exact inputs it used; an edit flags only the direct dependents of what it changed, in the same transaction

- **Dependency chain, per field:** translation ← source text + target language + model; audio ← translation text + slot length (source end − start, or the language's override) + voice settings for that speaker + model (a recorded take hashes only text and slot length, so a voice change never sends human recordings back). The model is pinned per project, so an upgrade doesn't stale old projects. Each derived version stores input_hash over exactly those fields and is stale when it differs from the hash of the current inputs. So a source text edit stales the translations, and through them the audio; a timing edit that changes the slot length stales only the audio; a pure shift stales nothing and only re-mixes
- **Machine vs human:** a stale machine translation or TTS clip is regenerated automatically and lands as a draft for review. A stale human translation keeps its text and goes to needs_review with the old and new source side by side; a stale recorded take goes to needs_rerecord for its voice actor, and a TTS stand-in is rendered so the track is never silent. Approving kept work writes a new version with the same content and the current input_hash, so export accepts it
- **One transaction:** an edit writes the new source version, the segment and project (seq) rows, one change row, up to L cell rows (each holds its translation and audio flags) and up to L render requests (DD3): at most 2L + 4 = 20 rows (L = 8), all on the project's shard. Flagging a cell bumps its version, so a translation, take or approval written against the old source gets 409. Every version is kept, so restoring one is a PATCH with the old text and the current base_rev
- **Voice changes:** a new voice for a speaker can touch thousands of takes, so the edit writes an outbox row instead, and a background loop in the edit service flags that speaker's TTS takes in batches of 500 by comparing hashes, so a retry is harmless

**Size:** 83 edits/s × ≤ 20 rows ≈ 1.7k row writes/s at peak, across shards. 7.2M new cells/day; with \~3 versions per cell at \~1 KB ≈ 22 GB/day ≈ 8 TB/year of rows; finished projects move to cold storage as a unit

**When things fail:** the edit service crashes mid-edit → nothing commits, so a version never exists without its flags; it crashes mid fan-out → the outbox row is retried and re-flags only cells whose hash still differs; a flag is missed or a fan-out is still running → export recomputes the input hash of every translation and every clip and refuses stale ones

**Trade-off:** I chose fixed edges (source → translation → audio) with flags set in the edit's transaction, because a segment's fan-out is small and bounded. A general dependency graph that recomputes staleness like a build system is the alternative; I'd switch if dependencies became open-ended, for example translations that depend on neighboring lines or a lip-sync video made from the audio.

**In the interview:** "Every version is append-only, and each derived version stores a hash of its inputs; for audio that's translation text, slot length, voice settings and the pinned model. It's stale when that hash differs from the hash of current inputs. Edges are per field: a text edit stales translations and then their audio, a timing edit that changes slot length stales only audio, and a pure shift stales nothing. One edit flags its segment's direct dependents in the same transaction, so a version never exists without its flags. Stale machine outputs are regenerated as drafts; stale human work keeps its text and goes to needs_review or needs_rerecord. As a backstop, export recomputes every hash and refuses stale ones. I chose fixed edges over a general dependency graph because a segment's fan-out is small; I'd switch if translations depended on neighboring lines. Here I'd do the math: 83 edits a second times at most 20 rows is about 1.7k row writes a second at peak."

### Step 2 · DD2 Concurrent edits, assignments and review states

![Step 2 · DD2 Concurrent edits, assignments and review states](diagrams/step-2.png)

#### DD2 · Many people, one project, no lost edits

**Problem:** last write wins loses work, nobody sees others' changes, and review state is a free-text column

**Changed:** every write is a compare-and-set on the cell's version; committed changes stream to open clients from the project's change log through Redis pub/sub, one channel per project; each cell has a review state machine, and assignments decide whose queue a cell is in

- **Compare-and-set:** a PATCH carries base_rev; the transaction updates the cell only if its version still equals base_rev, else returns 409 with the current text and author. The client shows both texts and the editor picks or merges. A cell is one line, usually with one assignee, so this is rare
- **Live updates:** after commit the edit service publishes (project_id, seq) to the project's channel; edit service nodes also hold the WebSockets and subscribe to the channel of each project they have open, forwarding the change to those clients. The change log is the truth and pub/sub is best effort: a client that sees a gap in seq, or reconnects, calls GET changes?after_seq, and an idle client calls it every \~30 s so a dropped last message is caught too (10k clients ≈ 330 cheap reads/s)
- **Review states and assignments:** per cell: draft → approved, or rejected back to the assignee; any new text or take, human or machine, goes to draft, except that a stale human translation goes to needs_review and, if there is none, a cell whose last recording doesn't match the current text and slot goes to needs_rerecord, even with a TTS stand-in attached (DD1), each with the reason; a render that fails 3 times sets render_failed (DD3). Approve carries base_rev, so nobody approves text that changed under them, and is accepted only from a user whose review assignment covers that language and segment. An assignment gives a user a role (transcribe, translate, review, timing, record) for a language and a segment range; "my queue" is a query for cells in my ranges whose state needs my role, and new items go out through the existing notification system
- **Export gate:** a language exports when no cell is stale and every cell is approved, or when the project allows unreviewed machine drafts

**Size:** 5k online users, with viewers \~10k WebSockets, held on the edit service's own few nodes. 83 edits/s are 83 publishes/s on Redis pub/sub, fanning out to \~4 open viewers per project ≈ 330 WebSocket messages/s on the edit service nodes

**When things fail:** an edit service node dies → its clients reconnect to another and catch up with after_seq; pub/sub drops a message → the seq gap, or the 30 s idle poll if it was the last one, triggers a catch-up, so no data is lost

**Trade-off:** I chose compare-and-set per cell over character-level merging (operational transforms or a CRDT) because a cell is one short line with one owner, and a merge prompt costs a few seconds once in a while. I'd move to a text CRDT per cell if teams often co-edit the same line live, as in review sessions with a client. Sockets live on the edit service; I'd split out a realtime gateway tier only if edit service deploys must not drop WebSockets.

**In the interview:** "Every write is a compare-and-set: a PATCH carries base_rev and the cell updates only if its version still matches, otherwise 409 with the current text to merge. Committed changes go to pub/sub with a per-project seq, and edit service nodes push them over their WebSockets. The change log is the truth and pub/sub is best effort, so a client that sees a seq gap or reconnects reads changes after its last seq, and idle clients poll every 30 seconds. Each cell has a review state: a stale human translation goes to needs_review, a line whose recording no longer matches goes to needs_rerecord, and any other new text or take goes to draft. Approve also carries base_rev and needs a matching review assignment. Assignments by language, role and range define each queue. I chose per-cell compare-and-set over a CRDT because a cell is one short line; I'd move to a CRDT if teams co-edit lines live. Here I'd do the math: about 10k sockets, and 83 edits a second is 83 publishes, fanning out to about 330 socket messages a second, which the edit service nodes handle."

### Step 3 · DD3 Generation pipeline: render only what changed

![Step 3 · DD3 Generation pipeline: render only what changed](diagrams/step-3.png)

#### DD3 · GPU work grows with edits, not video length

**Problem:** regenerating a whole video per change wastes \~2,400 clips of work for one line, and a slow job can overwrite a newer edit

**Changed:** each render is a job for one artifact, keyed by its input hash; one worker pool runs every job type behind a scheduler with two lanes; results are cached by hash and attached only if the cell still wants them; the track is mixed in 1-minute chunks

- **One path, keyed by hash:** an ingest job runs speech recognition and speaker labels once and writes source versions; from there the DD1 flags drive everything (missing translations → MT jobs → missing audio → TTS jobs), so the first render and every later edit take the same path. Before enqueueing, the edit service checks whether a clip for that hash exists (an undo) and attaches it at once; the jobs table on the project's shard has one row per hash, so duplicates collapse. The edit's transaction locks that job row; if the job finished meanwhile, it attaches the clip right there, and if it failed, it re-queues it with attempts = 0, so no cell waits for a job that has already ended
- **No stale overwrite:** when an edit flags a machine output to redo, the cell records the wanted hash; a human translation or a recorded take clears it. A worker writes its result under the hash, then the edit service attaches it with a conditional update "wanted hash = job hash" to every cell that wants it. If the line changed or a human took over meanwhile, the result stays in the cache unattached; nothing is cancelled
- **One pool, two lanes:** the scheduler pulls render jobs from the shards; interactive (an editor waiting on one line) gets reserved GPUs and goes first, bulk (new projects, voice changes) shares the rest by per-org fair share, with leases and retries as in Job Scheduler. GPU hosts take MT (batched \~20 lines per call; each line is translated on its own, so its hash stays source text + language + model) and TTS (batched per voice); a clip more than 10% longer than its slot is marked "doesn't fit" for the editor
- **Chunked mix:** each language's track is cut into 1-minute chunks of background stem plus clips, named by the hash of its take_ids and start times. A changed or moved clip re-mixes only the chunks it left and entered on CPU hosts of the same pool; export joins the chunks and encodes once

**Size:** bulk: 7.2M clips/day ≈ 83/s on average, \~250/s at a 3× peak. Edits: 80% are translation edits (1 clip) and 20% source edits (up to 8 languages) ≈ 2.4 clips per edit at most, so 83 edits/s ≈ 200 clips/s interactive at peak. At \~0.5 GPU-s per clip: \~42 GPUs on average for bulk, (250 + 200) × 0.5 ≈ 225 GPUs at peak, of which interactive's 200 clips/s × 0.5 ≈ 100 GPUs are reserved. Mix: one chunk ≈ 1 CPU-s, versus 20 for a whole track. Clips ≈ 400 KB, × 7.2M ≈ 2.9 TB/day in the object store

**When things fail:** a worker dies → its lease expires and the job runs again; a worker validates a clip (not silent, not cut off) before writing it under the hash, the retry first checks for the clip and skips rendering if it exists, and clips are written if-absent, so a hash never changes its bytes. A clip fails checks (silent or cut off) → retry with another seed, and after 3 failures the cell goes to render_failed. The bulk lane is backed up → interactive keeps its reserved GPUs, so editors still hear a line in \~2 s

**Trade-off:** I chose to let superseded jobs finish and attach only results whose hash the cell still wants, instead of cancelling running jobs, because a clip costs \~0.5 GPU-s and cancellation races with completion. I'd add cancellation only for long jobs, such as re-running speech recognition on a whole video.

**If there's time:** presence ("Ana is editing" as a 30 s soft hint over the project channel, never a lock); splitting and merging segments (new segment ids, old human translations shown as suggestions).

**In the interview:** "Each render is a job for one artifact, keyed by its input hash. Before enqueueing we check the cache by hash, so an undo attaches an existing clip, and duplicates collapse into one row. So a slow job can't overwrite a newer edit, the cell records the hash it wants; the result is attached only by a conditional update where wanted hash equals job hash, and otherwise stays in the cache. I chose that over cancelling jobs because a clip costs half a GPU-second and cancellation races with completion; I'd cancel only long jobs, like rerunning speech recognition. One worker pool runs every job type, and interactive edits get reserved GPUs. A retry skips rendering if the clip exists. The track mixes in 1-minute chunks, so a changed clip re-mixes one or two chunks. Here I'd do the math: bulk peaks at 250 clips a second plus about 200 interactive, times half a GPU-second, so about 225 GPUs."
