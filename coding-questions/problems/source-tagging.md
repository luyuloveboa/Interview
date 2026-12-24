# Source Tagging

**Company tags:** `Harvey`

Source: Harvey software engineer interview, "given a paragraph and a list of sources, match strings, handle overlapping indices, and apply XML-style tagging across phases without nesting conflicts" ([PracHub Harvey guide](https://prachub.com/interview-guide/harvey-software-engineer-interview-guide-2026), question bank snapshot Dec 19, 2026). The exact output format below is a choice; agree on it with the interviewer.

```
text    = "the court held that"
phrases = ["court held"]
base    -> the <mark>court held</mark> that

text    = "abcdef", sources s1 = ["abcd"], s2 = ["cdef"]
FU1     -> <cite src="s1">ab</cite><cite src="s1,s2">cd</cite><cite src="s2">ef</cite>

phase 1 "cite": s1 = ["abcd"]; phase 2 "term": t1 = ["cdef"]
FU2     -> <cite src="s1">ab<term src="t1">cd</term></cite><term src="t1">ef</term>
```

| Version | Requirement |
|---------|-------------|
| base | Wrap every occurrence of any phrase in `<mark>`; overlapping or touching matches become one tag (no nesting) |
| FU1 | Sources with ids and several quotes each; output says which sources back each part; crossing spans of different sources must stay well-formed; escape the text |
| FU2 | Several phases (cite, then defined terms, ...). Each phase matches the plain text, not earlier markup; earlier phases are the outer tags; a later span crossing an earlier tag's edge is split there |

## base

Find every occurrence of every phrase with `indexOf(p, i + 1)` (the `+ 1` finds overlapping occurrences, like "aa" twice in "aaa"). Mark each match in a difference array (`+1` at start, `-1` at end); a running sum says whether a character is covered. One pass then opens a tag when coverage starts and closes it when it stops, which merges overlapping and touching matches for free. Cost: `indexOf` is O(n·m) per quote in the worst case (a long quote of `a`s in a text of `a`s), plus O(n) for the pass. KMP or the Z-algorithm makes each quote O(n + m), and Aho-Corasick finds all quotes in O(n + total quote length + matches). The base assumes plain text (no `<` or `&`); escaping comes in FU1.

This is the "bold tag" idea; the twist comes next.

## FU1

`<cite src="s1">ab<cite src="s2">cd</cite>ef</cite>` is fine, but crossing spans (`s1` = 0..4, `s2` = 2..6) cannot nest. So cut the text at every span edge: between two edges the set of covering sources is constant, and that piece gets one tag listing them (`src="s1,s2"`, ids in input order). Per source, collect its match intervals, sort them by start and merge overlapping or touching ones in one pass, then turn each merged interval into +1/-1 edge events in a `TreeMap<position, events>` and sweep. Touching spans of the same source merge; touching spans of different sources stay two tags. Cost: matching (as above) + O(M log M) for M matches + O(E log E) for E edges, plus O(k) per output piece to build its label. An earlier version kept an O(n) array per source, which is O(k·n): 5,000 short quotes on a 200k text took seconds. The output itself can be large when many sources overlap in a staggered way (each piece lists all its ids); if the interviewer pushes, an alternative is to emit piece ids and a separate piece-to-sources table.

Escape `& < > "` in the text, but match on the raw text, before escaping: a quote containing `&` must still match. Source ids are restricted to `[A-Za-z0-9_.-]` so they can't break out of the attribute; duplicate ids are rejected. Characters XML 1.0 can't hold even escaped (control characters other than tab/newline/CR, U+FFFE/U+FFFF, lone surrogates) make the text invalid input. A match whose start or end would fall between the two halves of a surrogate pair (half an emoji) is skipped, since cutting there would produce invalid XML.

## FU2

The trap: run phase 1, get a tagged string, then run phase 2 on that string. A defined term that crosses a phase-1 tag no longer matches ("te</cite>rm"), and string replacement can produce crossing tags.

Instead, phases only record labelled segments (FU1's sweep, returned as a list), and `render()` builds the string once:

1. Cut the text at every segment edge of every phase.
2. For each piece, the wanted tags are `(phase, segment)` for every phase covering it, earliest phase first.
3. Compare with the open-tag stack from the bottom. Keep the common prefix open; close everything above it (top first), open the rest.

Step 3 is exactly "split the inner span at the outer edge": if the outer segment changes, every inner tag closes and reopens. An outer tag is never split by an inner one, and the output is always well-formed. Each phase keeps a pointer to its current segment. Cost: O(C log C) to sort the C cuts plus O(C x P) for the walk over P phases, plus the output.

Not stated in the prompt (choices made here): matching is exact and case-sensitive; overlapping occurrences count; tag names must be valid XML names and can't start with "xml"; the same source id may appear in different phases; a phase with no matches adds nothing.

## Code

`src/sourcetag/{base,fu1,fu2}/SourceTagger.java`. Tests in `test/sourcetag/`: overlapping, touching, nested and crossing spans, escaping, XML parser check, three phases, a later phase matching across an earlier tag, plus randomized comparison against a naive per-character labeller with a strict parser that checks well-formedness, the recovered text, each character's tag stack, the minimal number of tags (FU1), and in FU2 that each phase's tag is reopened only when it or an outer phase changes (so the outer phase is never split). Also: half-emoji matches, invalid XML characters, null inputs, and timing tests (FU2, which runs the same per-source sweep as FU1) for 5,000 sources on a 200k-character text.
