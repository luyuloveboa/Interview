# Resumable Iterator

**Company tags:** `OpenAI`

> The statement is reconstructed from candidate reports (often asked in Python with generators). Confirm
> what the state must be (serializable? comparable?) and what happens with empty inputs.

An iterator with `getState()` and `setState(state)`: save where it is, and later (even in another process)
continue from there. Iterating after `setState(s)` must give exactly the elements that followed when `s` was
taken.

| Version | Requirement |
|---|---|
| base | Over a list |
| FU1 | Over the lines of a large file, read lazily |
| FU2 | Over several files in order, as one iterator; skip empty files |

## base: list

### Thought process
State = index of the next element, as an immutable record so it can be stored and compared. Validate in
`setState` (wrong type or out of range -> `IllegalArgumentException`).

## FU1: file lines

### Thought process
1. Saving the line number makes resume O(k) (re-read k lines). Save the **byte offset** of the next line and
   resume with a seek, O(1).
2. Read bytes up to `\n`, decode as UTF-8, drop a trailing `\r`; a last line without `\n` still counts.
3. Trap: `hasNext()` reads the next line ahead. `getState()` must return the offset of the line `next()` will
   return, so subtract the bytes of the read-ahead line.

## FU2: many files

### Thought process
1. State = `(file index, inner state)`; it nests, so the inner iterator can be any resumable iterator.
2. Only the current file is open; when it is exhausted, close it and move to the next one, skipping empty
   files in `hasNext()`.
3. Trap: at the end of a file, "end of file 1" and "start of file 2" are the same position. `getState()`
   calls `hasNext()` first, so the state always points at the line `next()` would return (and a state at
   the very end is `(files.size(), null)`).

### Complexity
`next` O(line length); `setState` O(1) seeks; one open file at a time.
