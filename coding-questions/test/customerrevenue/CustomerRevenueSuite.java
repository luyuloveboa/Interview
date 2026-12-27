package customerrevenue;

/** Runs the base and follow-up test classes of Customer Revenue with Referrals. */
public class CustomerRevenueSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        customerrevenue.base.RevenueTrackerTest.run();
        customerrevenue.fu1.RevenueTrackerTest.run();
        customerrevenue.fu2.RevenueTrackerTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
