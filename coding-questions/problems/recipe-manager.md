# Design Recipe Management System

**Company tags:** `Anthropic`

An in-memory recipe store (`RecipeManager`). Each recipe has a name, a list of ingredients and a list of steps.
Names are unique **case-insensitively**; ids are `recipe1`, `recipe2`, ... and are never reused after a delete.
`getRecipe` returns `[name, "ing1,ing2,...", "step1,step2,..."]`, or an empty list if the id does not exist.

| Version | Requirement |
|---|---|
| base | `addRecipe`, `getRecipe`, `updateRecipe`, `deleteRecipe` |
| FU1 | `searchRecipesByIngredient` (whole-string, case-insensitive match), `listRecipes("ingredient_count" / "name")` |
| FU2 | `addUser`, `editRecipe(userId, ...)`: any registered user may edit any recipe |
| FU3 | `versionRecipe` (edit history), `rollbackRecipe(id, version)`: restore a version and record it as a new version |

## base: CRUD with case-insensitive unique names

### Thought process
1. Naive: keep a list of recipes and scan it for every name check. That makes `addRecipe` / `updateRecipe` O(R).
2. Observation: the only cross-recipe rule is "names are unique ignoring case", so a second index keyed by the
   lower-cased name gives O(1) duplicate checks.
3. Design:
   - `Map<String, Recipe> recipes` (id -> recipe) and `Map<String, String> idByName` (lower-case name -> id).
     `lower()` uses `toLowerCase(Locale.ROOT)` so the result does not depend on the machine locale.
   - `int created` counts every recipe ever created; `addRecipe` returns `"recipe" + (++created)`, so ids are never reused.
   - `addRecipe`: return `""` if `idByName` already has the lower-cased name; otherwise create, then `set()`.
   - `updateRecipe` delegates to a private `apply()`: the new name may clash **only with the recipe itself**
     (`owner == null || owner.equals(recipeId)`), which also allows renaming `Spaghetti` -> `spaghetti`.
     On success remove the old name key, then `set()` puts the new one.
   - `deleteRecipe`: remove from `recipes` and remove its name from `idByName`, so the name is free again.
   - `set()` stores `new ArrayList<>(...)` copies: if the caller later mutates its own list, the stored recipe is unaffected.
4. Edge cases: missing id -> `getRecipe` returns `List.of()`, `updateRecipe`/`deleteRecipe` return false;
   a failed update changes nothing (the check happens before any mutation).

### Example
Test "edge" stream:

| Call | Result | `idByName` after |
|---|---|---|
| `addRecipe("Pasta", [a], [b])` | `recipe1` | pasta->1 |
| `addRecipe("Soup", [c], [d])` | `recipe2` | pasta->1, soup->2 |
| `updateRecipe("recipe2", "PASTA", ...)` | false (owner of `pasta` is recipe1) | unchanged |
| `getRecipe("recipe2")` | `[Soup, c, d]` | |
| `updateRecipe("recipe1", "Spaghetti", [a], [b])` | true | spaghetti->1, soup->2 |
| `addRecipe("pasta", [e], [f])` | `recipe3` (old name is free) | + pasta->3 |
| `deleteRecipe("recipe2")` | true | soup removed |
| `addRecipe("soup", [g], [h])` | `recipe4` (id 2 not reused, name reusable) | + soup->4 |
| `deleteRecipe("recipe99")` | false | |

### Complexity
Let L = name length, I = number of ingredients, S = number of steps of the recipe involved, R = number of recipes.
- Time: `addRecipe` / `updateRecipe` O(L + I + S) (hash the lower-cased name, copy the lists); `getRecipe` O(I + S)
  for the joins; `deleteRecipe` O(L).
- Space: O(total size of all stored recipes) for `recipes` plus O(R · L) for `idByName`.

## FU1: search by ingredient and list sorted

