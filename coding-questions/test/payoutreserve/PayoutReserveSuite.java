package payoutreserve;

/** Runs the base and follow-up test classes of Merchant Payout Reserve. */
public class PayoutReserveSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        payoutreserve.base.PayoutReserveTest.run();
        payoutreserve.fu1.PayoutReserveTest.run();
        payoutreserve.fu2.PayoutReserveTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
