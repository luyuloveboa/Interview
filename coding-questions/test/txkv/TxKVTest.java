package txkv;

import java.util.*;
import testutil.Check;

public class TxKVTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsSnapshots();
    }

    static void base() {
        Check.section("base: set / get / unset / numEqualTo");
        var s = new txkv.base.KVStore();
        Check.eq("get missing", s.get("a"), null);
        Check.eq("count missing value", s.numEqualTo("10"), 0);
        s.set("a", "10");
        s.set("b", "10");
        Check.eq("get a", s.get("a"), "10");
        Check.eq("two keys hold 10", s.numEqualTo("10"), 2);
        s.set("a", "20");
        Check.eq("overwrite moves the count", s.numEqualTo("10"), 1);
        Check.eq("new value counted", s.numEqualTo("20"), 1);
        s.set("a", "20");
        Check.eq("same value twice counts once", s.numEqualTo("20"), 1);
        Check.eq("unset b", s.unset("b"), true);
        Check.eq("unset again", s.unset("b"), false);
        Check.eq("b gone", s.get("b"), null);
        Check.eq("10 no longer held", s.numEqualTo("10"), 0);
        Check.eq("unset never-set key", s.unset("zzz"), false);
    }

    static void fu1() {
        Check.section("FU1: nested transactions, commit closes all");
        var s = new txkv.fu1.KVStore();
        Check.eq("rollback with none open", s.rollback(), false);
        Check.eq("commit with none open", s.commit(), false);
        s.set("a", "10");
        s.begin();
        s.set("a", "20");
        Check.eq("inside tx", s.get("a"), "20");
        s.begin();
        s.set("a", "30");
        s.set("b", "30");
        Check.eq("inner tx count", s.numEqualTo("30"), 2);
        Check.eq("rollback inner", s.rollback(), true);
        Check.eq("a back to 20", s.get("a"), "20");
        Check.eq("b removed again", s.get("b"), null);
        Check.eq("count after rollback", s.numEqualTo("30"), 0);
        Check.eq("rollback outer", s.rollback(), true);
        Check.eq("a back to 10", s.get("a"), "10");
        Check.eq("nothing left", s.rollback(), false);

        s.begin();
        s.unset("a");
        Check.eq("unset in tx", s.get("a"), null);
        s.begin();
        s.set("a", "40");
        Check.eq("commit closes both", s.commit(), true);
        Check.eq("no tx left", s.rollback(), false);
        Check.eq("committed value", s.get("a"), "40");

        s.begin();
        s.set("x", "1");
        s.set("x", "2");                                           // second change keeps the first undo entry
        s.unset("x");
        s.set("x", "3");
        s.rollback();
        Check.eq("many changes to one key undone", s.get("x"), null);
        Check.eq("count clean", s.numEqualTo("3"), 0);
    }

    static void fu2() {
        Check.section("FU2: commit closes only the innermost transaction");
        var s = new txkv.fu2.KVStore();
        s.set("a", "10");
        s.begin();
        s.set("a", "20");
        s.begin();
        s.set("a", "30");
        s.set("b", "5");
        Check.eq("commit inner", s.commit(), true);
        Check.eq("one tx still open", s.depth(), 1);
        Check.eq("inner changes visible", s.get("a"), "30");
        Check.eq("rollback outer undoes the committed inner too", s.rollback(), true);
        Check.eq("a restored to before the outer tx", s.get("a"), "10");
        Check.eq("b removed", s.get("b"), null);
        Check.eq("counts restored", s.numEqualTo("30") + "," + s.numEqualTo("10"), "0,1");

        s.begin();
        s.begin();
        s.set("k", "v");
        s.commit();
        s.commit();
        Check.eq("both committed", s.depth(), 0);
        Check.eq("value stays", s.get("k"), "v");
        Check.eq("commit with none open", s.commit(), false);

        s.begin();
        s.set("k", "w");                                           // outer logs k=v
        s.begin();
        s.unset("k");                                              // inner logs k=w
        s.commit();                                                // parent keeps its own older entry (v)
        s.rollback();
        Check.eq("parent's older undo entry wins", s.get("k"), "v");
    }

    /** Reference: a full copy of the map at each begin. */
    static void randomVsSnapshots() {
        for (int version = 1; version <= 2; version++) {
            Check.section("random vs snapshot reference, FU" + version);
            Random rnd = new Random(7 + version);
            int bad = 0;
            for (int round = 0; round < 300; round++) {
                var f1 = new txkv.fu1.KVStore();
                var f2 = new txkv.fu2.KVStore();
                Map<String, String> ref = new HashMap<>();
                Deque<Map<String, String>> snaps = new ArrayDeque<>();
                for (int step = 0; step < 60; step++) {
                    String k = "k" + rnd.nextInt(4), v = "v" + rnd.nextInt(3);
                    int op = rnd.nextInt(10);
                    String got, exp;
                    if (op < 4) {
                        if (version == 1) f1.set(k, v); else f2.set(k, v);
                        ref.put(k, v);
                        got = exp = "";
                    } else if (op < 5) {
                        got = "" + (version == 1 ? f1.unset(k) : f2.unset(k));
                        exp = "" + (ref.remove(k) != null);
                    } else if (op < 7) {
                        if (version == 1) f1.begin(); else f2.begin();
                        snaps.push(new HashMap<>(ref));
                        got = exp = "";
                    } else if (op < 8) {
                        got = "" + (version == 1 ? f1.rollback() : f2.rollback());
                        exp = "" + !snaps.isEmpty();
                        if (!snaps.isEmpty()) ref = snaps.pop();
                    } else {
                        got = "" + (version == 1 ? f1.commit() : f2.commit());
                        exp = "" + !snaps.isEmpty();
                        if (!snaps.isEmpty()) { if (version == 1) snaps.clear(); else snaps.pop(); }
                    }
                    StringBuilder g = new StringBuilder(got), e = new StringBuilder(exp);
                    for (int i = 0; i < 4; i++) {
                        g.append('|').append(version == 1 ? f1.get("k" + i) : f2.get("k" + i));
                        e.append('|').append(ref.get("k" + i));
                    }
                    for (int i = 0; i < 3; i++) {
                        final String val = "v" + i;
                        g.append('#').append(version == 1 ? f1.numEqualTo(val) : f2.numEqualTo(val));
                        e.append('#').append(ref.values().stream().filter(val::equals).count());
                    }
                    if (!g.toString().equals(e.toString())) bad++;
                }
            }
            Check.eq("300 random runs x 60 steps match", bad, 0);
        }
    }
}
