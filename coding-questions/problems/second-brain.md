# Design Note-Taking System (SecondBrainSystem)

An in-memory note system. Every method takes a `timestamp` (non-decreasing). Titles are unique **case-insensitively**
and must be non-empty; ids are `note1`, `note2`, ... and are never reused after a delete.
`getNote` returns `"<noteId>|<title>|<content>|<createdAt>|<updatedAt>|<workspace>"`, or `""` if the note does not exist.

| Version | Requirement |
|---|---|
| base | `createNote`, `getNote`, `updateNote`, `deleteNote` |
| FU1 | Bidirectional links: a line that is exactly `[[title]]` is a link; `getOutgoingLinks`, `getIncomingLinks` (resolved at query time, self excluded) |
| FU2 | Workspaces: `createWorkspace` (with capacity), `moveToWorkspace`, `getWorkspaceNotes`; `"default"` means unassigned |
| FU3 | `mergeNotes(target, source)`: concatenate content, links to the source now point to the target; `getNoteAt`: historical state |

## base: CRUD with case-insensitive unique titles

### Thought process
1. Naive: scan all notes for a title clash on every create/update — O(N).
2. Keep a second index keyed by lower-cased title: `Map<String, Note> notes` (id -> note) and
   `Map<String, String> idByTitle` (lower-case title -> id). Duplicate checks become O(1).
3. `createNote`: reject `""` titles and titles already in `idByTitle`; id = `"note" + (++created)`;
   `createdAt = updatedAt = timestamp`.
4. `updateNote`: note must exist, title non-empty; the new title may clash **only with the note itself**
   (so changing the case of its own title is fine). Remove the old title key, insert the new one, set `updatedAt`.
5. `deleteNote`: remove the note and its title key, so the title can be reused; ids are not.
6. Titles and content are stored verbatim (no trimming); only the uniqueness check lower-cases (`Locale.ROOT`).
   In base the workspace field is always the literal `"default"`.

### Example
Test "ex":

| t | Call | Result | Why |
|---|---|---|---|
| 1 | `createNote("Quick Ideas", "Idea 1")` | note1 | |
| 2 | `createNote("quick ideas", ...)` | `""` | clashes ignoring case |
| 3 | `createNote("", ...)` | `""` | empty title |
| 4 | `createNote("Meeting Notes", "Discuss X")` | note2 | |
| 5 | `updateNote(note2, "Meeting Notes", ...)` | true | own title |
| 6 | `updateNote(note2, "", ...)` | false | empty title |
| 8 | `updateNote(note2, "Quick Ideas", ...)` | false | owned by note1 |
| 9 | `updateNote(note2, "Random Note", "Title successfully changed")` | true | |
| 10 | `getNote(note2)` | `note2\|Random Note\|Title successfully changed\|4\|9\|default` | |
| 12, 13 | `deleteNote(note2)` twice | true, false | |

### Complexity
Let N = number of notes, L = title length, C = content length.
- Time: `createNote` / `updateNote` / `deleteNote` O(L); `getNote` O(L + C) to build the string.
- Space: O(N · (L + C)) for the notes and the title index.

## FU1: links resolved at query time

### Thought process
1. Option A: maintain a link graph (adjacency lists both ways) and update it on every create/update/rename/delete.
   That is error-prone: a rename changes what `[[old]]` / `[[new]]` in *other* notes resolves to.
2. Option B (chosen): store nothing, parse links when asked. `resolve(title)` = `idByTitle.get(lower(title))`, so renames
   and deletes are automatically reflected — a title that later belongs to a different note links to that note.
3. `links(n)`: split content on `"\n"` (with `-1` to keep empty lines); a line counts only if it **starts with `[[`,
   ends with `]]` and has length >= 4**; the title between them is resolved as-is (no trimming). Collect into a
   `TreeSet<String>` (de-dup + sort), dropping unresolved titles and `n.id` itself.
4. `getOutgoingLinks(id)` = `links(note)`; `getIncomingLinks(id)` = every other note whose `links()` contains `id`
   (self is already excluded by `links`). Missing note -> empty list.
