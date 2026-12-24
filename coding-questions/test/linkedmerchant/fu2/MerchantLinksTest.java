package linkedmerchant.fu2;

import testutil.Check;
import java.util.*;
import static linkedmerchant.LinkedMerchantSuite.*;

public final class MerchantLinksTest {
    public static void main(String[] args) { run(); }

    static final int[] S = {20, 30, 50};

    public static void run() {
        Check.section("Linked merchant FU2");
        Check.eq("fu2: prompt example 1 (1 hop)", () -> MerchantLinks.linked(prompt(), "m1", S, 0, 1), List.of("m2", "m3"));
        Check.eq("fu2: prompt example 2 (threshold 20)", () -> MerchantLinks.linked(prompt(), "m1", S, 20, 1), List.of("m3"));
        Check.eq("fu2: prompt example 3 (2 hops reaches m4)", () -> MerchantLinks.linked(prompt(), "m1", S, 0, 2), List.of("m2", "m3", "m4"));
        Check.eq("fu2: a chain stops at the hop limit", () -> {
            String[][] chain = {{"a", "n1", "e1", "p1"}, {"b", "n1", "e2", "p2"}, {"c", "n2", "e2", "p3"}, {"d", "n3", "e3", "p3"}};
            return List.of(MerchantLinks.linked(chain, "a", S, 0, 2), MerchantLinks.linked(chain, "a", S, 0, MerchantLinks.ALL)); },
                List.of(List.of("b", "c"), List.of("b", "c", "d")));
        Check.eq("fu2: source is excluded even when a hop-1 merchant links back", () ->
                MerchantLinks.linked(prompt(), "m2", S, 0, 2), List.of("m1", "m3", "m4"));
        Check.eq("fu2: hop 2 uses the threshold too", () -> MerchantLinks.linked(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "e", "q"}, {"c", "x", "e", "z"}}, "a", S, 40, 2), List.of("b"));
        Check.eq("fu2: statement example 3 (generic attributes, transitive)", () -> new MerchantLinks(Map.of(
                "a", Map.of("bank", "B1"), "b", Map.of("bank", "B1", "device", "D1"),
                "c", Map.of("device", "D1", "ip", "I1"), "d", Map.of("ip", "I1")),
                Map.of("bank", 5, "device", 4), 3).linked("c", MerchantLinks.ALL), List.of("a", "b"));
        Check.eq("fu2: missing attribute shares nothing", () -> new MerchantLinks(Map.of(
                "a", Map.of("email", "x"), "b", Map.of("phone", "x")), Map.of("email", 1, "phone", 1), 0).linked("a", 1), List.of());
        Check.eq("fu2: unweighted attribute ignored", () -> new MerchantLinks(Map.of(
                "a", Map.of("ip", "1"), "b", Map.of("ip", "1")), Map.of("email", 1), 0).linked("a", MerchantLinks.ALL), List.of());
        Check.eq("fu2: merchant with no attributes", () -> new MerchantLinks(Map.of(
                "a", Map.of(), "b", Map.of("x", "1")), Map.of("x", 1), 0).linked("a", MerchantLinks.ALL), List.of());
        Check.eq("fu2: one query reused", () -> {
            MerchantLinks ml = new MerchantLinks(Map.of("a", Map.of("e", "1"), "b", Map.of("e", "1"), "c", Map.of("e", "2")), Map.of("e", 1), 0);
            return List.of(ml.linked("a", 1), ml.linked("b", 1), ml.linked("c", 1)); },
                List.of(List.of("b"), List.of("a"), List.of()));
        Check.eq("fu2: maxHops 0 rejected", () -> thrown(() -> MerchantLinks.linked(prompt(), "m1", S, 0, 0)), "IllegalArgumentException");
        Check.eq("fu2: unknown source", () -> thrown(() -> MerchantLinks.linked(prompt(), "zz", S, 0, 1)), "IllegalArgumentException");
        Check.eq("fu2: duplicate id", () -> thrown(() -> MerchantLinks.linked(new String[][]{
                {"a", "n", "e", "p"}, {"a", "n", "e", "p"}}, "a", S, 0, 1)), "IllegalArgumentException");
        Check.eq("fu2: negative weight rejected", () -> thrown(() -> new MerchantLinks(Map.of(), Map.of("e", -1), 0)),
                "IllegalArgumentException");
        Check.eq("fu2: matches brute force for 1, 2 and all hops", () -> {
            Random rnd = new Random(3);
            for (int t = 0; t < 600; t++) {
                String[][] m = random(rnd, 1 + rnd.nextInt(14));
                String src = m[rnd.nextInt(m.length)][0];
                int[] sc = {rnd.nextInt(4) * 10, rnd.nextInt(4) * 10, rnd.nextInt(4) * 10};
                int th = rnd.nextInt(6) * 10;
                int hops = new int[]{1, 2, 3, MerchantLinks.ALL}[rnd.nextInt(4)];
                if (!MerchantLinks.linked(m, src, sc, th, hops).equals(brute(m, src, sc, th, hops))) return "mismatch at " + t;
            }
            return "ok"; }, "ok");
        Check.eq("fu2: 20,000 merchants on one hot value under 3 s", () -> {
            String[][] m = new String[20000][];
            for (int i = 0; i < 20000; i++) m[i] = new String[]{"m" + i, "Same", "e" + i, "p" + i};
            long t0 = System.nanoTime();
            int n = MerchantLinks.linked(m, "m0", S, 0, MerchantLinks.ALL).size();
            return (System.nanoTime() - t0) < 3_000_000_000L ? n : "slow"; }, 19999);
        Check.eq("fu2: null id rejected", () -> thrown(() -> MerchantLinks.linked(new String[][]{
                {null, "n", "e", "p"}}, "a", S, 0, 1)), "IllegalArgumentException");
        Check.eq("fu2: null id in attribute map rejected", () -> {
            Map<String, Map<String, String>> m = new HashMap<>();
            m.put(null, Map.of("e", "1")); m.put("a", Map.of("e", "1"));
            return thrown(() -> new MerchantLinks(m, Map.of("e", 1), 0)); }, "IllegalArgumentException");
        Check.eq("fu2: generic attributes match brute force", () -> {
            Random rnd = new Random(4);
            String[] names = {"email", "phone", "bank", "device", "ip"};
            for (int t = 0; t < 500; t++) {
                int n = 1 + rnd.nextInt(12);
                Map<String, Map<String, String>> m = new HashMap<>();
                for (int i = 0; i < n; i++) {
                    Map<String, String> a = new HashMap<>();
                    for (String nm : names) if (rnd.nextInt(3) > 0) a.put(nm, String.valueOf(rnd.nextInt(3)));
                    m.put("m" + i, a);
                }
                Map<String, Integer> w = new HashMap<>();
                for (String nm : names) if (rnd.nextInt(4) > 0) w.put(nm, rnd.nextInt(4));
                int th = rnd.nextInt(6);
                int hops = new int[]{1, 2, MerchantLinks.ALL}[rnd.nextInt(3)];
                String src = "m" + rnd.nextInt(n);
                // brute force over all pairs
                Set<String> seen = new HashSet<>(List.of(src));
                List<String> fr = List.of(src);
                for (int h = 0; h < hops && !fr.isEmpty(); h++) {
                    List<String> nx = new ArrayList<>();
                    for (String x : fr) for (String y : m.keySet()) {
                        if (x.equals(y)) continue;
                        long sc = 0;
                        for (Map.Entry<String, String> e : m.get(x).entrySet())
                            if (e.getValue().equals(m.get(y).get(e.getKey()))) sc += w.getOrDefault(e.getKey(), 0);
                        if (sc > th && seen.add(y)) nx.add(y);
                    }
                    fr = nx;
                }
                seen.remove(src);
                List<String> exp = new ArrayList<>(seen); Collections.sort(exp);
                if (!new MerchantLinks(m, w, th).linked(src, hops).equals(exp)) return "mismatch at " + t;
            }
            return "ok"; }, "ok");
    }
}
