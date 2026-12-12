package notificationsender.fu1;

import testutil.Check;
import java.util.*;

public final class NotificationSenderTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("fu1");
        Check.eq("fu1: defaultRulesMatchBase", () -> { try { defaultRulesMatchBase(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: hourlyAndDailyBothApply", () -> { try { hourlyAndDailyBothApply(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: promotionOverride", () -> { try { promotionOverride(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: zeroCapBlocksPromotion", () -> { try { zeroCapBlocksPromotion(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: rejectedByOneRuleRecordsInNone", () -> { try { rejectedByOneRuleRecordsInNone(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: getUsesLongestWindow", () -> { try { getUsesLongestWindow(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: invalidRulesRejected", () -> { try { invalidRulesRejected(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static void defaultRulesMatchBase() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        eq(true, s.send(1, 101, 5, 0), "1");
        eq(true, s.send(1, 102, 5, 10), "2");
        eq(true, s.send(1, 103, 5, 20), "3");
        eq(false, s.send(1, 104, 5, 30), "promo cap");
        eq(true, s.send(1, 105, 6, 40), "other promo");
        eq(true, s.send(1, 106, 5, 86_410), "window moved");
        eq(3, s.get(1, 86_410).size(), "20, 40, 86410");
        passed++;
    }

    static void hourlyAndDailyBothApply() {
        NotificationSender s = new NotificationSender(List.of(
            new NotificationSender.Rule(86_400, 10, 3),
            new NotificationSender.Rule(3_600, 2, Integer.MAX_VALUE)));
        eq(true, s.send(1, 1, 1, 0), "a");
        eq(true, s.send(1, 2, 2, 10), "b");
        eq(false, s.send(1, 3, 3, 20), "hourly cap of 2");
        eq(true, s.send(1, 4, 3, 3_600), "t=0 left the hour window (exclusive start)");
        eq(false, s.send(1, 5, 4, 3_605), "t=10 and t=3600 still in the hour");
        passed++;
    }

    static void promotionOverride() {
        NotificationSender s = new NotificationSender(List.of(
            new NotificationSender.Rule(86_400, 10, 3, Map.of(99L, 5))));
        for (int i = 0; i < 5; i++) eq(true, s.send(1, i, 99, i), "launch promo " + i);
        eq(false, s.send(1, 10, 99, 10), "override cap 5");
        for (int i = 0; i < 3; i++) eq(true, s.send(1, 20 + i, 7, 20), "default cap promo " + i);
        eq(false, s.send(1, 30, 7, 21), "default cap 3");
        passed++;
    }

    static void zeroCapBlocksPromotion() {
        NotificationSender s = new NotificationSender(List.of(
            new NotificationSender.Rule(86_400, 10, 3, Map.of(13L, 0))));
        eq(false, s.send(1, 1, 13, 0), "paused promotion");
        eq(true, s.send(1, 2, 14, 0), "others fine");
        passed++;
    }

    static void rejectedByOneRuleRecordsInNone() {
        NotificationSender s = new NotificationSender(List.of(
            new NotificationSender.Rule(86_400, 3, Integer.MAX_VALUE),
            new NotificationSender.Rule(60, 1, Integer.MAX_VALUE)));
        eq(true, s.send(1, 1, 1, 0), "first");
        eq(false, s.send(1, 2, 1, 1), "minute cap");
        eq(false, s.send(1, 3, 1, 2), "minute cap again");
        eq(true, s.send(1, 4, 1, 60), "minute window moved");
        eq(true, s.send(1, 5, 1, 120), "daily has 2 so far, rejected ones not counted");
        eq(false, s.send(1, 6, 1, 180), "daily cap 3 now");
        passed++;
    }

    static void getUsesLongestWindow() {
        NotificationSender s = new NotificationSender(List.of(
            new NotificationSender.Rule(60, 100, 100),
            new NotificationSender.Rule(1_000, 100, 100)));
        s.send(1, 1, 1, 0);
        s.send(1, 2, 1, 500);
        List<long[]> got = s.get(1, 700);
        eq(2, got.size(), "both inside 1000s window");
        eq(1L, got.get(0)[1], "oldest first");
        passed++;
    }

    static void invalidRulesRejected() {
        expectIae(() -> new NotificationSender(List.of()));
        expectIae(() -> new NotificationSender.Rule(0, 1, 1));
        expectIae(() -> new NotificationSender.Rule(10, -1, 1));
        expectIae(() -> new NotificationSender.Rule(10, 1, 1, Map.of(1L, -2)));
        passed++;
    }

    static void expectIae(Runnable r) {
        try {
            r.run();
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
