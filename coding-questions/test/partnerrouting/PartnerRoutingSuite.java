package partnerrouting;

import java.util.*;

/** Runs the base and follow-up test classes of Payment Partner Routing. */
public class PartnerRoutingSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        partnerrouting.base.PartnerRouterTest.run();
        partnerrouting.fu1.PartnerRouterTest.run();
        partnerrouting.fu2.PartnerRouterTest.run();
    }

    /** The prompt's partner config. */
    public static Map<String, Map<String, List<String>>> prompt() {
        return Map.of(
                "US", Map.of("USD", List.of("chase", "bank_of_america"), "EUR", List.of("wells", "bank_of_america")),
                "UK", Map.of("USD", List.of("symphony", "tello"), "EUR", List.of("bank2", "bank9")));
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
