# ChatBot System

**Base:** a single channel. `sendMessage(name, text)` logs `"<name>: <text>"`, then every bot gets to react. `getMessages()` returns the log.
- **AwayBot:** `/away <reason>` → `AwayBot: <user> is away: <reason>`.
- **TacoBot:** `/givetaco @<recipient> [count]`, with count defaulting to 1 → `TacoBot: @<giver> gave @<recipient> N taco(s). @<recipient> now has M taco(s).`
- **MeetBot:** `/meet <target>`.
  - If the target is away, AwayBot's notice is posted first.
  - Then `MeetBot: Google Meet with @<sender>, and <target> starting at /abc-def-123` is posted.
  - Both users are then marked away with the reason `@<user> may be in a meeting right now`.

**FU1:** `createChannel(name)`, `sendMessage(channel, name, text)`, `getMessages(channel)`. Each channel keeps its own bot state.

## Design
- **Extensibility:** `Bot` has a single method, `onMessage(channel, user, text)`. Adding a bot means adding a class and registering it in `Channel`; the existing bots don't change.
- **Bots post into the channel.** Their lines go through `post` and are not re-dispatched, so a bot's output never triggers another bot.
- **MeetBot holds a reference to AwayBot.** That is how its "target is away" check reuses the same state and produces the same message format.
- **FU1 changes only `ChatApp`.** A `Channel` creates its own bots, so per-channel isolation comes for free. A message to an unknown channel is ignored, and an unknown channel returns `[]`.

## Ambiguities (choices made)
- A count of `1` is singular ("1 taco"), and everything else is plural.
- A new `/away` overwrites the old reason. Nothing clears away status, because the problem defines no "back" command.
