package notificationsender.base;

import testutil.Check;
import java.util.*;

public final class NotificationSenderTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("base");
        Check.eq("base: example1", () -> { try { example1(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: example2", () -> { try { example2(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: windowBoundaryIsExclusiveStart", () -> { try { windowBoundaryIsExclusiveStart(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: rejectedSendsDoNotCount", () -> { try { rejectedSendsDoNotCount(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: sameTimestampKeepsAcceptanceOrder", () -> { try { sameTimestampKeepsAcceptanceOrder(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: unknownUserGetIsEmpty", () -> { try { unknownUserGetIsEmpty(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: timestampsMustBeNondecreasing", () -> { try { timestampsMustBeNondecreasing(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static void example1() {
        List<Object[]> ops = List.of(
            new Object[] {"send", 1, 101, 5, 0},
            new Object[] {"send", 1, 102, 5, 10},
            new Object[] {"send", 1, 103, 5, 20},
            new Object[] {"send", 1, 104, 5, 30},
            new Object[] {"send", 1, 105, 6, 40},
            new Object[] {"get", 1, 50},
            new Object[] {"send", 1, 106, 5, 86410},
            new Object[] {"get", 1, 86410});
        List<Object> r = NotificationSender.process(ops);
        eq(List.of(true, true, true, false, true), r.subList(0, 5), "sends");
        eqPairs(new long[][] {{0, 101}, {10, 102}, {20, 103}, {40, 105}}, r.get(5));
        eq(true, r.get(6), "send at 86410");
        eqPairs(new long[][] {{20, 103}, {40, 105}, {86410, 106}}, r.get(7));
        passed++;
    }

    static void example2() {
        List<Object[]> ops = new ArrayList<>();
        int[][] sends = {{1, 1, 0}, {2, 1, 1}, {3, 1, 2}, {4, 2, 3}, {5, 2, 4}, {6, 2, 5},
                         {7, 3, 6}, {8, 3, 7}, {9, 3, 8}, {10, 4, 9}, {11, 5, 10}};
        for (int[] s : sends) ops.add(new Object[] {"send", 2, s[0], s[1], s[2]});
        ops.add(new Object[] {"send", 3, 12, 5, 10});
        ops.add(new Object[] {"get", 2, 86400});
        ops.add(new Object[] {"send", 2, 13, 5, 86400});
        List<Object> r = NotificationSender.process(ops);
        for (int i = 0; i < 10; i++) eq(true, r.get(i), "send " + i);
        eq(false, r.get(10), "11th send rejected by user cap");
        eq(true, r.get(11), "other user unaffected");
        eqPairs(new long[][] {{1, 2}, {2, 3}, {3, 4}, {4, 5}, {5, 6}, {6, 7}, {7, 8}, {8, 9}, {9, 10}},
            r.get(12));
        eq(true, r.get(13), "slot freed at 86400");
        passed++;
    }

    static void windowBoundaryIsExclusiveStart() {
        NotificationSender s = new NotificationSender();
        for (int i = 0; i < 3; i++) eq(true, s.send(1, i, 9, 100), "fill promo");
        eq(false, s.send(1, 10, 9, 100 + 86_399), "t=100 still inside at 86499");
        eq(true, s.send(1, 11, 9, 100 + 86_400), "t=100 leaves at 86500");
        passed++;
    }

    static void rejectedSendsDoNotCount() {
        NotificationSender s = new NotificationSender();
        for (int i = 0; i < 3; i++) s.send(7, i, 1, 0);
        for (int i = 0; i < 20; i++) eq(false, s.send(7, 100 + i, 1, 1), "promo cap");
        for (int i = 0; i < 7; i++) eq(true, s.send(7, 200 + i, 2 + i, 2), "other promos fill to 10");
        eq(false, s.send(7, 300, 50, 3), "user cap");
        eq(10, s.get(7, 3).size(), "only accepted recorded");
        passed++;
    }

    static void sameTimestampKeepsAcceptanceOrder() {
        NotificationSender s = new NotificationSender();
        s.send(1, 30, 1, 5);
        s.send(1, 10, 2, 5);
        s.send(1, 20, 3, 5);
        eqPairs(new long[][] {{5, 30}, {5, 10}, {5, 20}}, s.get(1, 5));
        passed++;
    }

    static void unknownUserGetIsEmpty() {
        eq(0, new NotificationSender().get(42, 0).size(), "empty");
        passed++;
    }

    static void timestampsMustBeNondecreasing() {
        NotificationSender s = new NotificationSender();
        s.send(1, 1, 1, 10);
        try {
            s.get(1, 9);
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    @SuppressWarnings("unchecked")
    static void eqPairs(long[][] expected, Object actual) {
        List<long[]> a = (List<long[]>) actual;
        if (a.size() != expected.length) throw new AssertionError("size " + a.size() + " != " + expected.length);
        for (int i = 0; i < expected.length; i++) {
            if (!Arrays.equals(expected[i], a.get(i))) {
                throw new AssertionError("pair " + i + ": " + Arrays.toString(a.get(i))
                    + " != " + Arrays.toString(expected[i]));
            }
        }
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
