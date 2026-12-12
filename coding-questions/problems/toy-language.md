# Toy Language Grammar

**Company tags:** `OpenAI`

A type `Node` is a primitive (`int`, `char`, `float`, `str`, …), a generic (`T` followed by digits, e.g. `T1`), or a
tuple of nodes (possibly empty, possibly nested). A `Function` has a list of parameter types and a return type.
Print types and signatures as strings; then (FU1) infer a function's concrete return type from concrete arguments.

The starter code's `Node` has three fields: `value` (the primitive/generic name), `tuple` (`List<Node>`, the
children) and the boolean `isTuple`. Constructors: `new Node(String value)` and `new Node(List<Node> tuple)`.

| Version | Requirement |
|---|---|
| base | `Node.toString()` → `int` / `T2` / `[int,T1,[char]]` (no spaces); `Function.toString()` → `[p1,p2] -> ret`. |
| FU1 | `TypeInference.inferReturnType(function, params)`: match concrete arguments against the signature, bind generics, return the return type with generics substituted; `null` on any mismatch. |

## base: toString

### Thought process
1. The grammar is recursive (a tuple contains nodes), so the printer is recursive: a leaf prints `value`; a tuple
   prints `[` + children joined by `,` + `]`.
2. `Node.toString()`: `if (!isTuple) return value;` otherwise a `StringJoiner(",", "[", "]")` over
   `child.toString()` for each child in `tuple`. Fields are `private final` in base (nothing else needs them).
3. **Reuse for functions:** the parameter list prints exactly like a tuple, so `Function.toString()` is
   `new Node(params) + " -> " + returnType`; no second printer.
4. **Edge cases:** the empty tuple prints `[]` (StringJoiner still emits prefix and suffix); a function with no
   params prints `[] -> int`; a one-element tuple prints `[int]`, distinct from `int`; 1000-deep nesting works
   (recursion depth 1000 is fine on the default stack).
5. `Node.of(Object)` is only a test helper: a `String` becomes a leaf, a `List` becomes a tuple.

### Example
`Function([int, T1, [int, T2]], T1)` (test `ex3`):

| Call | Returns |
|---|---|
| `Node("int").toString()` | `int` |
| `Node("T1").toString()` | `T1` |
| `Node([int, T2]).toString()` → children `int`, `T2` | `[int,T2]` |
| `new Node(params).toString()` → children `int`, `T1`, `[int,T2]` | `[int,T1,[int,T2]]` |
| `+ " -> " + returnType` | `[int,T1,[int,T2]] -> T1` |

### Complexity
- Time: O(n · d), n = number of nodes, d = nesting depth: each level builds its own string and copies its children's
  strings into it, so a character is copied once per enclosing level. For flat or shallow types this is O(n).
- Space: O(n · d) for the intermediate strings in the worst case (O(output) at the end), plus O(d) recursion stack.

## FU1: infer the return type

### Thought process
1. **What changes:** given `[T1, T2, int, T1] -> [T1, T2]` and arguments `int, char, int, int`, return
   `[int,char]`. A generic can bind to anything, including a tuple; the same generic must bind to the same type
   everywhere; primitives and tuple shapes must match exactly.
2. **Field access:** `TypeInference` lives in the same package and reads `Node.value`, `Node.tuple`, `Node.isTuple`
   and `Function.params`, `Function.returnType`, so in FU1 those fields are package-private instead of private (the
   only change to `Node`/`Function`).
3. **Algorithm** (`TypeInference.inferReturnType`):
   - If the argument count differs from `function.params.size()`, return `null`.
   - Walk each (pattern, concrete) pair with the recursive `match(pattern, concrete, bound)`, where
     `bound` is one `Map<String, Node>` (generic name -> the type it stands for):
     - **pattern is a tuple:** concrete must be a tuple of the same length; match child by child.
     - **pattern is a generic** (`isGeneric`: `value.matches("T\\d+")`): `bound.putIfAbsent(name, concrete)`.
       First occurrence -> bound. Later occurrence -> `sameType(prev, concrete)` must hold: a recursive
       **structural equality** (same leaf value, or tuples of the same length with equal children). One map is enough:
       the stored `Node` serves both for the consistency check and for `substitute`.
     - **pattern is a primitive:** concrete must be a non-tuple with the same `value`.
   - Any `false` → return `null`.
   - `substitute(returnType, bound)` rebuilds the return type: a leaf is `bound.getOrDefault(value, leaf)` (only
     generics are keys, so primitives and unbound generics come back as is), tuples are rebuilt with substituted
     children.
4. **Edge cases:**
   - A generic that appears only in the return type (`[int] -> [T9,int]`) is unbound and stays a generic: `[T9,int]`.
   - Tuple vs primitive (either direction) → `null`; tuple arity mismatch → `null`; empty tuple matches empty tuple.
   - Generic bound to two different tuple shapes (`[int,char]` vs `[int,[char]]`) → `null`.
   - Inputs are never modified: `substitute` builds new tuple nodes (bound nodes and unchanged leaves are shared,
     which is safe because nothing mutates nodes).

### Example
Signature `[int, T1, [T2, int]] -> T1`, arguments `int, [int,str], [float,int]` (test `ex2`):

| Step | pattern | concrete | Action | `bound` after |
|---|---|---|---|---|
| 1 | `int` | `int` | primitive, equal | {} |
| 2 | `T1` | `[int,str]` | first T1: bind | {T1: [int,str]} |
| 3 | `[T2,int]` | `[float,int]` | tuple, both size 2: recurse | |
| 3a | `T2` | `float` | first T2: bind | {T1: [int,str], T2: float} |
| 3b | `int` | `int` | primitive, equal | same |

`substitute(T1)` → `bound[T1]` → result `[int,str]`.

Mismatch case (test `ex3`): `[T1, T2, int, T1] -> [T1,T2]` with `int, int, int, char`: T1 binds `int`, T2 binds
`int`, `int = int`, then T1 again: `sameType(int, char)` is false → `null`.

### Complexity
- Time: O(P + A + R), P = nodes in the parameter patterns, A = nodes in the arguments, R = nodes in the return
  type. Each pattern node is visited once; a repeated generic runs `sameType` over its matched argument subtree (it
  stops at the smaller tree), and the subtrees matched by different pattern positions are disjoint. `isGeneric` runs
  a regex per leaf, O(name length).
- Space: O(G) for `bound`, G = distinct generics (it stores references to argument nodes, no copies), O(R) for the
  new return tree, O(d) recursion stack, d = nesting depth.

## Talking points
- **One map, structural equality:** an earlier version kept two maps, the binding as text (`toString()`) for the
  consistency check and as a `Node` for `substitute`. Comparing with a recursive `sameType` makes the text map
  unnecessary and avoids re-printing subtrees (O(size · depth) each). Comparing `toString()` also works, because the
  printed form is canonical; implementing `equals`/`hashCode` on `Node` is the OO version of `sameType`.
- **Faster printing:** pass one `StringBuilder` down the recursion to make `toString` O(n) instead of O(n · d).
- **This is one-way unification (pattern matching):** generics appear only in the signature. If arguments could also
  contain generics, you'd need full unification with a union-find of type variables and an occurs check.
- **Generic detection:** the code treats `T` + digits as generic (`T\d+`); a bare `T` or `Tx` is a primitive.
  Clarify the rule with the interviewer. Precompile the regex (`Pattern`) or check by hand if performance matters.
- **Deep nesting:** recursion depth equals nesting depth; for adversarially deep types switch to an explicit stack.
