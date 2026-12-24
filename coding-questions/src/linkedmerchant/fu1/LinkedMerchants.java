package linkedmerchant.fu1;

import java.util.*;

/**
 * Part 2: each field has a score (e.g. companyName 20, email 30, phone 50). The match score of two
 * merchants is the sum of the scores of the fields whose values are exactly equal (non-empty).
 * Two merchants match only when that sum is strictly greater than the threshold.
 *
 * Same index as Part 1. For the source we walk the bucket of each of its values and add that
 * field's score to a running total per candidate; candidates with total > threshold are linked.
 * Merchants that share no value score 0 and can never exceed a threshold >= 0, so skipping them
 * is exact. That is why a negative threshold (or score) is rejected: with -1 every merchant would
 * match, and the index would no longer be enough.
 */
public final class LinkedMerchants {
    public record Merchant(String id, String companyName, String email, String phone) {
        String field(int i) { return i == 0 ? companyName : i == 1 ? email : phone; }
    }

    static final int FIELDS = 3;

    private LinkedMerchants() {}

    public static List<String> linked(List<Merchant> merchants, String sourceId, int[] scores, int threshold) {
        if (merchants == null || sourceId == null || scores == null) throw new IllegalArgumentException("null input");
        if (scores.length != FIELDS) throw new IllegalArgumentException("need 3 scores");
        for (int s : scores) if (s < 0) throw new IllegalArgumentException("negative score");
        if (threshold < 0) throw new IllegalArgumentException("negative threshold");

        Map<String, Merchant> byId = new HashMap<>();
        List<Map<String, List<String>>> index = new ArrayList<>();
        for (int f = 0; f < FIELDS; f++) index.add(new HashMap<>());
        for (Merchant m : merchants) {
            if (m == null || m.id() == null || m.id().isEmpty()) throw new IllegalArgumentException("merchant needs an id");
            if (byId.putIfAbsent(m.id(), m) != null) throw new IllegalArgumentException("duplicate id " + m.id());
            for (int f = 0; f < FIELDS; f++) {
                String v = m.field(f);
                if (v != null && !v.isEmpty()) index.get(f).computeIfAbsent(v, k -> new ArrayList<>()).add(m.id());
            }
        }
        Merchant src = byId.get(sourceId);
        if (src == null) throw new IllegalArgumentException("unknown source " + sourceId);

        Map<String, Long> total = new HashMap<>();                // long: three scores near Integer.MAX_VALUE must not wrap
        for (int f = 0; f < FIELDS; f++) {
            String v = src.field(f);
            if (v == null || v.isEmpty() || scores[f] == 0) continue;
            for (String id : index.get(f).getOrDefault(v, List.of())) total.merge(id, (long) scores[f], Long::sum);
        }
        total.remove(sourceId);
        TreeSet<String> out = new TreeSet<>();
        for (Map.Entry<String, Long> e : total.entrySet()) if (e.getValue() > threshold) out.add(e.getKey());
        return new ArrayList<>(out);
    }
}
