package deliverycost;

/** Runs the base and follow-up test classes of Delivery Cost. */
public class DeliveryCostSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        deliverycost.base.DeliveryCostTest.run();
        deliverycost.fu1.DeliveryCostTest.run();
        deliverycost.fu2.DeliveryCostTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
