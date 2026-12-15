package splittender;

/** Runs the base and follow-up test classes of Split Tender Payment Processing. */
public class SplitTenderSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        splittender.base.SplitTenderTest.run();
        splittender.fu1.SplitTenderTest.run();
        splittender.fu2.SplitTenderTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
