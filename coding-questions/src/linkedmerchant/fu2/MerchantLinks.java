package linkedmerchant.fu2;

import java.util.*;

/**
 * Part 3 and the general follow-up: merchants have any attributes (name -> value), each attribute
 * name has a weight (missing name = weight 0), two merchants are directly linked when the sum of
 * weights of their exactly-equal attributes is strictly greater than the threshold.
 * {@link #linked(String, int)} returns every merchant within {@code maxHops} links of the source:
 * 1 = Part 2, 2 = Part 3 ("run the loop twice"), {@link #ALL} = transitive (the whole cluster).
 *
 * Built once, queried many times. A query is a BFS where each step finds a merchant's direct
 * links through the attribute index (same scoring as Part 2). Each merchant is expanded at most
 * once, so a 2-hop query never re-expands a merchant already found at hop 1.
 *
 * Hot values: if 20,000 merchants share one company name, walking that bucket once per member is
 * O(n^2). A bucket whose weight alone is above the threshold links all its members to each other,
 * so after it is walked once every member is already found: such a bucket is walked at most once
 * per query. Then a query costs O(total bucket size) when every weight beats the threshold. Weak
 * buckets (weight <= threshold) still have to be walked per merchant, because a link there depends
 * on what else the pair shares.
 *
 * Why BFS and not union-find for the transitive case: with weights, whether two merchants link
 * depends on all the attributes they share, so links must be scored pair by pair; union-find on
 * single values is only correct when one shared value is always enough (threshold below every
 * weight). BFS also handles the hop limit, which union-find cannot.
 */
public final class MerchantLinks {
    public static final int ALL = Integer.MAX_VALUE;

    private final Map<String, Map<String, String>> attrs = new HashMap<>();
    private final Map<String, Map<String, List<String>>> index = new HashMap<>();   // name -> value -> ids
    private final Map<String, Integer> weights;
    private final long threshold;

    public MerchantLinks(Map<String, Map<String, String>> merchants, Map<String, Integer> weights, long threshold) {
        if (merchants == null || weights == null) throw new IllegalArgumentException("null input");
        if (threshold < 0) throw new IllegalArgumentException("negative threshold");
        for (Map.Entry<String, Integer> w : weights.entrySet())
            if (w.getKey() == null || w.getValue() == null || w.getValue() < 0) throw new IllegalArgumentException("bad weight");
        this.weights = Map.copyOf(weights);
        this.threshold = threshold;
        List<String> ids = new ArrayList<>(merchants.keySet());
        for (String id : ids) if (id == null || id.isEmpty()) throw new IllegalArgumentException("merchant needs an id");
        Collections.sort(ids);                                      // deterministic bucket order
        for (String id : ids) {
            Map<String, String> a = merchants.get(id) == null ? Map.of() : merchants.get(id);
            Map<String, String> copy = new HashMap<>();
            for (Map.Entry<String, String> e : a.entrySet()) {
                String v = e.getValue();
                if (e.getKey() == null || v == null || v.isEmpty()) continue;         // empty never matches
                copy.put(e.getKey(), v);
                if (this.weights.getOrDefault(e.getKey(), 0) > 0)                    // zero weight can't help a score
                    index.computeIfAbsent(e.getKey(), k -> new HashMap<>()).computeIfAbsent(v, k -> new ArrayList<>()).add(id);
            }
            attrs.put(id, copy);
        }
    }

    /** Part 3 entry point with the 3 fixed fields: records are [id, companyName, email, phone]. */
    public static List<String> linked(String[][] merchants, String sourceId, int[] scores, int threshold, int maxHops) {
        if (merchants == null || scores == null || scores.length != 3) throw new IllegalArgumentException("bad input");
        String[] names = {"companyName", "email", "phone"};
        Map<String, Map<String, String>> m = new HashMap<>();
        for (String[] r : merchants) {
            if (r == null || r.length != 4) throw new IllegalArgumentException("record needs 4 fields");
            if (r[0] == null || r[0].isEmpty()) throw new IllegalArgumentException("merchant needs an id");
            Map<String, String> a = new HashMap<>();
            for (int f = 0; f < 3; f++) if (r[f + 1] != null) a.put(names[f], r[f + 1]);
            if (m.put(r[0], a) != null) throw new IllegalArgumentException("duplicate id " + r[0]);
        }
        Map<String, Integer> w = new HashMap<>();
        for (int f = 0; f < 3; f++) w.put(names[f], scores[f]);
        return new MerchantLinks(m, w, threshold).linked(sourceId, maxHops);
    }

    /**
     * Direct links of one merchant, scored through the index. {@code walked} holds the strong
     * buckets (weight alone > threshold) already walked in this query: their members are already
     * found, so they are skipped.
     */
    Set<String> direct(String id, Set<List<String>> walked) {
        Set<String> out = new HashSet<>();
        Map<String, Long> total = new HashMap<>();
        for (Map.Entry<String, String> e : attrs.get(id).entrySet()) {
            Map<String, List<String>> byValue = index.get(e.getKey());
            if (byValue == null) continue;
            List<String> bucket = byValue.get(e.getValue());
            if (bucket == null) continue;
            long w = weights.getOrDefault(e.getKey(), 0);
            if (w > threshold) {                                    // strong: every member links on this alone
                if (walked.add(bucket)) out.addAll(bucket);
                continue;
            }
            for (String other : bucket) total.merge(other, w, Long::sum);
        }
        for (Map.Entry<String, Long> e : total.entrySet()) if (e.getValue() > threshold) out.add(e.getKey());
        out.remove(id);
        return out;
    }

    public List<String> linked(String sourceId, int maxHops) {
        if (sourceId == null || !attrs.containsKey(sourceId)) throw new IllegalArgumentException("unknown source " + sourceId);
        if (maxHops < 1) throw new IllegalArgumentException("maxHops must be >= 1");
        Set<String> seen = new HashSet<>(List.of(sourceId));
        Set<List<String>> walked = Collections.newSetFromMap(new IdentityHashMap<>());
        List<String> frontier = List.of(sourceId);
        for (int hop = 0; hop < maxHops && !frontier.isEmpty(); hop++) {
            List<String> next = new ArrayList<>();
            for (String id : frontier)
                for (String n : direct(id, walked)) if (seen.add(n)) next.add(n);
            frontier = next;
        }
        seen.remove(sourceId);                                      // the source is never in the result
        List<String> out = new ArrayList<>(seen);
        Collections.sort(out);
        return out;
    }
}
