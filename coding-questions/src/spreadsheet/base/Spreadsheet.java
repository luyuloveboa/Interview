package spreadsheet.base;

import java.util.*;

/**
 * Spreadsheet, base part (Part 1): a cell holds a literal or a formula
 * "=<term><op><term>" with exactly two terms and one operator (+, -, *, /).
 *
 * getCell evaluates on demand: values computed during one call are memoized
 * within that call only, so a diamond dependency (C1 reached through both
 * D1 and E1) is evaluated once per call — and never persist, so a later
 * setCell is always reflected by the next call. Inputs are guaranteed
 * acyclic, so no cycle detection is needed here. Unset cells read as 0.0.
 */
public class Spreadsheet {
    private final Map<String, String> content = new HashMap<>();

    public Spreadsheet() {}

    public void setCell(String cell, String value) {
        content.put(cell, value);
    }

    public double getCell(String cell) {
        return eval(cell, new HashMap<>()); // fresh memo per call: nothing persists
    }

    // Value of cell, memoizing within this one getCell call.
    private double eval(String cell, Map<String, Double> memo) {
        Double cached = memo.get(cell);
        if (cached != null) return cached;
        String c = content.get(cell);
        double value;
        if (c == null) {
            value = 0.0; // never set
        } else if (!c.startsWith("=")) {
            value = Double.parseDouble(c);
        } else {
            String[] parts = parseFormula(c);
            value = apply(parts[1].charAt(0), termValue(parts[0], memo), termValue(parts[2], memo));
        }
        memo.put(cell, value);
        return value;
    }

    private double termValue(String term, Map<String, Double> memo) {
        if (isCellRef(term)) return eval(term, memo);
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
}
