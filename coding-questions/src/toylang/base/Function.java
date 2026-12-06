package toylang.base;

import java.util.*;

public class Function {
    private final List<Node> params;
    private final Node returnType;

    public Function(List<Node> params, Node returnType) {
        this.params = params;
        this.returnType = returnType;
    }

    /** "[<param1>,<param2>,...] -> <returnType>" */
    @Override
    public String toString() {
        return new Node(params) + " -> " + returnType;               // the params print exactly like a tuple
    }
}
