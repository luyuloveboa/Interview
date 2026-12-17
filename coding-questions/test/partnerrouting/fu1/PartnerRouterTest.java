package partnerrouting.fu1;

import testutil.Check;
import java.util.*;
import static partnerrouting.PartnerRoutingSuite.*;

public final class PartnerRouterTest {
    public static void main(String[] args) { run(); }

    static Map<String, Map<String, Map<String, Integer>>> split7030() {
        return Map.of("US", Map.of("USD", Map.of("chase", 70, "bank_of_america", 30)));
    }

    static List<String> routeN(PartnerRouter r, String c, String cur, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(r.route(c, cur));
        return out;
    }

    static Map<String, Integer> count(List<String> l) {
        Map<String, Integer> m = new TreeMap<>();
        for (String s : l) m.merge(s, 1, Integer::sum);
        return m;
    }

    static int longestRun(List<String> l, String b) {
        int best = 0, cur = 0;
        for (String s : l) { cur = s.equals(b) ? cur + 1 : 0; best = Math.max(best, cur); }
        return best;
    }

    public static void run() {
        Check.section("Partner routing FU1");
        Check.eq("fu1: 70/30 exact in every run of 10", () -> {
            List<String> all = routeN(new PartnerRouter(prompt(), split7030(), null), "US", "USD", 100);
            for (int i = 0; i < 100; i += 10)
                if (!count(all.subList(i, i + 10)).equals(Map.of("bank_of_america", 3, "chase", 7))) return "window " + i;
            return "ok"; }, "ok");
        Check.eq("fu1: picks are spread out (chase at most 3 in a row)", () ->
                longestRun(routeN(new PartnerRouter(prompt(), split7030(), null), "US", "USD", 100), "chase") <= 3, true);
        Check.eq("fu1: no split = Part 1 round robin", () -> routeN(new PartnerRouter(prompt(), split7030(), null), "US", "EUR", 4),
                List.of("wells", "bank_of_america", "wells", "bank_of_america"));
        Check.eq("fu1: unavailable bank's share goes to the rest", () -> {
            var cfg = Map.of("US", Map.of("USD", List.of("a", "b", "c")));
            var sp = Map.of("US", Map.of("USD", Map.of("a", 50, "b", 30, "c", 20)));
            return count(routeN(new PartnerRouter(cfg, sp, Map.of("a", false)), "US", "USD", 50)); },
                new TreeMap<>(Map.of("b", 30, "c", 20)));
        Check.eq("fu1: returning bank does not catch up", () -> {
            PartnerRouter r = new PartnerRouter(prompt(), split7030(), Map.of("chase", false));
            routeN(r, "US", "USD", 50);
            r.setAvailability("chase", true);
            return count(routeN(r, "US", "USD", 10)); }, new TreeMap<>(Map.of("bank_of_america", 3, "chase", 7)));
        Check.eq("fu1: setting same availability again does not reset", () -> {
            PartnerRouter a = new PartnerRouter(prompt(), split7030(), null), b = new PartnerRouter(prompt(), split7030(), null);
            List<String> x = new ArrayList<>(), y = new ArrayList<>();
            for (int i = 0; i < 20; i++) { x.add(a.route("US", "USD")); b.setAvailability("chase", true); y.add(b.route("US", "USD")); }
            return x.equals(y); }, true);
        Check.eq("fu1: randomized splits exact per 100", () -> {
            Random rnd = new Random(7);
            for (int t = 0; t < 200; t++) {
                int n = 1 + rnd.nextInt(5);
                List<String> banks = new ArrayList<>();
                for (int i = 0; i < n; i++) banks.add("b" + i);
                int[] w = new int[n]; int left = 100;
                for (int i = 0; i < n - 1; i++) { w[i] = 1 + rnd.nextInt(left - (n - 1 - i)); left -= w[i]; }
                w[n - 1] = left;
                if (w[n - 1] <= 0) continue;
                Map<String, Integer> pct = new HashMap<>(), want = new TreeMap<>();
                for (int i = 0; i < n; i++) { pct.put(banks.get(i), w[i]); want.put(banks.get(i), w[i] * 3); }
                PartnerRouter r = new PartnerRouter(Map.of("C", Map.of("D", banks)), Map.of("C", Map.of("D", pct)), null);
                if (!count(routeN(r, "C", "D", 300)).equals(want)) return "trial " + t;
            }
            return "ok"; }, "ok");
        Check.eq("fu1: flapping bank does not starve the others", () -> {
            PartnerRouter r = new PartnerRouter(Map.of("US", Map.of("USD", List.of("a", "b", "c"))), null, null);
            List<String> out = new ArrayList<>();
            for (int i = 0; i < 30; i++) { r.setAvailability("c", i % 2 == 1); out.add(r.route("US", "USD")); }
            Map<String, Integer> m = count(out);
            return m.getOrDefault("a", 0) > 0 && m.getOrDefault("b", 0) > 0 && m.getOrDefault("c", 0) > 0; }, true);
        Check.eq("fu1: 70/30 with a one-call blip stays close", () -> {
            PartnerRouter r = new PartnerRouter(prompt(), split7030(), null);
            List<String> out = new ArrayList<>(routeN(r, "US", "USD", 5));
            r.setAvailability("bank_of_america", false);
            out.add(r.route("US", "USD"));
            r.setAvailability("bank_of_america", true);
            List<String> next = routeN(r, "US", "USD", 20);
            out.addAll(next);
            int chase = count(next).getOrDefault("chase", 0);
            return chase >= 13 && chase <= 15 && longestRun(out, "chase") <= 4; }, true);
        Check.eq("fu1: split not 100 rejected", () -> thrown(() -> new PartnerRouter(prompt(),
                Map.of("US", Map.of("USD", Map.of("chase", 70, "bank_of_america", 20))), null)), "IllegalArgumentException");
        Check.eq("fu1: split missing a pool bank rejected", () -> thrown(() -> new PartnerRouter(prompt(),
                Map.of("US", Map.of("USD", Map.of("chase", 100))), null)), "IllegalArgumentException");
        Check.eq("fu1: zero percent rejected", () -> thrown(() -> new PartnerRouter(prompt(),
                Map.of("US", Map.of("USD", Map.of("chase", 100, "bank_of_america", 0))), null)), "IllegalArgumentException");
        Check.eq("fu1: split for unknown pool rejected", () -> thrown(() -> new PartnerRouter(prompt(),
                Map.of("FR", Map.of("EUR", Map.of("x", 100))), null)), "IllegalArgumentException");
        Check.eq("fu1: split names case-insensitive", () -> new PartnerRouter(prompt(),
                Map.of("us", Map.of("usd", Map.of("CHASE", 70, "Bank_Of_America", 30))), null).route("US", "USD"), "chase");
        Check.eq("fu1: all unavailable", () -> thrown(() -> new PartnerRouter(prompt(), split7030(),
                Map.of("chase", false, "bank_of_america", false)).route("US", "USD")), "IllegalStateException");
    }
}
