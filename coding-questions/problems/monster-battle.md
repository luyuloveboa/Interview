# Monster Team Battle

**Company tags:** `OpenAI`

Two teams of monsters fight turn by turn; return the full event log. Each round, team A's current monster attacks
team B's current monster; if the defender survives it counterattacks immediately. A monster with HP ≤ 0 dies and the
next living monster of its team steps in; when a team has no monsters left, the other team wins. Log lines:
`[ATTACK] A:x -> B:y | DMG=d | HP:before -> after`, `[DEATH] B:y defeated | NEXT=B:z` (or `NONE`), `[RESULT] WINNER=A`.

| Version | Damage rule |
|---|---|
| base | damage = attacker's `attack` |
| FU1 | types: ×2 if the defender's weaknesses contain the attacker's type; ÷2 (floor) if the attacker's weaknesses contain the defender's type |
| FU2 | each monster has several `Attack`s (damage, type, own weakness list); every hit uses the attack that does the most damage to the current opponent |

## base: plain attack values

### Thought process
1. This is a pure simulation — no clever algorithm; the work is getting the turn order and log format exactly right.
2. **State per team** (`BattleSimulator.Side`): a copy of HP in `long[] hp` (the input `Monster`s are not modified),
   and `active` = index of the first living monster. `skipDead()` advances `active` past dead monsters;
   `defeated()` = `active >= hp.length`; `nextLabel()` = `"B:Wolf"` or `"NONE"`.
3. **`hit(att, def, log)`**: `dmg = damage(att, def)`, `after = max(0, before - dmg)` (the log shows `HP:2 -> 0`,
   never negative), log `[ATTACK]`. If `after == 0`: `skipDead()`, log `[DEATH] ... NEXT=...`, and if the team is
   wiped out log `[RESULT] WINNER=<attacker>`. Returns whether the defender died.
4. **Main loop** (`simulateBattle`): A hits B; if B's monster died, there is **no counterattack** — end if B is
   defeated, otherwise start the next round (A again attacks first). Otherwise B counterattacks; end if that wiped A.
5. **`damage()` is where the versions differ**: base returns `att.current().attack`. (FU2 also passes the damage into
   `hit` instead of recomputing it, see below.)
6. **Edge cases:** HP and damage are `long` (FU1 doubling 10⁹ overflows `int`); a team with no living monsters at the
   start → immediate `[RESULT]` for the other team; if both current monsters would deal 0 damage the loop would never
   end, so the code logs `[RESULT] WINNER=NONE` (not in the problem — ask the interviewer).

### Example
Test `ex`: A = [Dragon(HP 10, atk 5)], B = [Goblin(HP 12, atk 3)].

| Round | Event | Dragon HP | Goblin HP | Log line |
|---|---|---|---|---|
| 1 | A hits | 10 | 12 → 7 | `[ATTACK] A:Dragon -> B:Goblin \| DMG=5 \| HP:12 -> 7` |
| 1 | B survives, counters | 10 → 7 | 7 | `[ATTACK] B:Goblin -> A:Dragon \| DMG=3 \| HP:10 -> 7` |
| 2 | A hits / B counters | 7 → 4 | 7 → 2 | `HP:7 -> 2`, `HP:7 -> 4` |
| 3 | A hits, Goblin dies | 4 | 2 → 0 | `[ATTACK] ... HP:2 -> 0`, `[DEATH] B:Goblin defeated \| NEXT=NONE`, `[RESULT] WINNER=A` |

No counterattack after the kill. With a second B monster (test "next monster steps in"), `NEXT=B:Wolf` and the next
round starts with A attacking Wolf.

### Complexity
n = total monsters in both teams, E = number of attacks in the battle (bounded by the log length; up to
ΣHP / min damage, e.g. 2·10⁴ in the long-battle test).
- Time: O(n + E) — each attack is O(1); `skipDead` moves `active` forward only, O(n) in total.
- Space: O(n) for the HP copies + O(E) for the output log (required by the problem).

## FU1: types and weaknesses

### Thought process
1. `Monster` gains `type` and `weakness` (stored as a `HashSet` for O(1) `contains`).
2. `damage()` → `multiplied(x.attack, x.type, x.weakness, y)`:
   - start with `d = base`; if `defender.weakness.contains(type)` → `d *= 2`;
   - if `weakAgainst.contains(defender.type)` → `d /= 2` (integer floor). Both may apply: ×2 then ÷2.
3. Multipliers are recomputed per hit, so they automatically follow whichever monster is currently active.
4. **Damage can become 0** (1 halved). In FU1 both sides cannot be 0 at once (given positive attack): one weakness
   list works in both directions — if A's hit on B is halved, A's weaknesses contain B's type, so B's hit on A is
   doubled. The `WINNER=NONE` guard stays for safety.

