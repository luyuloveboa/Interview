# CSV to JSON, then LLM Classification

**Company tags:** `Scale AI`

> The statement is reconstructed from candidate reports; the prompt and reply format, the retry rules and
> what the summary must contain may differ. Confirm them first.

Read a CSV file into JSON objects, then label every row with an LLM. The model sits behind an interface;
tests use a deterministic fake, never the network.

| Version | Requirement |
|---|---|
| base | CSV -> list of JSON objects keyed by the header row. Quoted fields with commas, `""` escapes and line breaks; clear errors with line numbers |
| FU1 | `LlmClient.complete(prompt)`; send rows in batches, parse the model's JSON reply, validate each label against an allowed set; one bad batch does not stop the rest |
| FU2 | Retries with exponential backoff on transient errors, a cache keyed by row content, at most P calls in parallel, and a summary of failures |

## base

### Thought process
1. A single-pass state machine over characters, one field per loop: a field that starts with `"` reads
   until a lone `"` (`""` is a literal quote, line breaks are data); otherwise read until `,` or a line
   break. After a closing quote only `,` or a line break may follow.
2. Track the physical line, and remember the line each record starts on, so errors point to the right
   place even after multi-line fields. Unterminated quotes report the line where the quote opened.
3. Decisions to state: blank lines skipped, BOM ignored, `\r\n` and `\n` both end a record, values stay
   strings (no type guessing, so `007` survives), a bare `"` inside an unquoted field is an error (strict
   RFC 4180; a lenient reader would keep it).
4. Header checks: no empty or duplicate column names; every row must have exactly the header's field count.
   Objects are `LinkedHashMap` so column order is kept in the JSON. A small JSON writer escapes quotes,
   backslashes and control characters.

### Complexity
O(input length) time; O(output) memory.

## FU1: classify with an LLM

### Thought process
1. Interface `LlmClient { String complete(String prompt) throws LlmException; }`. The fake in the tests
   reads the rows back out of the prompt and labels them by a fixed rule, wraps the answer in a ```` ```json ````
   fence with chatter, and can be scripted to return garbage or throw.
2. Prompt = allowed labels + required reply shape + `ROWS:` + `[{"id": i, "row": {...}}]`. The id is the
   row's index in the input, so the reply can be matched back regardless of order.
3. Parse the reply tolerantly: take the outermost `[...]` (models add prose and fences), parse with a small
   JSON reader. Then validate strictly, per row: missing, duplicate id, non-string label, label not in the
   allowed set. Labels are matched after trim + lower case and returned in their canonical spelling. Ids
   that were not in the batch are ignored; an entry without a numeric id makes the whole reply unreadable
   (its row cannot be identified).
4. A thrown error or an unreadable reply fails every row in that batch; the other batches still run. Results
   come back in input order, each with a label or an error.

Trade-off: bigger batches mean fewer calls and less cost but a bad reply loses more rows, and long
prompts hurt accuracy; 10 to 50 rows is typical. Interview answer: "ids in the prompt, tolerant parsing,
strict validation, failures isolated per batch".

### Complexity
O(n / batchSize) calls; O(n) parsing and validation.

## FU2: retries, cache, concurrency, summary

### Thought process
1. Cache: `ConcurrentHashMap<rowKey, label>`, key = the row as JSON with sorted keys (column order does not
   matter). Before batching, cached rows are answered and identical rows are grouped, so each distinct row
   is sent at most once. Only successes are cached, so a failed row is tried again next run. The cache
   belongs to one classifier, so it is tied to one label set.
2. Retries per batch: a transient `LlmException` (rate limit, timeout, 5xx) or an unreadable reply is
   retried up to `maxAttempts`, sleeping `min(maxDelay, base * 2^(attempt-1))` through an injected
   `Sleeper` (tests record the delays and never wait). A permanent error fails at once. A readable reply
   with one bad label fails only that row; it is not retried (resending just that row is a possible
   improvement). Add jitter in production.
3. Concurrency: batches go to a fixed pool of `maxConcurrent` threads, which bounds calls in flight. Results
   are collected through futures in batch order, so output order is stable. Counters are atomics.
4. Summary: total, classified now, from cache, failed, LLM calls, retries, and failures grouped by reason
   (`llm error`, `unparseable reply`, `invalid label`, ...).

Trade-off: two concurrent `classify` calls may both send the same uncached row; a map of in-flight futures
per key would dedupe that, at the cost of more code. There is no per-call timeout here: the client should
enforce one and report it as transient. Interview answer: "dedupe and cache first, then a bounded pool of
batches, retry only what is transient, and report failures by reason".

### Complexity
O(distinct uncached rows / batchSize) calls, at most P at once; wall time about calls / P x latency plus
backoff.

## Running it as an AI-assisted round

- Split before prompting: (1) CSV state machine with error cases, (2) JSON writer and reader, (3) prompt
  and reply contract, (4) the concurrent pipeline. Fix the prompt/reply contract yourself; the assistant
  should not invent it.
- Prompt 1: "Java 17, no libraries. Write a CSV parser: RFC 4180 quoting, `\"\"` escapes, line breaks
  inside quotes, CRLF, skip blank lines, errors as `line N: message` using the line where the record or
  quote started. Then `toObjects` keyed by the header, rejecting duplicate or empty names and wrong field
  counts. Include tests."
- Prompt 2: "Add an `LlmClient` interface and a `Classifier(client, labels, batchSize)`. Prompt format is
  exactly: ... Reply format: a JSON array of `{id, label}`. Extract the outermost [...], validate labels
  case-insensitively, isolate failures per batch. Write a deterministic fake client that answers from the
  rows in the prompt."
- Prompt 3: "Add retries for transient errors with exponential backoff through an injected Sleeper, a
  content-keyed cache, a fixed pool of P threads, and a summary. Add a test that proves at most P calls are
  in flight using a CountDownLatch in the fake."
- Check: embedded newlines and quotes, line numbers after multi-line fields, model output with prose
  around the JSON, duplicate ids, labels in the wrong case, no real sleeps, and the in-flight maximum.
- Say out loud: what counts as transient, why failures are not cached, the batch size trade-off, and that
  model output is untrusted input that must be validated.
