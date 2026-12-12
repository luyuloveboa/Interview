# Notification Sender

**Company tags:** `OpenAI`

Source: OpenAI technical screen, reported Dec 5, 2026

A user may receive at most 10 notifications and at most 3 per promotion in any trailing window `(T - 86400, T]`. Process `send` (accept or reject; rejected sends never count) and `get` (accepted notifications in the window, oldest first). Timestamps are nondecreasing.

| Version | Requirement                                                                                                                                       |
|---------|---------------------------------------------------------------------------------------------------------------------------------------------------|
| base    | The prompt as given: one daily window, 10 per user, 3 per promotion                                                                               |
| FU1     | Configurable rules: several windows at once (e.g. 10 a day and 2 an hour) and per-promotion overrides (a launch may send 5, a paused promotion 0) |
| FU2     | Many request threads and many users: no over-send under races, no global clock, memory bounded by active users                                    |

FU1 and FU2 are our own follow-ups; the reported round had none.

## base

Per user: a FIFO of accepted records still inside the window and a count per promotion. Each operation evicts records with `t <= T - 86400` first. Every record is added and evicted once, so send is amortized O(1) and get is O(result). Memory O(records in window).

## FU1

A rule is (window, total cap, default per-promotion cap, overrides). Each rule has its own FIFO and counts per user. A send must pass every rule; it is recorded in all of them or in none. O(R) per send for R rules. `get` reads the longest window.

## FU2

All work for one user runs inside `ConcurrentHashMap.compute` on that user's key, so two sends for the same user cannot both see "2 of 3". Different users run in parallel. Each user has its own clock (largest timestamp seen); a late operation is evaluated and recorded at that clock, so the recorded history always satisfies every cap. A late `get` likewise returns the window as of the clock. A user left with empty windows is removed in the same call, and `sweep(now)` drops users that went quiet. A dropped user's clock is kept in one global watermark (and `sweep` moves each clock to `now`), so a late send can never land inside a window that was already evicted.

## Code

Each version is complete on its own: `src/notificationsender/{base,fu1,fu2}/NotificationSender.java`, tests in `test/notificationsender/`.
