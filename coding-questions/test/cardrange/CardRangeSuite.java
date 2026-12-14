package cardrange;

/** Runs the base and follow-up test classes of Card Range Obfuscation. */
public class CardRangeSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        cardrange.base.CardRangeFillerTest.run();
        cardrange.fu1.CardRangeFillerTest.run();
        cardrange.fu2.CardRangeIndexTest.run();
    }
}
