package toylang.fu1;

import java.util.*;

/** [FU1 NEW] Match concrete arguments against a signature with generics, then substitute into the return type. */
public class TypeInference {
    public static Node inferReturnType(Function function, List<Node> params) {
        if (params.size() != function.params.size()) return null;
        Map<String, Node> bound = new HashMap<>();                   // generic name -> the type it stands for
        for (int i = 0; i < params.size(); i++)
            if (!match(function.params.get(i), params.get(i), bound)) return null;
        return substitute(function.returnType, bound);
    }

    /** Can `pattern` (may contain generics) describe `concrete`, consistently with the bindings so far? */
    static boolean match(Node pattern, Node concrete, Map<String, Node> bound) {
        if (pattern.isTuple) {
            if (!concrete.isTuple || concrete.tuple.size() != pattern.tuple.size()) return false;
            for (int i = 0; i < pattern.tuple.size(); i++)
                if (!match(pattern.tuple.get(i), concrete.tuple.get(i), bound)) return false;
            return true;
        }
        if (isGeneric(pattern.value)) {                              // binds to anything, but always the same thing
            Node prev = bound.putIfAbsent(pattern.value, concrete);
            return prev == null || sameType(prev, concrete);
        }
        return !concrete.isTuple && pattern.value.equals(concrete.value);   // primitive: exact match
    }

    /** Structural equality: same leaf value, or tuples of the same length with equal children. */
    static boolean sameType(Node a, Node b) {
        if (a.isTuple != b.isTuple) return false;
        if (!a.isTuple) return a.value.equals(b.value);
        if (a.tuple.size() != b.tuple.size()) return false;
        for (int i = 0; i < a.tuple.size(); i++)
            if (!sameType(a.tuple.get(i), b.tuple.get(i))) return false;
        return true;
    }

    /** The return type with every bound generic replaced (an unbound one is left as it is). */
    static Node substitute(Node t, Map<String, Node> bound) {
        if (!t.isTuple) return bound.getOrDefault(t.value, t);          // only generics are keys in bound
        List<Node> kids = new ArrayList<>();
        for (Node c : t.tuple) kids.add(substitute(c, bound));
        return new Node(kids);
    }

    static boolean isGeneric(String v) { return v.matches("T\\d+"); }
}