### Example
Test "attacker weak against defender": A = [Grass(HP 100, atk 7, type Grass, weak {Fire})],
B = [Fire(HP 4, atk 1, type Fire, weak {})].

| Hit | `multiplied` | DMG | Log |
|---|---|---|---|
| A→B | B weak to Grass? no; A weak to Fire? yes → 7 / 2 = 3 | 3 | `HP:4 -> 1` |
| B→A | A weak to Fire? yes → 1 × 2 = 2; B weak to Grass? no | 2 | `HP:100 -> 98` |
| A→B | same as before | 3 | `HP:1 -> 0`, `[DEATH] B:Fire defeated \| NEXT=NONE`, `[RESULT] WINNER=A` |

### Complexity
- Time: O(n + E) — `multiplied` is two O(1) HashSet lookups per hit.
- Space: O(n + Σ weakness-list sizes) for monsters/sets + O(E) log.

## FU2: several attacks, choose the best one

### Thought process
1. `Monster.attack` is replaced by `List<Attack> attacks`; each `Attack` has `damage`, `type`, and its own `weakness`
   set (types this attack is weak against). The monster's own `weakness` now only matters when it is the defender.
2. Damage for a hit = `max` over the attacker's attacks of `multiplied(at.damage, at.type, at.weakness, defender)`.
3. **Optimization:** the best attack depends only on the two **current** monsters, not on HP, and those change only
   when one dies. With up to 10⁴ attacks and a long fight, rescanning on every hit is wasteful, so `simulateBattle`
   keeps `ab` / `ba` (A's damage to B, B's to A), computes them at the start, and recomputes them only after a
   death. `hit(att, def, dmg, log)` takes the damage as a parameter. The loop body becomes
   `if (hit(a, b, ab, log) || hit(b, a, ba, log)) { if (a.defeated() || b.defeated()) return log; recompute; }`:
   `||` skips the counterattack when A's hit kills, which is exactly the turn rule. No cache structure, so no
   question of what to key it by.
4. **Stalemate is now possible:** attacks have their own weakness lists, so both sides can be reduced to 0
   (test "all attacks resisted to 0") → `[RESULT] WINNER=NONE` before any attack.

### Example
Test `ex`: A = [Chimera(HP 20, Normal, weak {}), attacks: (8, Water, weak {Electric}), (40, Grass, weak {Fire})];
B = [Flare(HP 18, Fire, weak {Water}), attack (5, Fire, weak {Water})].

| Chimera's attack | Flare weak to it? | Attack weak against Fire? | Damage |
|---|---|---|---|
| 8 Water | yes → 16 | no | 16 |
| 40 Grass | no | yes → 20 | **20** |

Best = 20 → `[ATTACK] A:Chimera -> B:Flare | DMG=20 | HP:18 -> 0`, `[DEATH] B:Flare defeated | NEXT=NONE`,
`[RESULT] WINNER=A`. The choice depends on the defender: in test "choice changes with the defender", Mage's
(10 Fire, 10 Water) picks Fire (20) against Grass-type Leaf (weak Fire) and Water (20) against Fire-type Ember
(weak Water); each pair is computed once, when it first meets, and reused until a monster dies.

### Complexity
a = max attacks per monster, P = distinct (attacker, defender) pairs met (≤ 2n, since each side's `active` only moves
forward, the current pair changes at most n times).
- Time: O(P · a + E) — each pair's best attack is computed once per meeting (O(a), both directions), then each
  hit uses the stored value, O(1). Recomputing on every hit would be O(E · a).
- Space: O(n · a) for the input + O(1) extra (two longs) + O(E) log.

## Talking points
- Keep the version-specific logic in one `damage()` method; turn order, death handling and logging are shared.
- Use `long` for HP and damage; clamp HP at 0 for the log.
- Ambiguities to ask about: both multipliers at once (code: ×2 then ÷2), zero damage / stalemate (code:
  `WINNER=NONE`), whether input objects may be mutated (code: copies HP).
- The log must contain every event, so a huge-HP / tiny-attack battle produces a huge log; that is inherent in the
  output and cannot be compressed. (If only the winner were needed, you could compute hits-to-kill per pair with
  `ceil(hp / dmg)` and skip the per-hit loop.)
- FU2 alternative: cache the best damage per pair in a map. Then the key matters: key by the `Monster` **objects**
  (`IdentityHashMap`), not names. In a mirror match both teams can have a monster called "X" with different attacks,
  and a name key would hand the second direction the first direction's damage (tested). Recomputing on death needs
  no key at all.
