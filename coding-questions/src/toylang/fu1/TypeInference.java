package toylang.fu1;

import java.util.*;

/** [FU1 NEW] Match concrete arguments against a signature with generics, then substitute into the return type. */
public class TypeInference {
    public static Node inferReturnType(Function function, List<Node> params) {
        if (params.size() != function.params.size()) return null;
        Map<String, String> bound = new HashMap<>();                 // generic -> its type, as text (structural equality)
        Map<String, Node> boundNode = new HashMap<>();
        for (int i = 0; i < params.size(); i++)
            if (!match(function.params.get(i), params.get(i), bound, boundNode)) return null;
        return substitute(function.returnType, boundNode);
    }

    /** Can `pattern` (may contain generics) describe `concrete`, consistently with the bindings so far? */
    static boolean match(Node pattern, Node concrete, Map<String, String> bound, Map<String, Node> boundNode) {
        if (pattern.isTuple()) {
            if (!concrete.isTuple() || concrete.children.size() != pattern.children.size()) return false;
            for (int i = 0; i < pattern.children.size(); i++)
                if (!match(pattern.children.get(i), concrete.children.get(i), bound, boundNode)) return false;
            return true;
        }
        if (isGeneric(pattern.value)) {                              // binds to anything, but always the same thing
            String prev = bound.putIfAbsent(pattern.value, concrete.toString());
            if (prev == null) boundNode.put(pattern.value, concrete);
            return prev == null || prev.equals(concrete.toString());
        }
        return !concrete.isTuple() && pattern.value.equals(concrete.value);   // primitive: exact match
    }

    /** The return type with every bound generic replaced (an unbound one is left as it is). */
    static Node substitute(Node t, Map<String, Node> boundNode) {
        if (!t.isTuple()) return isGeneric(t.value) && boundNode.containsKey(t.value) ? boundNode.get(t.value) : t;
        List<Node> kids = new ArrayList<>();
        for (Node c : t.children) kids.add(substitute(c, boundNode));
        return new Node(kids);
    }

    static boolean isGeneric(String v) { return v.matches("T\\d+"); }
}
