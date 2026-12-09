package spreadsheet;

import spreadsheet.fu1.Spreadsheet;
import testutil.Check;

/**
 * Tests for the Spreadsheet follow-up API (boolean setCell with cycle rejection,
 * cached O(1) getCell). Both worked examples from the statement are reproduced verbatim.
 */
public class SpreadsheetTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        baseExample();
        followUpExample();
        corners();
        cycles();
        caching();
    }

    static void baseExample() {
        Check.section("Spreadsheet: base example (Example 1)");
        Spreadsheet s = new Spreadsheet();
        Check.eq("set B1 3", () -> s.setCell("B1", "3"), true);
        Check.eq("set C1 =B1+B1", () -> s.setCell("C1", "=B1+B1"), true);
        Check.eq("set D1 =C1+B1", () -> s.setCell("D1", "=C1+B1"), true);
        Check.eq("set E1 =C1*B1", () -> s.setCell("E1", "=C1*B1"), true);
        Check.eq("set F1 =D1+E1", () -> s.setCell("F1", "=D1+E1"), true);
        Check.eq("get F1 = 27.0", () -> s.getCell("F1"), 27.0);
        Check.eq("overwrite B1 with 4", () -> s.setCell("B1", "4"), true);
        Check.eq("get F1 = 44.0 after B1=4", () -> s.getCell("F1"), 44.0);
        Check.eq("get C1 = 8.0 after B1=4", () -> s.getCell("C1"), 8.0);
    }

    static void followUpExample() {
        Check.section("Spreadsheet: follow-up example (Example 2)");
        Spreadsheet s = new Spreadsheet();
        Check.eq("set A1 1", () -> s.setCell("A1", "1"), true);
        Check.eq("set B1 =A1+1", () -> s.setCell("B1", "=A1+1"), true);
        Check.eq("set A1 =B1+1 rejected", () -> s.setCell("A1", "=B1+1"), false);
        Check.eq("get A1 still 1.0", () -> s.getCell("A1"), 1.0);
        Check.eq("get B1 still 2.0", () -> s.getCell("B1"), 2.0);
    }

    static void corners() {
        Check.section("Spreadsheet: corner cases");
        Spreadsheet s = new Spreadsheet();
        Check.eq("unset cell Z100 is 0.0", () -> s.getCell("Z100"), 0.0);
        Check.eq("unset cell A1 is 0.0", () -> s.getCell("A1"), 0.0);
        Check.eq("formula referencing unset cell", () -> s.setCell("B1", "=Z99+5"), true);
        Check.eq("unset ref counts as 0.0", () -> s.getCell("B1"), 5.0);
        Check.eq("literal-only formula =3+4", () -> s.setCell("A1", "=3+4"), true);
        Check.eq("get A1 = 7.0", () -> s.getCell("A1"), 7.0);
        Check.eq("division =7/2", () -> s.setCell("C1", "=7/2"), true);
        Check.eq("get C1 = 3.5", () -> s.getCell("C1"), 3.5);
        Check.eq("subtraction =1-5", () -> s.setCell("D1", "=1-5"), true);
        Check.eq("get D1 = -4.0", () -> s.getCell("D1"), -4.0);
        Check.eq("decimal literal 3.14", () -> s.setCell("E1", "3.14"), true);
        Check.eq("get E1 = 3.14", () -> s.getCell("E1"), 3.14);
        Check.eq("decimal formula =0.5+0.25", () -> s.setCell("F1", "=0.5+0.25"), true);
        Check.eq("get F1 = 0.75", () -> s.getCell("F1"), 0.75);

        Spreadsheet t = new Spreadsheet();
        Check.eq("overwrite formula with literal", () -> {
            t.setCell("A1", "1");
            t.setCell("B1", "=A1+1");
            return t.setCell("A1", "10");
        }, true);
        Check.eq("dependent follows literal overwrite", () -> t.getCell("B1"), 11.0);
        Check.eq("overwrite literal with formula", () -> t.setCell("A1", "=2*3"), true);
        Check.eq("get A1 = 6.0", () -> t.getCell("A1"), 6.0);
        Check.eq("dependent follows formula overwrite", () -> t.getCell("B1"), 7.0);
    }

    static void cycles() {
        Check.section("Spreadsheet: cycle rejection");
        Spreadsheet s = new Spreadsheet();
        Check.eq("self-reference on fresh cell rejected", () -> s.setCell("A1", "=A1+1"), false);
        Check.eq("rejected self-reference leaves 0.0", () -> s.getCell("A1"), 0.0);
        Check.eq("set A1 5", () -> s.setCell("A1", "5"), true);
        Check.eq("self-reference after literal rejected", () -> s.setCell("A1", "=A1+1"), false);
        Check.eq("A1 still 5.0", () -> s.getCell("A1"), 5.0);

        Spreadsheet t = new Spreadsheet();
        t.setCell("A1", "1");
        t.setCell("B1", "=A1+1");
        Check.eq("2-node cycle rejected", () -> t.setCell("A1", "=B1+1"), false);
        Check.eq("A1 still 1.0", () -> t.getCell("A1"), 1.0);
        Check.eq("B1 still 2.0", () -> t.getCell("B1"), 2.0);
        Check.eq("rejected update does not poison cache", () -> {
            t.setCell("B1", "10");
            return t.getCell("A1");
        }, 1.0);
        Check.eq("B1 overwritten after rejection", () -> t.getCell("B1"), 10.0);

        Spreadsheet u = new Spreadsheet();
        u.setCell("A1", "1");
        u.setCell("B1", "=A1+1");
        u.setCell("C1", "=B1+1");
        Check.eq("3-node cycle rejected", () -> u.setCell("A1", "=C1+1"), false);
        Check.eq("A1 still 1.0", () -> u.getCell("A1"), 1.0);
        Check.eq("B1 still 2.0", () -> u.getCell("B1"), 2.0);
        Check.eq("C1 still 3.0", () -> u.getCell("C1"), 3.0);
        Check.eq("valid formula still accepted after rejection", () -> u.setCell("A1", "5"), true);
        Check.eq("B1 recomputed to 6.0", () -> u.getCell("B1"), 6.0);
        Check.eq("C1 recomputed to 7.0", () -> u.getCell("C1"), 7.0);

        Spreadsheet v = new Spreadsheet();
        v.setCell("A1", "1");
        v.setCell("B1", "=A1+1");
        v.setCell("C1", "=B1+1");
        v.setCell("D1", "=C1+1");
        Check.eq("get D1 = 4.0", () -> v.getCell("D1"), 4.0);
        Check.eq("longer-path cycle rejected (B1 =D1+1)", () -> v.setCell("B1", "=D1+1"), false);
        Check.eq("B1 still 2.0", () -> v.getCell("B1"), 2.0);
        Check.eq("C1 still 3.0", () -> v.getCell("C1"), 3.0);
        Check.eq("D1 still 4.0", () -> v.getCell("D1"), 4.0);
    }

    static void caching() {
        Check.section("Spreadsheet: cache propagation");
        Spreadsheet s = new Spreadsheet();
        s.setCell("A1", "1");
        s.setCell("B1", "=A1+1");
        s.setCell("C1", "=B1+1");
        s.setCell("D1", "=C1+1");
        Check.eq("chain D1 = 4.0", () -> s.getCell("D1"), 4.0);
        Check.eq("update A1 to 10", () -> s.setCell("A1", "10"), true);
        Check.eq("chain B1 = 11.0", () -> s.getCell("B1"), 11.0);
        Check.eq("chain C1 = 12.0", () -> s.getCell("C1"), 12.0);
        Check.eq("chain D1 = 13.0", () -> s.getCell("D1"), 13.0);

        Spreadsheet t = new Spreadsheet();
        t.setCell("A1", "2");
        t.setCell("B1", "=A1+1");
        t.setCell("C1", "=A1+2");
        t.setCell("D1", "=B1+C1");
        Check.eq("diamond D1 = 7.0", () -> t.getCell("D1"), 7.0);
        Check.eq("update A1 to 10", () -> t.setCell("A1", "10"), true);
        Check.eq("diamond B1 = 11.0", () -> t.getCell("B1"), 11.0);
        Check.eq("diamond C1 = 12.0", () -> t.getCell("C1"), 12.0);
        Check.eq("diamond D1 = 23.0", () -> t.getCell("D1"), 23.0);
        Check.eq("repeated getCell is stable", () -> t.getCell("D1"), 23.0);

        Spreadsheet u = new Spreadsheet();
        u.setCell("A1", "1");
        u.setCell("B1", "=A1+1");
        u.setCell("C1", "=B1+1");
        Check.eq("C1 = 3.0", () -> u.getCell("C1"), 3.0);
        Check.eq("overwrite middle of chain", () -> u.setCell("B1", "=A1+10"), true);
        Check.eq("B1 = 11.0", () -> u.getCell("B1"), 11.0);
        Check.eq("C1 follows to 12.0", () -> u.getCell("C1"), 12.0);

        Spreadsheet v = new Spreadsheet();
        v.setCell("A1", "1");
        v.setCell("B1", "=A1+1");
        Check.eq("B1 = 2.0", () -> v.getCell("B1"), 2.0);
        Check.eq("dependency becomes a formula", () -> v.setCell("A1", "=5+5"), true);
        Check.eq("A1 = 10.0", () -> v.getCell("A1"), 10.0);
        Check.eq("B1 follows to 11.0", () -> v.getCell("B1"), 11.0);
    }
}
