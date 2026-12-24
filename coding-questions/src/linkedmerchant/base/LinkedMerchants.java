package linkedmerchant.base;

import java.util.*;

/**
 * Part 1: return every merchant that shares at least one of companyName, email or phone with the
 * source merchant. Values are compared exactly (case-sensitive, no trimming); an empty or null
 * value never matches anything.
 *
 * One pass builds an index field -> value -> ids, so a query only touches merchants that share a
 * value with the source instead of comparing it with all n merchants. Each call is O(n + k log k),
 * where k is the number of merchants that share a value with the source (the index is rebuilt per call;
 * keep it in a class, as FU2 does, when there are many queries).
 */
public final class LinkedMerchants {
    public record Merchant(String id, String companyName, String email, String phone) {
        String field(int i) { return i == 0 ? companyName : i == 1 ? email : phone; }
    }

    static final int FIELDS = 3;

    private LinkedMerchants() {}

    public static List<String> linked(List<Merchant> merchants, String sourceId) {
        if (merchants == null || sourceId == null) throw new IllegalArgumentException("null input");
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
        TreeSet<String> out = new TreeSet<>();                    // sorted by String.compareTo: "m10" < "m2"
        for (int f = 0; f < FIELDS; f++) {
            String v = src.field(f);
            if (v == null || v.isEmpty()) continue;
            out.addAll(index.get(f).getOrDefault(v, List.of()));
        }
        out.remove(sourceId);
        return new ArrayList<>(out);
    }
}
