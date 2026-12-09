package spreadsheet;

import spreadsheet.base.Spreadsheet;
import testutil.Check;

/**
 * Tests for the Spreadsheet base API (void setCell, getCell evaluates formulas
 * on demand). The worked example from the statement is reproduced verbatim;
 * setCell returns nothing here, so only getCell results are checked.
 */
public class SpreadsheetBaseTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        baseExample();
        corners();
    }

    static void baseExample() {
        Check.section("Spreadsheet base: base example (Example 1)");
        Spreadsheet s = new Spreadsheet();
        s.setCell("B1", "3");
        s.setCell("C1", "=B1+B1");
        s.setCell("D1", "=C1+B1");
        s.setCell("E1", "=C1*B1");
        s.setCell("F1", "=D1+E1");
        Check.eq("get F1 = 27.0", () -> s.getCell("F1"), 27.0);
        s.setCell("B1", "4");
        Check.eq("get F1 = 44.0 after B1=4", () -> s.getCell("F1"), 44.0);
        Check.eq("get C1 = 8.0 after B1=4", () -> s.getCell("C1"), 8.0);
    }

    static void corners() {
        Check.section("Spreadsheet base: corner cases");
        Spreadsheet s = new Spreadsheet();
        Check.eq("unset cell Z100 is 0.0", () -> s.getCell("Z100"), 0.0);
        Check.eq("unset cell A1 is 0.0", () -> s.getCell("A1"), 0.0);
        s.setCell("B1", "=Z99+5");
        Check.eq("formula referencing unset cell counts as 0.0", () -> s.getCell("B1"), 5.0);
        s.setCell("A1", "=3+4");
        Check.eq("literal-only formula =3+4", () -> s.getCell("A1"), 7.0);
        s.setCell("C1", "=7/2");
        Check.eq("division =7/2", () -> s.getCell("C1"), 3.5);
        s.setCell("D1", "=1-5");
        Check.eq("subtraction =1-5", () -> s.getCell("D1"), -4.0);
        s.setCell("E1", "3.14");
        Check.eq("decimal literal 3.14", () -> s.getCell("E1"), 3.14);
        s.setCell("F1", "=0.5+0.25");
        Check.eq("decimal formula =0.5+0.25", () -> s.getCell("F1"), 0.75);

        Spreadsheet t = new Spreadsheet();
        t.setCell("A1", "1");
        t.setCell("B1", "=A1+1");
        Check.eq("B1 = 2.0", () -> t.getCell("B1"), 2.0);
        t.setCell("A1", "10");
        Check.eq("overwrite formula with literal, dependent follows", () -> t.getCell("B1"), 11.0);
        t.setCell("A1", "=2*3");
        Check.eq("overwrite literal with formula, A1 = 6.0", () -> t.getCell("A1"), 6.0);
        Check.eq("dependent follows formula overwrite", () -> t.getCell("B1"), 7.0);

        Spreadsheet u = new Spreadsheet();
        u.setCell("A1", "1");
        u.setCell("B1", "=A1+1");
        u.setCell("C1", "=B1+1");
        u.setCell("D1", "=C1+1");
        Check.eq("chain D1 = 4.0", () -> u.getCell("D1"), 4.0);
        u.setCell("A1", "10");
        Check.eq("chain B1 = 11.0 after A1=10", () -> u.getCell("B1"), 11.0);
        Check.eq("chain C1 = 12.0 after A1=10", () -> u.getCell("C1"), 12.0);
        Check.eq("chain D1 = 13.0 after A1=10", () -> u.getCell("D1"), 13.0);
        u.setCell("B1", "=A1+10"); // A1 is 10 now, so B1 = 10 + 10
        Check.eq("overwrite middle of chain, B1 = 20.0", () -> u.getCell("B1"), 20.0);
        Check.eq("C1 follows to 21.0", () -> u.getCell("C1"), 21.0);

        Spreadsheet v = new Spreadsheet();
        v.setCell("A1", "2");
        v.setCell("B1", "=A1+1");
        v.setCell("C1", "=A1+2");
        v.setCell("D1", "=B1+C1");
        Check.eq("diamond D1 = 7.0", () -> v.getCell("D1"), 7.0);
        v.setCell("A1", "10");
        Check.eq("diamond B1 = 11.0 after A1=10", () -> v.getCell("B1"), 11.0);
        Check.eq("diamond C1 = 12.0 after A1=10", () -> v.getCell("C1"), 12.0);
        Check.eq("diamond D1 = 23.0 after A1=10", () -> v.getCell("D1"), 23.0);
        Check.eq("repeated getCell is stable", () -> v.getCell("D1"), 23.0);

        Spreadsheet w = new Spreadsheet();
        w.setCell("A1", "1");
        w.setCell("B1", "=A1+1");
        Check.eq("B1 = 2.0", () -> w.getCell("B1"), 2.0);
        w.setCell("A1", "=5+5");
        Check.eq("dependency becomes a formula, A1 = 10.0", () -> w.getCell("A1"), 10.0);
        Check.eq("B1 follows to 11.0", () -> w.getCell("B1"), 11.0);
    }
}
