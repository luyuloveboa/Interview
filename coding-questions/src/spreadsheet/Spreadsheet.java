import java.util.*;

/**
 * Spreadsheet with formula evaluation, cycle rejection, and cached values (follow-up API).
 *
 * Grid: columns A-Z, rows 1-100, all cells default to 0.0. A value is either a non-negative
 * numeric string or a formula "=<term><op><term>" with exactly two terms and one of
 * '+', '-', '*', '/'. Terms are cell references (e.g. A1) or non-negative numeric literals.
 */
public class Spreadsheet {
    public Spreadsheet() {}

    /**
     * Stores value in cell.
     * Returns true if the update succeeds. A formula is rejected (returns false, nothing
     * changes) if accepting it would create a circular dependency.
     */
    public boolean setCell(String cell, String value) {
        // TODO: implement
        throw new UnsupportedOperationException("TODO");
    }

    /** Returns the cached value of cell in O(1); 0.0 if the cell was never set. */
    public double getCell(String cell) {
        // TODO: implement
        throw new UnsupportedOperationException("TODO");
    }
}
