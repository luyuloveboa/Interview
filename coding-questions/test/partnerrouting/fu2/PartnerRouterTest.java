package partnerrouting.fu2;

import testutil.Check;
import java.util.*;
import java.util.concurrent.*;
import static partnerrouting.PartnerRoutingSuite.*;

public final class PartnerRouterTest {
    public static void main(String[] args) { run(); }

    static final Map<String, Map<String, List<String>>> ABC = Map.of("US", Map.of("USD", List.of("a", "b", "c")));
    static final Map<String, Map<String, Map<String, Integer>>> SPLIT = Map.of("US", Map.of("USD", Map.of("a", 20, "b", 30, "c", 50)));

    public static void run() {
        Check.section("Partner routing FU2");
        Check.eq("fu2: first bank approves", () -> new PartnerRouter(prompt(), null, null)
                .routeWithRetry("US", "USD", b -> true), new PartnerRouter.Outcome("chase", List.of("chase")));
        Check.eq("fu2: decline then fallback by weight", () -> new PartnerRouter(ABC, SPLIT, null)
                .routeWithRetry("US", "USD", b -> b.equals("a")), new PartnerRouter.Outcome("a", List.of("c", "b", "a")));
        Check.eq("fu2: every bank declines, each tried once", () -> new PartnerRouter(ABC, SPLIT, null)
                .routeWithRetry("US", "USD", b -> false), new PartnerRouter.Outcome(null, List.of("c", "b", "a")));
        Check.eq("fu2: unavailable banks not retried", () -> new PartnerRouter(ABC, SPLIT, Map.of("b", false))
                .routeWithRetry("US", "USD", b -> false).tried(), List.of("c", "a"));
        Check.eq("fu2: bank going down during retry is skipped", () -> {
            PartnerRouter r = new PartnerRouter(ABC, SPLIT, null);
            return r.routeWithRetry("US", "USD", b -> { if (b.equals("c")) r.setAvailability("b", false); return false; }).tried(); },
                List.of("c", "a"));
        Check.eq("fu2: retries do not count toward split", () -> {
            PartnerRouter r = new PartnerRouter(ABC, SPLIT, null);
            Map<String, Integer> firsts = new TreeMap<>();
            for (int i = 0; i < 100; i++) firsts.merge(r.routeWithRetry("US", "USD", b -> false).tried().get(0), 1, Integer::sum);
            return firsts; }, new TreeMap<>(Map.of("a", 20, "b", 30, "c", 50)));
        Check.eq("fu2: equal-weight retries start after the first pick", () -> {
            PartnerRouter r = new PartnerRouter(ABC, null, null);
            List<List<String>> out = new ArrayList<>();
            for (int i = 0; i < 3; i++) out.add(r.routeWithRetry("US", "USD", b -> false).tried());
            return out; }, List.of(List.of("a", "b", "c"), List.of("b", "c", "a"), List.of("c", "a", "b")));
        Check.eq("fu2: callback exception propagates (outcome unknown, no blind retry)", () -> {
            List<String> calls = new ArrayList<>();
            String t = thrown(() -> new PartnerRouter(ABC, SPLIT, null).routeWithRetry("US", "USD",
                    b -> { calls.add(b); throw new IllegalStateException("timeout"); }));
            return t + " " + calls; }, "IllegalStateException [c]");
        Check.eq("fu2: concurrent retries while availability flips", () -> {
            PartnerRouter r = new PartnerRouter(ABC, SPLIT, null);
            ExecutorService ex = Executors.newFixedThreadPool(8);
            List<Future<String>> fs = new ArrayList<>();
            Random rnd = new Random(3);
            for (int i = 0; i < 2000; i++) {
                if (i % 10 == 0) { String b = List.of("a", "b").get(rnd.nextInt(2)); boolean up = rnd.nextBoolean();
                    fs.add(ex.submit(() -> { r.setAvailability(b, up); return "ok"; })); }
                fs.add(ex.submit(() -> {
                    List<String> tried = r.routeWithRetry("US", "USD", b -> false).tried();
                    return new HashSet<>(tried).size() == tried.size() && tried.size() <= 3 ? "ok" : "dup " + tried; }));
            }
            try { for (Future<String> f : fs) if (!f.get().equals("ok")) return f.get(); }
            catch (Exception e) { return e.toString(); } finally { ex.shutdown(); }
            return "ok"; }, "ok");
        Check.eq("fu2: plain route still works", () -> new PartnerRouter(prompt(), null, null).route("UK", "USD"), "symphony");
        Check.eq("fu2: null callback rejected", () -> thrown(() -> new PartnerRouter(prompt(), null, null)
                .routeWithRetry("US", "USD", null)), "IllegalArgumentException");
        Check.eq("fu2: concurrent routes keep exact split", () -> {
            PartnerRouter r = new PartnerRouter(ABC, SPLIT, null);
            ExecutorService ex = Executors.newFixedThreadPool(8);
            ConcurrentHashMap<String, Integer> m = new ConcurrentHashMap<>();
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 1000; i++) fs.add(ex.submit(() -> m.merge(r.route("US", "USD"), 1, Integer::sum)));
            try { for (Future<?> f : fs) f.get(); } catch (Exception e) { throw new RuntimeException(e); } finally { ex.shutdown(); }
            return new TreeMap<>(m); }, new TreeMap<>(Map.of("a", 200, "b", 300, "c", 500)));
    }
}