### Thought process
1. With no index, the straightforward approach is to scan all recipes per query and sort the result; that is what the code does.
2. `searchRecipesByIngredient(ingredient)`: for each recipe, check if any ingredient `equalsIgnoreCase` the query
   (whole string, so `"salt"` does not match `"sea salt"`); `break` after the first hit so a recipe is added once.
   Sort with `BY_COUNT`.
3. `listRecipes(sortBy)`: all ids, sorted by `BY_COUNT` if `sortBy` is `"ingredient_count"`, otherwise (`"name"` or anything else) `BY_NAME`.
4. Ties go by id, i.e. creation order (`recipe2` before `recipe10`). `recipes` is a `LinkedHashMap`, and ids are
   only ever created in increasing order, so iteration order already is id order. `List.sort` is stable, so the
   comparators need no id tie-break:
   - `BY_COUNT` = ingredient count ascending.
   - `BY_NAME` = the original (case-sensitive) name in `String.compareTo` order, so `'Z' < 'a'`.
5. Queries always read the current state, so updates and deletes are reflected automatically.

### Example
Test "ex":

| id | name | ingredients | count |
|---|---|---|---|
| recipe1 | Pasta | noodles, sauce, salt | 3 |
| recipe2 | Salad | lettuce, sauce | 2 |
| recipe3 | Noodle Soup | noodles, broth, salt, onion | 4 |

- `searchRecipesByIngredient("noodles")`: matches recipe1 (3), recipe3 (4) -> `[recipe1, recipe3]`.
- `listRecipes("ingredient_count")`: 2, 3, 4 -> `[recipe2, recipe1, recipe3]`.
- `listRecipes("name")`: "Noodle Soup" < "Pasta" < "Salad" -> `[recipe3, recipe1, recipe2]`; `"invalid"` gives the same.

Edge test: `apple pie [Salt, apple]` and `Zebra cake [sea salt]`: `search("SALT")` -> `[recipe1]` only;
`listRecipes("name")` -> `[recipe2, recipe1]` because `'Z'` (90) < `'a'` (97).

### Complexity
Let R = number of recipes, N = total number of ingredients over all recipes, m = number of matches, L = max name length.
- Time: `searchRecipesByIngredient` O(N · c + m log m) where c = ingredient string length; `listRecipes` O(R log R)
  comparisons, each O(1) for counts or O(L) for names -> O(R log R · L). Other operations unchanged.
- Space: O(R) for the result list (plus O(R) sort buffer); no new persistent state.

## FU2: registered users can edit any recipe

### Thought process
1. No ownership is needed: the rule is only "the caller must be registered".
2. Add `Set<String> users` (case-sensitive ids). `addUser` = `users.add(userId)`, which returns false if already present.
3. `editRecipe(userId, ...)` = `users.contains(userId) && apply(...)` — exactly the same rename rules as `updateRecipe`.
   `updateRecipe` still needs no user.

### Example
Test "edge":

| Call | Result | Why |
|---|---|---|
| `addUser("Alice")`, `addUser("alice")` | true, true | ids are case-sensitive |
| `addRecipe("A")`, `addRecipe("B")` | recipe1, recipe2 | |
| `editRecipe("alice", "recipe9", ...)` | false | missing recipe |
| `editRecipe("alice", "recipe2", "a", ...)` | false | `a` belongs to recipe1 |
| `editRecipe("Alice", "recipe1", "a", [new], [new])` | true | own name, other case |
| `editRecipe("ALICE", "recipe1", "Z", ...)` | false | `ALICE` not registered |
| `updateRecipe("recipe2", "BB", ...)` | true | no user needed |
| `listRecipes("name")` | `[recipe2, recipe1]` | "BB" < "a" |

### Complexity
Let U = length of the user id.
- Time: `addUser` O(U); `editRecipe` O(U) + cost of `apply` = O(U + L + I + S). Other operations unchanged.
- Space: O(total length of user ids) for `users`.

## FU3: version history and rollback

