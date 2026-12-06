package toylang.fu1;

import java.util.*;

public class Function {
    // [FU1] package-private (not private) so TypeInference can read them.
    final List<Node> params;
    final Node returnType;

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
