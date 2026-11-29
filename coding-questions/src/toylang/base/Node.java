package toylang.base;

import java.util.*;

/** A primitive ("int"), a generic ("T1"), or a tuple of child nodes. */
public class Node {
    public final String value;                                       // null for a tuple
    public final List<Node> children;                                // null for a primitive / generic

    public Node(String value) { this.value = value; this.children = null; }

    public Node(List<Node> children) { this.value = null; this.children = children; }

    public boolean isTuple() { return children != null; }

    /** "int", "T2", or "[int,T1,[char]]" (no spaces, recursive). */
    @Override public String toString() {
        if (!isTuple()) return value;
        StringJoiner sj = new StringJoiner(",", "[", "]");
        for (Node c : children) sj.add(c.toString());
        return sj.toString();
    }

    /** Convenience for building nodes: a String is a leaf, a List is a tuple. */
    public static Node of(Object o) {
        if (o instanceof String) return new Node((String) o);
        List<Node> kids = new ArrayList<>();
        for (Object x : (List<?>) o) kids.add(of(x));
        return new Node(kids);
    }
}
