# Graph Store

**Company tags:** `OpenAI`

Source: OpenAI onsite (Software Engineering Fundamentals), reported Nov 28, 2026

Objects (id + properties) and typed, directed edges with their own properties. At most one edge per (source, relation, target): A can both `follows` and `likes` B, but not `follows` B twice. Single-threaded in the original; callers must not be able to change internal state. Property maps are copied with `Map.copyOf` (shallow), so property values are expected to be immutable (strings, numbers); a mutable value such as a `List` would need a deep copy.

| Version | Requirement                                                                                                                                     |
|---------|-------------------------------------------------------------------------------------------------------------------------------------------------|
| base    | upsert, connect, disconnect, outgoing, hasEdge; hasEdge/connect/disconnect must not scan adjacency lists                                        |
| FU1     | Automatic reverse edges (`parent_of` \<-\> `child_of`, `friend` symmetric), consistent from either side                                         |
| FU2     | The listed follow-ups: delete an object leaving no dangling edge, `incoming(x, r)` without a registered reverse, concurrent readers and writers |

## base

Index `source -> relation -> target -> Edge` (LinkedHashMaps). The triple is the key, so uniqueness is free and lookups are O(1). `outgoing(s)` is O(edges + relations of s); `outgoing(s, r)` is O(edges). Decisions: upsert replaces properties; connect on an existing triple overwrites properties and returns false; unknown ids throw; disconnect of a missing edge returns false. Records copy their property maps, so returned objects are immutable.

## FU1

`registerReverse(a, b)` (a == b for symmetric). Invariant: for every edge (s, r, t) where r has reverse r', (t, r', s) exists with equal properties. connect writes both directions with one shared immutable map; disconnect from either side removes both; validation happens before any write, so no call leaves half a pair. Registration is refused if it conflicts or if either relation already has edges (no backfill). A symmetric self-loop is one edge; `a parent_of a` stores two.

## FU2

A second index `target -> relation -> source -> Edge`, updated only inside put/remove, gives `incoming(x, r)` in O(result) and `deleteObject` in O(degree). One ReentrantReadWriteLock: reads share it, each mutating method holds the write lock for its whole body, so the reverse invariant is never seen half done.

## Code

Each version is complete on its own: `src/graphstore/{base,fu1,fu2}/GraphStore.java`, tests in `test/graphstore/`.