5. Sorting is by noteId **as a string** (`note10 < note2`), as the problem says "lexicographically".
6. Choices for ambiguous cases: `[[ alpha ]]` does not match `alpha`; `[[alpha]] ` (trailing space) and
   `see [[t3]] inline` are not links; `[[]]` resolves to nothing.

### Example
Test "ex":

| id | title | content lines |
|---|---|---|
| note1 | alpha | `no links here` |
| note2 | beta | `see`, `[[Alpha]]`, `[[missing]]` |
| note3 | gamma | `links to`, `[[beta]]`, `[[alpha]]`, `[[gamma]]` |

- `links(note2)`: `Alpha` -> note1, `missing` -> null -> `[note1]`.
- `links(note3)`: `beta` -> note2, `alpha` -> note1, `gamma` -> note3 (self, dropped) -> `[note1, note2]`.
- `getIncomingLinks(note1)` = `[note2, note3]`; `getIncomingLinks(note3)` = `[]` (only a self-link).
- t=8 `deleteNote(note2)` -> `getOutgoingLinks(note3)` = `[note1]` (`beta` no longer resolves).
- t=10 rename note1 to `alpha renamed` -> `getOutgoingLinks(note3)` = `[]`.

### Complexity
Let C = content length of one note, T = total content length of all notes, k = number of links found.
- Time: `getOutgoingLinks` O(C + k log k); `getIncomingLinks` O(T + K log K) where K = total links across all notes
  (it parses every note). CRUD unchanged.
- Space: O(C) temporary for the split lines of one note (O(max C) at a time in `getIncomingLinks`) plus the result sets; no persistent state added.

## FU2: workspaces with capacity

### Thought process
1. Each `Note` gets `String workspace = DEFAULT` (`"default"` = unassigned, not a real workspace).
   A `Workspace` holds `capacity` and a `Set<String> noteIds`; `Map<String, Workspace> workspaces`.
2. `createWorkspace(id, cap)`: false if `cap < 1`, id is `"default"`, or it already exists.
3. `moveToWorkspace(note, ws)`:
   - note missing -> false.
   - `ws == "default"` -> `leaveWorkspace(n)` and return true (always, even if already in default).
   - otherwise false if `ws` does not exist, the note is already there, or `noteIds.size() >= capacity`;
     else leave the old workspace (freeing its slot) and join the new one.
4. `deleteNote` calls `leaveWorkspace` so the slot is freed. `getNote`'s last field is now `n.workspace`.
   Moving does **not** change `updatedAt`.
5. `getWorkspaceNotes(ws)`: unknown or `"default"` -> `[]`; otherwise sort member ids by `createdAt`, then id string.

### Example
Test "edge":

| t | Call | Result | w1 | w2 |
|---|---|---|---|---|
| 1 | `createWorkspace("default", 5)` | false | | |
| 3,3,4 | create a, b, c | note1, note2 (both createdAt 3), note3 | | |
| 5,6 | create w1 (cap 1), w2 (cap 5) | true, true | {} | {} |
| 7 | move note1 -> w1 | true | {1} | {} |
| 8 | `getNote(note1)` | `note1\|a\|\|3\|3\|w1` | | |
| 9 | move note1 -> w2 | true | {} | {1} |
| 10 | move note2 -> w1 | true (slot freed) | {2} | {1} |
| 11,12 | move note3, note2 -> w2 | true, true | {} | {1,2,3} |
| 13 | `getWorkspaceNotes(w2)` | `[note1, note2, note3]` (createdAt 3,3,4; tie by id) | | |
| 15 | `deleteNote(note3)` | true | | {1,2} |

### Complexity
Let m = number of notes in the workspace.
- Time: `createWorkspace`, `moveToWorkspace`, `deleteNote` O(1) (plus O(L) hashing); `getWorkspaceNotes` O(m log m).
- Space: O(W + N) for W workspaces and their member sets (each note is in at most one).

## FU3: merge and point-in-time history

### Thought process
**Merge.**
1. `mergeNotes(target, source)`: both must exist and differ. `target.content += "\n" + source.content`,
   `target.updatedAt = timestamp`, then delete the source (frees its workspace slot; the target keeps its workspace).
