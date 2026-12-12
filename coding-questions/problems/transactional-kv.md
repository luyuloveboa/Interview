# Transactional KV Store

**Company tags:** `Anthropic`

> The statement is reconstructed from candidate reports; method names and what `commit` closes may differ.
> Confirm them first.

String keys and values.
- `set(key, value)`, `get(key)` (null if missing), `unset(key)` (false if missing).
- `numEqualTo(value)`: how many keys currently hold `value`.
- `begin()`, `rollback()`, `commit()`: nested transactions. `rollback` / `commit` return false when no
  transaction is open.

| Version | Requirement |
|---|---|
| base | The four operations, each O(1) |
| FU1 | Nested transactions; `rollback` undoes the innermost one, `commit` makes all of them permanent |
| FU2 | `commit` closes only the innermost transaction; a later rollback of its parent still undoes it |

## base

### Thought process
Two hash maps: `data` (key -> value) and `counts` (value -> number of keys). `set` decrements the old value's
count (removing it at 0) and increments the new one. A repeated `set` with the same value decrements and
increments the same entry, so the count stays right without a special case.

### Complexity
O(1) per operation.

## FU1: nested transactions, commit closes all

### Thought process
1. Copying the whole map at `begin` is O(n) per transaction. Instead each open transaction keeps an
   **undo log**: for each key it changes, the value the key had before this transaction first touched it
   (`Optional.empty()` = not set). `putIfAbsent` keeps only the first, oldest value.
2. `rollback`: pop the innermost log and write every saved value back (through the same `write` helper as
   `set` / `unset`, so `counts` stays right).
3. `commit`: clear the stack; the changes are already in `data`.

### Example
`set a 10`, `begin`, `set a 20`, `begin`, `set a 30`, `set b 30` -> `numEqualTo 30 = 2`. `rollback` -> a=20, b
unset. `rollback` -> a=10. `rollback` -> false.

### Complexity
O(1) per write; `rollback` O(keys changed in that transaction); `commit` O(open transactions).

## FU2: commit only the innermost

### Thought process
Pop the innermost log and merge it into the parent with `putIfAbsent`: for a key the parent already logged,
the parent's entry is older and is what the parent must restore. With no parent, drop the log.

### Example
`set a 10`, `begin`, `set a 20`, `begin`, `set a 30`, `commit` (inner) -> a=30, one transaction open;
`rollback` -> a=10 (the committed inner change is undone with its parent).

### Complexity
`commit` O(keys in the inner log).
