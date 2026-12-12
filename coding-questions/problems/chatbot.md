# ChatBot System

**Company tags:** `OpenAI`

A chat app logs user messages as `"<name>: <text>"`; after each message, every bot may react by posting its own
line into the log. `getMessages()` returns the log. Three bots react to slash commands:

- **AwayBot:** `/away <reason>` → `AwayBot: <user> is away: <reason>`.
- **TacoBot:** `/givetaco @<recipient> [count]` (count defaults to 1) →
  `TacoBot: @<giver> gave @<recipient> N taco(s). @<recipient> now has M taco(s).`
- **MeetBot:** `/meet <target>` → if the target is away, AwayBot's notice is posted first; then
  `MeetBot: Google Meet with @<sender>, and <target> starting at /abc-def-123`; then both users are marked away with
  the reason `@<user> may be in a meeting right now`.

| Version | Requirement |
|---|---|
| base | One channel: `sendMessage(name, text)`, `getMessages()`. |
| FU1 | Many channels: `createChannel(name)`, `sendMessage(channel, name, text)`, `getMessages(channel)`; every channel has its own bot state. |

## base: one channel, three bots

### Thought process
1. **Naive:** one big `if/else` on the command inside `sendMessage`. It works for three bots but every new bot edits
   the same method, and the bots' state (away reasons, taco totals) ends up as loose fields of the app.
2. **Observation:** each bot is "look at a message, maybe post, maybe update my own state". That is one interface:
   `Bot.onMessage(Channel channel, String user, String text)`.
3. **Design:**
   - `Channel` owns the log (`List<String> log`) and its bots (`List<Bot> bots`). Its constructor builds one
     `AwayBot`, one `TacoBot`, and one `MeetBot(away)` that holds a reference to that same `AwayBot`.
   - `Channel.sendMessage(user, text)` appends `"user: text"` **first**, then calls every bot's `onMessage` in
     registration order (Away, Taco, Meet).
   - Bots write through `Channel.post(line)`, which only appends. Bot lines are **not** re-dispatched, so a bot's
     output can never trigger another bot.
   - `AwayBot` keeps `Map<String, String> reason`. It only reacts to text starting with `"/away "`; it exposes
     `setAway`, `isAway`, `announce` so MeetBot can reuse the same state and the same message format.
   - `TacoBot` keeps `Map<String, Integer> tacos`. It splits on spaces, drops the `@` from `parts[1]`, reads
     `parts[2]` as the count if present, and updates with `tacos.merge(to, count, Integer::sum)`. `tacos(n)` prints
     `"1 taco"` for 1 and `"n tacos"` otherwise.
   - `MeetBot` reads the target after `"/meet "`; if `away.isAway(target)` it calls `away.announce` first, posts
     the meeting line, then `away.setAway` for the sender and the target.
   - `ChatApp` just wraps one `Channel`. `getMessages` returns a copy of the log.
4. **Edge cases / choices:**
   - A command must be at the start of the text: `"hi /away not a command"` triggers nothing.
   - Count `1` is singular ("1 taco"); everything else is plural.
   - A new `/away` overwrites the old reason. Nothing clears away status, because the problem defines no "back"
     command; a meeting also overwrites the reason.
   - The sender of `/meet` is not checked for away status; only the target's notice is posted.

### Example
The problem's example (test `ex`). Log after each input:

| Input | Lines appended | Bot state after |
|---|---|---|
| Alice: Hello / Bob: Hi / Alice: Nice job… | the 3 user lines | – |
| Cindy: `/givetaco @justin` | `Cindy: /givetaco @justin`, `TacoBot: @Cindy gave @justin 1 taco. @justin now has 1 taco.` | tacos = {justin: 1} |
| Bob: `/givetaco @justin 2` | user line, `TacoBot: @Bob gave @justin 2 tacos. @justin now has 3 tacos.` | tacos = {justin: 3} |
| Alice: Bob let's meet | user line | – |
| Bob: `/meet Alice` | user line, `MeetBot: Google Meet with @Bob, and Alice starting at /abc-def-123` (Alice not away, no notice) | away = {Bob: "@Bob may be…", Alice: "@Alice may be…"} |
| David: `/away out for lunch` | user line, `AwayBot: David is away: out for lunch` | away += {David: "out for lunch"} |
| Emily: Anyone around? | user line | – |
| Frank: `/meet David` | user line, `AwayBot: David is away: out for lunch`, `MeetBot: Google Meet with @Frank, and David starting at /abc-def-123` | away: Frank, David → meeting reason |

