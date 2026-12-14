package cardrange.fu2;

import cardrange.Brute;
import testutil.Check;
import java.util.*;

public final class CardRangeIndexTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Card range FU2");
        Check.eq("fu2: lookups across two BINs", () -> {
            CardRangeIndex idx = new CardRangeIndex();
            idx.put("777777", List.of("1000000000,3999999999,VISA", "4000000000,5999999999,MASTERCARD"));
            idx.put("400000", List.of("0000000000,9999999999,AMEX"));
            return List.of(idx.brandOf("7777770000000000"), idx.brandOf("7777773999999999"),
                    idx.brandOf("7777774000000000"), idx.brandOf("7777779999999999"),
                    idx.brandOf("4000001234567890"), String.valueOf(idx.brandOf("4000010000000000")));
        }, List.of("VISA", "VISA", "MASTERCARD", "MASTERCARD", "AMEX", "null"));
        Check.eq("fu2: put replaces a BIN", () -> {
            CardRangeIndex idx = new CardRangeIndex();
            idx.put("123456", List.of("0000000000,0000000009,VISA", "0000000010,0000000019,MC"));
            idx.put("123456", List.of("0000000000,9999999999,AMEX"));
            return idx.brandOf("1234560000000015") + "," + idx.size();
        }, "AMEX,1");
        Check.eq("fu2: empty put removes a BIN", () -> {
            CardRangeIndex idx = new CardRangeIndex();
            idx.put("123456", List.of("0000000000,9999999999,AMEX"));
            idx.put("123457", List.of("0000000000,9999999999,VISA"));
            idx.put("123456", List.of());
            return idx.brandOf("1234560000000001") + "," + idx.brandOf("1234570000000001");
        }, "null,VISA");
        Check.eq("fu2: bad input leaves the index unchanged", () -> {
            CardRangeIndex idx = new CardRangeIndex();
            idx.put("123456", List.of("0000000000,9999999999,AMEX"));
            try { idx.put("123456", List.of("0000000000,0000000001,VISA", "bad")); } catch (IllegalArgumentException e) { }
            return idx.brandOf("1234569999999999");
        }, "AMEX");
        Check.eq("fu2: bad card rejected", () -> {
            try { new CardRangeIndex().brandOf("123"); return "no exception"; }
            catch (IllegalArgumentException e) { return "IllegalArgumentException"; }
        }, "IllegalArgumentException");
        Check.eq("fu2: random against brute force", CardRangeIndexTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(3);
        String[] brands = {"VISA", "MC", "AMEX"};
        String[] bins = {"100000", "100001", "555555"};
        for (int iter = 0; iter < 500; iter++) {
            CardRangeIndex idx = new CardRangeIndex();
            Map<String, List<String>> model = new HashMap<>();
            int size = 1 + rnd.nextInt(20);
            for (int op = 0; op < 6; op++) {
                String bin = bins[rnd.nextInt(bins.length)];
                int n = rnd.nextInt(5);
                List<long[]> ranges = new ArrayList<>();
                List<String> names = new ArrayList<>();
                List<String> lines = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    long a = rnd.nextInt(size), b = rnd.nextInt(size);
                    String br = brands[rnd.nextInt(brands.length)];
                    ranges.add(new long[]{Math.min(a, b), Math.max(a, b)});
                    names.add(br);
                    lines.add(Brute.line(Math.min(a, b), Math.max(a, b), br));
                }
                idx.put(bin, lines);
                model.put(bin, Brute.fill(bin, ranges, names, size, true));
                for (int q = 0; q < 10; q++) {
                    String qb = bins[rnd.nextInt(bins.length)];
                    long off = rnd.nextInt(4) == 0 ? 9_999_999_999L - rnd.nextInt(3) : rnd.nextInt(size + 2);
                    String card = qb + String.format("%010d", off);
                    String want = null;
                    for (String seg : model.getOrDefault(qb, List.of())) {
                        String[] p = seg.split(",");
                        if (p[0].compareTo(card) <= 0 && card.compareTo(p[1]) <= 0) want = p[2];
                    }
                    String got = idx.brandOf(card);
                    if (!Objects.equals(want, got)) return "iter " + iter + " card " + card + " want " + want + " got " + got;
                }
            }
        }
        return "ok";
    }
}
