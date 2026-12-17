package partnerrouting.base;

import testutil.Check;
import java.util.*;
import static partnerrouting.PartnerRoutingSuite.*;

public final class PartnerRouterTest {
    public static void main(String[] args) { run(); }

    static List<String> routeN(PartnerRouter r, String c, String cur, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(r.route(c, cur));
        return out;
    }

    public static void run() {
        Check.section("Partner routing base");
        Check.eq("base: round robin", () -> routeN(new PartnerRouter(prompt(), null), "US", "USD", 4),
                List.of("chase", "bank_of_america", "chase", "bank_of_america"));
        Check.eq("base: prompt availability (Chase no, case-insensitive)", () ->
                routeN(new PartnerRouter(prompt(), Map.of("Chase", false, "bank_of_america", true)), "US", "USD", 3),
                List.of("bank_of_america", "bank_of_america", "bank_of_america"));
        Check.eq("base: pools have separate pointers", () -> {
            PartnerRouter r = new PartnerRouter(prompt(), null);
            return List.of(r.route("US", "USD"), r.route("US", "EUR"), r.route("US", "USD"), r.route("US", "EUR")); },
                List.of("chase", "wells", "bank_of_america", "bank_of_america"));
        Check.eq("base: bank comes back mid-stream, no catch-up", () -> {
            PartnerRouter r = new PartnerRouter(Map.of("US", Map.of("USD", List.of("a", "b", "c"))), null);
            List<String> out = new ArrayList<>();
            out.add(r.route("US", "USD"));             // a
            r.setAvailability("b", false);
            out.add(r.route("US", "USD"));             // c (b skipped)
            out.add(r.route("US", "USD"));             // a
            r.setAvailability("B", true);
            out.addAll(routeN(r, "US", "USD", 4));     // b c a b
            return out; }, List.of("a", "c", "a", "b", "c", "a", "b"));
        Check.eq("base: lower-case codes accepted", () -> new PartnerRouter(prompt(), null).route("uk", "eur"), "bank2");
        Check.eq("base: all unavailable", () -> thrown(() ->
                new PartnerRouter(prompt(), Map.of("symphony", false, "tello", false)).route("UK", "USD")), "IllegalStateException");
        Check.eq("base: failure does not move pointer", () -> {
            PartnerRouter r = new PartnerRouter(Map.of("US", Map.of("USD", List.of("a", "b"))), Map.of("a", false, "b", false));
            thrown(() -> r.route("US", "USD"));
            r.setAvailability("a", true); r.setAvailability("b", true);
            return routeN(r, "US", "USD", 2); }, List.of("a", "b"));
        Check.eq("base: unknown pool", () -> thrown(() -> new PartnerRouter(prompt(), null).route("US", "JPY")), "IllegalArgumentException");
        Check.eq("base: unknown country", () -> thrown(() -> new PartnerRouter(prompt(), null).route("FR", "EUR")), "IllegalArgumentException");
        Check.eq("base: empty pool rejected", () -> thrown(() -> new PartnerRouter(Map.of("US", Map.of("USD", List.of())), null)),
                "IllegalArgumentException");
        Check.eq("base: duplicate bank rejected", () -> thrown(() ->
                new PartnerRouter(Map.of("US", Map.of("USD", List.of("a", "A"))), null)), "IllegalArgumentException");
        Check.eq("base: pool given twice via case rejected", () -> thrown(() ->
                new PartnerRouter(Map.of("US", Map.of("USD", List.of("a")), "us", Map.of("usd", List.of("b"))), null)),
                "IllegalArgumentException");
        Check.eq("base: single bank pool", () -> routeN(new PartnerRouter(Map.of("X", Map.of("Y", List.of("solo"))), null), "X", "Y", 2),
                List.of("solo", "solo"));
        Check.eq("base: availability for unconfigured bank is harmless", () ->
                new PartnerRouter(prompt(), Map.of("nobody", false)).route("US", "USD"), "chase");
        Check.eq("base: null country rejected", () -> thrown(() -> new PartnerRouter(prompt(), null).route(null, "USD")),
                "IllegalArgumentException");
    }
}
