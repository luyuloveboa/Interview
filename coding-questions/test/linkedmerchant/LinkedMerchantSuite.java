package linkedmerchant;

import java.util.*;

/** Runs the base and follow-up test classes of Linked Merchant matching, plus shared helpers. */
public class LinkedMerchantSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        linkedmerchant.base.LinkedMerchantsTest.run();
        linkedmerchant.fu1.LinkedMerchantsTest.run();
        linkedmerchant.fu2.MerchantLinksTest.run();
    }

    /** The prompt's five merchants: [id, companyName, email, phone]. */
    public static String[][] prompt() {
        return new String[][]{
                {"m1", "Acme", "a@acme.com", "555-0100"},
                {"m2", "Acme", "billing@acme.com", "555-0199"},
                {"m3", "Beta Co", "a@acme.com", "555-0123"},
                {"m4", "Gamma", "g@gamma.com", "555-0199"},
                {"m5", "Delta", "d@delta.com", "555-0500"}};
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    /** Random records over a tiny value pool so many fields collide; "" appears as an empty field. */
    public static String[][] random(Random rnd, int n) {
        String[][] r = new String[n][];
        for (int i = 0; i < n; i++)
            r[i] = new String[]{"m" + i, pick(rnd, "A", "B", "C", "a", ""), pick(rnd, "x", "y", "z", ""), pick(rnd, "1", "2", "3", "")};
        return r;
    }

    static String pick(Random rnd, String... s) { return s[rnd.nextInt(s.length)]; }

    /** Brute force: score every pair, BFS up to maxHops. */
    public static List<String> brute(String[][] m, String src, int[] scores, long threshold, int maxHops) {
        Map<String, String[]> byId = new HashMap<>();
        for (String[] r : m) byId.put(r[0], r);
        Set<String> seen = new HashSet<>(List.of(src));
        List<String> frontier = List.of(src);
        for (int hop = 0; hop < maxHops && !frontier.isEmpty(); hop++) {
            List<String> next = new ArrayList<>();
            for (String a : frontier)
                for (String[] b : m) {
                    if (b[0].equals(a)) continue;
                    long s = 0;
                    for (int f = 1; f <= 3; f++) {
                        String x = byId.get(a)[f], y = b[f];
                        if (x != null && !x.isEmpty() && x.equals(y)) s += scores[f - 1];
                    }
                    if (s > threshold && seen.add(b[0])) next.add(b[0]);
                }
            frontier = next;
        }
        seen.remove(src);
        List<String> out = new ArrayList<>(seen);
        Collections.sort(out);
        return out;
    }
}
