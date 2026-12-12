# Agent Tool-Calling Loop

**Company tags:** `Anthropic`

> Reconstructed from candidate reports ("hand-write an LLM agent loop, e.g. a stock-price agent with tool
> calls"). In the interview you usually get a client library or a mock model; the message shapes here follow the
> common tool-use format (assistant `tool_use` blocks, user `tool_result` blocks matched by id).

A `Model` takes the whole conversation plus the tool specs and returns the next assistant turn with a stop
reason. A `Tool` takes a JSON-like input map and returns text. Implement `Agent.run(prompt)`, which returns the
final answer text.

| Version | Requirement |
|---|---|
| base | The loop: call the model, run the tools it asks for, send the results back, repeat until it answers; cap the number of model calls |
| FU1 | A failing tool (unknown name, missing argument, exception) must not crash the run: the model gets an error result and can recover |
| FU2 | Several tool calls in one turn run in parallel with a timeout; results stay in call order |

## base: the loop

### Thought process
1. Keep `messages`. Append the user prompt.
2. Loop at most `maxTurns` times:
   - `r = model.next(messages, specs)`; append `assistant(r.content)` (always, including text next to tool calls).
   - If `r.stopReason != TOOL_USE`: return the text blocks joined.
   - Else run every `ToolUse` in order and append ONE user message holding all the `ToolResult`s, each with the
     id of its `ToolUse`. (APIs reject a turn where a tool call has no result.)
3. After `maxTurns` model calls with no answer, throw: a model can loop forever calling tools.
4. Keep the conversation in the agent, so a second `run` is a follow-up that sees the history.

### Example (the stock agent)
`run("Compare AAPL and MSFT")`: model -> two `tool_use` blocks (`t1` AAPL, `t2` MSFT) -> one user message with
`tool_result(t1, AAPL=190.5)`, `tool_result(t2, MSFT=410.0)` -> model answers -> 4 messages in the transcript.

### Complexity
O(turns) model calls; the conversation grows each turn, so each call sends O(total transcript) tokens.

## FU1: errors go back to the model

### Thought process
1. `execute(use)` turns every problem into a result. Unknown tool -> `unknown tool: X`; a required argument
   missing -> `missing argument: ticker`; the tool throws -> `error: <message>` (the class name when there is
   no message, never `error: null`). All with `isError = true`. Only JVM errors (stack overflow, out of
   memory) are rethrown.
2. The model sees the error and can fix its arguments, pick another tool or explain the failure. The turn cap
   still stops a model that keeps failing.
3. Worth saying: validate arguments against the tool's schema before calling it, and never put stack traces
   or secrets in error text the model will read.

## FU2: parallel tool calls with a timeout

### Thought process
1. Submit every call of the turn to a fixed pool first, then collect the futures in call order, so the
   transcript does not depend on which call finished first.
2. One deadline for the whole turn (`now + timeout`); each `get` waits only for the time left. A call past the
   deadline is cancelled (`cancel(true)` interrupts it) and becomes `error: timed out after N ms`.
3. Turn time is about the slowest call, capped by the timeout, instead of the sum.
   If the run thread is interrupted while waiting, cancel every pending call, restore the interrupt flag and
   stop the run (don't ask the model again).
4. Only run calls in parallel when they are independent (reads). Calls that change state, or a call that
   needs another's result, should run in order; the model already sequences dependent calls across turns.

## More follow-ups to be ready for
- Context limit: when the transcript nears the model's window, drop or summarise old tool results.
- Streaming: forward text deltas to the user while the turn is generated; tool calls arrive as partial JSON.
- Human approval: tools marked risky (send email, pay) wait for a person before running.
- Budget: cap total tool calls or tokens per run; cache identical read-only calls within a run.
- Retries: retry the model call on rate limits with exponential backoff and jitter; don't retry tool calls that
  are not idempotent.
