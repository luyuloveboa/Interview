package spreadsheet.fu1;

import java.util.*;

/**
 * Spreadsheet, follow-up part (FU1): boolean setCell with cycle rejection,
 * cached O(1) getCell. Lives in src/spreadsheet/fu1/; the base version is
 * in src/spreadsheet/base/.
 *
 * Design:
 * - content: raw stored string per cell (literal or formula).
 * - cache: computed double per cell; getCell is a plain map lookup, O(1).
 * - dependsOn: cell -> cells its formula references; dependents is the reverse map.
 * - setCell on a formula first checks the cycle condition against the EXISTING graph:
 *   if any referenced cell can already reach `cell` via depends-on edges, adding the new
 *   edges would close a cycle, so the update is rejected and nothing changes.
 * - On success, old edges are removed, new edges added, and the changed cell plus all
 *   transitive dependents are recomputed. Recompute invalidates the affected cells'
 *   cache entries first, then compute() recurses through dependencies (memoized in the
 *   cache), so dependencies are always evaluated before their dependents; the graph is
 *   a DAG, so the recursion terminates.
 */
public class Spreadsheet {
    private final Map<String, String> content = new HashMap<>();
    private final Map<String, Double> cache = new HashMap<>();
    private final Map<String, Set<String>> dependsOn = new HashMap<>();
    private final Map<String, Set<String>> dependents = new HashMap<>();

    public Spreadsheet() {}

    public boolean setCell(String cell, String value) {
        if (!value.startsWith("=")) {
            removeEdges(cell);
            content.put(cell, value);
            refresh(cell);
            return true;
        }
        String[] parts = parseFormula(value); // [term1, op, term2]
        Set<String> refs = new HashSet<>();
        for (String term : new String[]{parts[0], parts[2]}) {
            if (isCellRef(term)) refs.add(term);
        }
        for (String ref : refs) {
            if (reaches(ref, cell)) return false; // would close a cycle; change nothing
        }
        removeEdges(cell);
        dependsOn.put(cell, refs);
        for (String ref : refs) dependents.computeIfAbsent(ref, k -> new HashSet<>()).add(cell);
        content.put(cell, value);
        refresh(cell);
        return true;
    }

    public double getCell(String cell) {
        return cache.getOrDefault(cell, 0.0); // O(1)
    }

    // Recompute `start` and every transitive dependent; afterwards the cache is fresh.
    private void refresh(String start) {
        Set<String> affected = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        affected.add(start);
        queue.add(start);
        while (!queue.isEmpty()) {
            String cur = queue.remove();
            for (String dep : dependents.getOrDefault(cur, Set.of())) {
                if (affected.add(dep)) queue.add(dep);
            }
        }
        for (String cell : affected) cache.remove(cell); // stale until recomputed
        for (String cell : affected) compute(cell);
    }

    // Value of cell, computing (and caching) it if needed. Recursion follows depends-on
    // edges, so a dependency is computed before anything that uses it.
    private double compute(String cell) {
        Double cached = cache.get(cell);
        if (cached != null) return cached;
        String c = content.get(cell);
        if (c == null) return 0.0; // never set
        double value;
        if (!c.startsWith("=")) {
            value = Double.parseDouble(c);
        } else {
            String[] parts = parseFormula(c);
            value = apply(parts[1].charAt(0), termValue(parts[0]), termValue(parts[2]));
        }
        cache.put(cell, value);
        return value;
    }

    private double termValue(String term) {
        if (isCellRef(term)) return compute(term);
        return Double.parseDouble(term);
    }

    private static double apply(char op, double a, double b) {
        switch (op) {
            case '+': return a + b;
            case '-': return a - b;
            case '*': return a * b;
            default: return a / b; // '/'; division by zero cannot occur per constraints
        }
    }

    // "=T1 op T2" -> [T1, op, T2]. Terms contain only letters, digits and '.',
    // so the operator is the first of + - * / after the '='.
    private static String[] parseFormula(String formula) {
        int op = 1;
        while ("+-*/".indexOf(formula.charAt(op)) < 0) op++;
        return new String[]{formula.substring(1, op), formula.substring(op, op + 1), formula.substring(op + 1)};
    }

    private static boolean isCellRef(String term) {
        return Character.isLetter(term.charAt(0));
    }

    // Can `from` reach `target` by following depends-on edges?
    private boolean reaches(String from, String target) {
        if (from.equals(target)) return true;
        ArrayDeque<String> stack = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        stack.push(from);
        seen.add(from);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            for (String next : dependsOn.getOrDefault(cur, Set.of())) {
                if (next.equals(target)) return true;
                if (seen.add(next)) stack.push(next);
            }
        }
        return false;
    }

    private void removeEdges(String cell) {
        Set<String> old = dependsOn.remove(cell);
        if (old == null) return;
        for (String dep : old) {
            Set<String> ds = dependents.get(dep);
            if (ds != null) ds.remove(cell);
        }
    }
}
