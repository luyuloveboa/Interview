# Toy Language Grammar

**Base:** a `Node` is a primitive (`int`, `char`, `float`, …), a generic (`T<digit>`), or a tuple of nodes.
- `toString` gives `int` or `[int,T1,[char]]`, with no spaces.
- `Function.toString` gives `[p1,p2] -> ret`.

**FU1:** `inferReturnType(function, params)`. It matches the concrete arguments against the signature and returns the return type with generics substituted. It returns `null` on any mismatch.

## Solution
- **Matching is a recursive `match(pattern, concrete, bindings)`:**
  - A tuple needs a tuple of the same length, and matches child by child.
  - A generic binds to anything, including a tuple. If it was already bound, the new value must have the same `toString`, which gives structural equality.
  - A primitive must match exactly. A tuple never equals a primitive.
- **Then `substitute` the return type.** A generic that appears only in the return type stays as a generic.
- `Function.toString` reuses tuple printing: `new Node(params) + " -> " + ret`.

**Complexity:** O(total size of the signature and arguments), with string compares for repeated generics.