2. Links that said `[[source title]]` must now resolve to the target, even though the source is gone. Keep an alias map
   `mergedTitleTo` (lower-case title -> noteId). `resolve(title)` checks the real title first, then the alias, and
   returns the id only if that note still exists.
3. Chains: when merging S into T, every alias currently pointing at S is redirected to T (loop over `mergedTitleTo`),
   so A->B then B->C makes `[[A]]` point to C.
4. A merged-away title stays **taken**: `createNote` and `updateNote` now check `resolve(title) != null` instead of
   `idByTitle` (the official example: after the merge `createNote("Note B")` returns `""`). Once the target is deleted,
   its aliases no longer resolve, so those titles become free again. Ids are never reused, so a stale alias can never revive.

**History.**
5. `history: Map<noteId, TreeMap<Integer, String>>`. `record(t, n)` stores the note's **formatted string**
   (exactly what `getNote` would return then; a Java `String` is immutable, so it is its own snapshot) on create,
   update, move (including move to `"default"`, because workspace is part of the returned state), merge (for the
   target) and delete (`put(t, null)`). Same timestamp overwrites: the entry is the state after **all** changes at
   that time.
6. `getNoteAt(id, at)` = `floorEntry(at)` and return the stored string as is; null entry or none -> `""`. No
   snapshot class with five fields and getters is needed, because nothing ever reads a single field of an old state.

### Example
Test "edge" (chained merge):

| t | Call | Effect | `mergedTitleTo` |
|---|---|---|---|
| 1–4 | create A, B, C, L = `[[a]]\n[[b]]\n[[c]]` | note1..note4 | {} |
| 6 | `mergeNotes(note2, note1)` (A into B) | note2 = `b\na`, note1 deleted | a->note2 |
| 7 | `mergeNotes(note3, note2)` (B into C) | note3 = `c\nb\na`, note2 deleted | a->note3, b->note3 |
| 8 | `getOutgoingLinks(note4)` | a, b, c all -> note3 -> `[note3]` | |
| 10 | `createNote("a")` | `""` (alias still live) | |
| 12 | `updateNote(note5, "B")` | false | |
| 14 | move note3 -> w | recorded | |
| 15 | `getNoteAt(note3, 13)` | `note3\|C\|c\nb\na\|3\|7\|default` | |
| 16 | `getNoteAt(note3, 14)` | `...\|3\|7\|w` | |
| 19 | `deleteNote(note3)` | history[note3][19] = null | |
| 20 | `getOutgoingLinks(note4)` | `[]` (aliases die with their target) | |
| 22 | `getNoteAt(note3, 19)` | `""` | |
| 23 | `getNoteAt(note2, 6)` | `note2\|B\|b\na\|2\|6\|default` | |
| 24 | `createNote("a")` | note6 (title free again) | |

### Complexity
Let A = number of alias entries, C_t / C_s = target / source content length, V = number of versions of a note.
- Time: `mergeNotes` O(C_t + C_s + A) (string concat + alias redirect loop); `record` O(log V + note
  length) to format; `getNoteAt` O(log V), it returns the stored string; `resolve` O(L). Create/update/move/merge
  gain a `record`.
- Space: O(total versions × note length): each version is a full formatted copy of the note (title, content,
  times, workspace); O(A) for aliases.

## Talking points
- Query-time link resolution trades read cost (`getIncomingLinks` parses every note, O(T)) for zero bookkeeping on
  rename/delete. If reads dominate, keep `Map<lower title, Set<noteId>> linkersByTitle` built on create/update; then
  incoming = notes linking to any title that resolves to me (current title + aliases).
- The alias redirect loop is O(A) per merge; a union-find over note ids (source -> target parent) would make it
  near O(1) amortized, with `resolve` following parents.
- Storing the formatted string costs O(note length) per record. A snapshot object that shares the title and
  content strings would make recording O(1) besides the `TreeMap` insert, at the cost of a 5-field class; store diffs
  only if memory matters.
- Ambiguities worth stating: links compared verbatim (no trim), whole-line only; sorting is string order (`note10 < note2`)
  for links but `createdAt` then id for workspaces; moving does not bump `updatedAt`; moving to `"default"` always succeeds.