### Thought process
1. Every successful content change (`updateRecipe`, `editRecipe`, `rollbackRecipe`) appends a version;
   `addRecipe` does **not** create a version, and failed changes create none.
2. Give `apply()` an extra `editor` argument (`"system"` for `updateRecipe`, the `userId` for `editRecipe`,
   `"rollback"` for rollback). After a successful `set()`, append `new Version(r, editor)` to `r.history`.
3. `Version` stores name, ingredients, steps, editor as **objects**. It shares the list references with the recipe,
   which is safe because `set()` always installs fresh copies and never mutates a list in place.
4. `versionRecipe(id)` formats `"<i>:<name>:<ingredients>:<steps>:<editor>"`, oldest first (1-based).
5. `rollbackRecipe(id, v)`: validate `1 <= v <= history.size()`, then call `apply(id, v.name, v.ingredients, v.steps, "rollback")`.
   Reusing `apply` means the name-clash check and appending a new version come for free.
6. Pitfalls handled:
   - Do not rebuild a version by splitting the formatted string: a name like `"Soup: v2"` contains `:` (tested).
   - History lives inside `Recipe`, so deleting a recipe deletes its history: `versionRecipe` returns `[]` afterwards.
   - A rollback can fail if another recipe has since taken that version's name; then nothing is recorded.

### Example
Test "ex":

| Call | Result | history after |
|---|---|---|
| `addRecipe("Pasta", [noodles, sauce], [boil, mix])` | recipe1 | (empty) |
| `addUser("alice")` | true | |
| `editRecipe("alice", "recipe1", "Spaghetti", [noodles, tomato], [boil, toss])` | true | 1: Spaghetti / alice |
| `updateRecipe("recipe1", "Linguine", [flat noodles, pesto], [boil, toss, season])` | true | 2: Linguine / system |
| `rollbackRecipe("recipe1", 1)` | true | 3: Spaghetti / rollback |
| `rollbackRecipe("recipe1", 99)` | false | unchanged |

Final `versionRecipe("recipe1")`:
```
1:Spaghetti:noodles,tomato:boil,toss:alice
2:Linguine:flat noodles,pesto:boil,toss,season:system
3:Spaghetti:noodles,tomato:boil,toss:rollback
```
Edge stream: recipe1 history `[1:A2, 2:C]`; recipe2 then renames itself to `A2`; `rollbackRecipe(recipe1, 1)` -> false
(name taken) and no entry is added; `rollbackRecipe(recipe1, 2)` -> true (its own name `C`).

### Complexity
Let H = number of versions of a recipe, I/S = ingredient/step counts.
- Time: `updateRecipe` / `editRecipe` / `rollbackRecipe` O(L + I + S) (one extra O(1) append);
  `versionRecipe` O(H · (L + I + S)) to format. Others unchanged.
- Space: O(sum over all versions of (L + I + S)) for the history — each version keeps its own copy of the lists.

## Talking points
- Every search/list scans all recipes. With many queries, maintain an inverted index `Map<lower ingredient, Set<id>>`
  and two `TreeSet`s ordered by the two sort keys (search becomes O(m log m), list O(R)); the cost is keeping them
  in sync on every add/update/delete/rollback.
- Id tie-break for free: a `LinkedHashMap` plus a stable sort keeps creation order. Comparing ids as strings would
  put `recipe10` before `recipe2`; if ids could be reused or imported, parse the number (or store a creation
  counter in `Recipe`) and add it as an explicit `thenComparing`.
- Failed update/edit/rollback create no version; `addRecipe` is not version 1 (matches the spec's example).
- Sharing immutable-by-convention lists between `Recipe` and `Version` avoids copying; if lists could be mutated
  in place you would need defensive copies or `List.copyOf`.
- Case rules: names case-insensitive, user ids case-sensitive, ingredient search case-insensitive but whole-string,
  name sort case-sensitive. Worth confirming with the interviewer.
