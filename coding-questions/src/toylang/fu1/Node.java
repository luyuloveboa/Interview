package toylang.fu1;

import java.util.*;

/** A primitive ("int"), a generic ("T1"), or a tuple of child nodes. */
public class Node {
    // [FU1] package-private (not private) so TypeInference can read them.
    final String value;                                    // for primitive or generic types
    final List<Node> tuple;                                 // for tuple types
    final boolean isTuple;

    public Node(String value) {
        this.value = value;
        this.tuple = null;
        this.isTuple = false;
    }

    public Node(List<Node> tuple) {
        this.value = null;
        this.tuple = tuple;
        this.isTuple = true;
    }

    /** "int", "T2", or "[int,T1,[char]]" (no spaces, recursive). */
    @Override
    public String toString() {
        if (!isTuple) return value;
        StringJoiner sj = new StringJoiner(",", "[", "]");
        for (Node child : tuple) sj.add(child.toString());
        return sj.toString();
    }

    /** Test helper for building nodes: a String is a leaf, a List is a tuple. */
    public static Node of(Object o) {
        if (o instanceof String) return new Node((String) o);
        List<Node> kids = new ArrayList<>();
        for (Object x : (List<?>) o) kids.add(of(x));
        return new Node(kids);
    }
}