The final log has 16 lines, exactly `EXPECTED_GENERAL` in the test. Note the order in the last row: the user line is
logged first, then MeetBot posts AwayBot's notice, then its own line.

### Complexity
- Time: `sendMessage` is O(B + L) where B = number of bots (3) and L = message length (string building, `split`,
  hash lookups). `getMessages` is O(M), M = number of log lines (it copies the list).
- Space: O(total characters in the log + U), U = number of distinct users with away/taco state.

## FU1: many channels with isolated state

### Thought process
1. **What changes:** the same bots, but taco totals and away status must not leak between channels.
2. **Observation:** in base, a `Channel` already creates its own bot instances, so all bot state is per channel by
   construction. Only `ChatApp` changes; `Bot`, `Channel` and the three bots are identical copies.
3. **Design:** `ChatApp` holds `Map<String, Channel> channels`.
   - `createChannel(name)`: `channels.putIfAbsent(name, new Channel())`, so creating twice keeps the history.
   - `sendMessage(channel, name, text)`: look up the channel; a message to a channel that was never created is
     **ignored** (it is not buffered: creating the channel later still shows an empty log).
   - `getMessages(channel)`: a copy of that channel's log, or an empty list for an unknown channel.
4. **Extensibility:** adding a bot = one new class implementing `Bot` + one `bots.add(...)` line in `Channel`.

### Example
Channels `general` and `dev`. Send the whole base example to `general`, then `dev: Alice: /givetaco @justin 2`.

| Channel | tacos map | Last lines |
|---|---|---|
| general | {justin: 3} | the 16 lines above |
| dev | {justin: 2} | `Alice: /givetaco @justin 2`, `TacoBot: @Alice gave @justin 2 tacos. @justin now has 2 tacos.` |

justin has 2 in `dev`, not 5, because `dev`'s `TacoBot` is a separate instance. Likewise, `x: D: /away lunch`
followed by `y: F: /meet D` posts no AwayBot notice in `y`.

### Complexity
- Time: `createChannel`, `sendMessage` add an O(1) average hash lookup on the channel name (plus O(length of the name)
  for hashing); otherwise as in base. `getMessages(channel)` is O(M_c), M_c = lines in that channel.
- Space: O(C + total log characters + Σ users per channel), C = number of channels (each holds 3 bot objects).

## Talking points
- **Open/closed:** new bot = new class; nothing else changes. The `Bot` interface is the extension point, and the
  test plugs a `PingBot` lambda into a `Channel` to show it.
- **Bots post, they don't send:** `post` vs `sendMessage` prevents bot-to-bot loops. If bots should be able to react to
  each other, you'd need a queue plus a guard against cycles.
- **Bot collaboration:** MeetBot holds a reference to its channel's AwayBot instead of duplicating away state.
  Alternative: a shared per-channel `UserStatus` service injected into both bots.
- **Why per-channel instances:** state isolation comes for free from object ownership; no `Map<channel, Map<user, …>>`
  keyed state inside each bot.
- **Robustness not handled (problem guarantees well-formed input):** `/givetaco` without `@`, a non-numeric count
  (`Integer.parseInt` throws), negative counts, `/away` with no reason (`"/away"` without the trailing space is
  ignored). Mention input validation if asked.
- `putIfAbsent(name, new Channel())` constructs a throwaway `Channel` when the name exists; `computeIfAbsent` avoids
  that.
