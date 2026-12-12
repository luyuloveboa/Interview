# Unix tail

**Company tags:** `Shopify`

> The statement is reconstructed from candidate reports; option names, error texts and how follow mode is
> tested may differ. Confirm them first.

Implement `tail` on files without reading the whole file. Tests write temporary files.

| Version | Requirement |
|---|---|
| base | `tail -n N`: the last N lines, read backwards from the end in chunks (`RandomAccessFile`). Handle a missing trailing newline, an empty file, N = 0 and N larger than the file |
| FU1 | `tail -c N`; several files with `==> name <==` headers (`-q` to drop them), per-file errors with exit code 1; UTF-8 must not break at chunk boundaries or at the `-c` cut |
| FU2 | Follow mode (`-F`, as a `Follower` class; wiring it into the command line is a small loop): report appended lines, detect truncation and rotation (file replaced), removal and reappearance; testable without real sleeps |

## base

### Thought process
1. Seek to the end and read fixed-size chunks backwards, counting `'\n'` bytes from the end of each chunk.
   The N-th newline found marks where the last N lines start; reaching offset 0 means "the whole file".
2. A `'\n'` that is the very last byte ends the last line, so skip it before counting. A file without a
   trailing newline then works with no special case: its last partial line counts as a line.
3. Work on bytes, decode once. The byte `0x0A` never occurs inside a multi-byte UTF-8 character, so
   searching bytes is safe, and decoding the range `[start, end)` in one go means a character split across
   two chunks is never decoded in halves. Splitting into lines happens after decoding.
4. The chunk size is a parameter so tests can use 1-byte chunks; the random test compares every chunk size
   against a naive "split the whole file" reference.

### Complexity
O(size of the answer + one chunk) time and memory, independent of the file size (when lines are not huge).

## FU1: -c, several files, UTF-8 safety

### Thought process
1. `-c N`: start at `len - N`; if that byte is a UTF-8 continuation byte (`10xxxxxx`), move forward (at most
   3 bytes, so invalid UTF-8 is not eaten) so the output never starts with half a character. GNU tail prints raw bytes; say that this is a
   deliberate choice for text output.
2. The command front end parses `-n N`, `-nN`, `-c N`, `-q`; the last of `-n` / `-c` wins. It returns
   `(stdout, stderr, exitCode)` instead of printing, which makes it trivial to test.
3. Headers only with more than one file; a blank line before every header but the first; nothing is added
   after a file that lacks a trailing newline (same as GNU). A missing file or a directory writes an error,
   sets exit 1 and the loop goes on.
4. The `-n` path returns raw bytes (`lastLinesBytes`) so the output is byte-exact, including a missing final
   newline.

Trade-off: returning a result object instead of writing to `System.out` costs memory for huge outputs; a
streaming `OutputStream` parameter is the production version. Interview answer: "same backward scan, raw
bytes out, and -c snaps forward to a character boundary".

### Complexity
Per file O(output + chunk).

## FU2: follow mode

### Thought process
1. Keep `offset` (next byte to read) and the file's identity (`fileKey`, the inode on Linux and macOS;
   creation time where there is none). Each `poll()`:
   - file gone: report `MISSING` once and wait for it to come back (`APPEARED`, read from 0);
   - identity changed: `REPLACED` (log rotation), read the new file from 0 (size alone would miss a new
     file that is already longer than the old one);
   - size smaller than `offset`: `TRUNCATED`, read from 0;
   - otherwise read `[offset, size)` in bounded chunks.
2. Report only complete lines; bytes after the last `'\n'` wait in a buffer, which also keeps a character
   that was written in two parts whole. When the file is truncated, replaced or removed, the pending
   partial line is flushed as it is.
3. `poll()` is the unit of work; `follow()` is just `start(); while (keepGoing) { poll(); sleeper.sleep(); }`
   with an injected `Sleeper`. Tests call `poll()` directly, or give `follow()` a sleeper that appends to
   the file and records the interval, so there is no real waiting.
4. Each poll opens and closes the file. That keeps rotation by rename or delete working on Windows, at the
   cost of losing lines written to the old file between the last poll and the rotation; GNU tail keeps the
   old handle open and drains it first.

Trade-off: polling is simple and portable; `WatchService` / inotify gives lower latency but still needs the
same offset and identity logic. A truncate-and-rewrite to the same size or larger between two polls is
invisible to size checks. Interview answer: "poll with an offset and the file identity; size shrink means
truncation, identity change means rotation; the sleeper is injected so tests are instant".

### Complexity
Each poll O(new bytes); memory O(chunk + longest pending partial line).

## Running it as an AI-assisted round

- Split before prompting: (1) backward scan returning a start offset, (2) decode and split, (3) command
  front end, (4) follower state machine. Write the edge-case table yourself (empty, `"\n"`, no trailing
  newline, N = 0, N > lines) and turn it into tests before asking for code.
- Prompt 1: "Java 17, no libraries. Write `startOfLastLines(RandomAccessFile raf, int n, int chunk)` that
  reads chunks backwards and counts '\n' bytes; a final '\n' does not start a new line. Then
  `lastLines(Path, n, chunk)` decoding the range once as UTF-8. Add tests with chunk = 1 and Chinese text."
- Prompt 2: "Add `TailCommand.execute(String... args)` returning stdout, stderr and exit code: -n, -c, -q,
  GNU-style headers, per-file errors that do not stop other files."
- Prompt 3: "Add a `Follower` with `start()`, `poll()` and `follow(Sleeper, interval, keepGoing, sink)`;
  detect truncation by size, rotation by `BasicFileAttributes.fileKey()`, hold partial lines. No
  Thread.sleep in tests."
- Check: an off-by-one at the final newline, a `-c` cut inside a character, chunk sizes 1..9 against a
  naive reference, and that the follow test finishes instantly.
- Say out loud: bytes vs characters, what you do with a partial last line, and why polling with an
  injected sleeper.
