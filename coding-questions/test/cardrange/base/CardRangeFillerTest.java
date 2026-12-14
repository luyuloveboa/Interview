package cardrange.base;

import cardrange.Brute;
import testutil.Check;
import java.util.*;

public final class CardRangeFillerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Card range base");
        Check.eq("base: example fills both ends", () -> CardRangeFiller.fill("777777", List.of(
                "1000000000,3999999999,VISA", "4000000000,5999999999,MASTERCARD")),
            List.of("7777770000000000,7777773999999999,VISA", "7777774000000000,7777779999999999,MASTERCARD"));
        Check.eq("base: middle gap goes to the left neighbour", () -> CardRangeFiller.fill("123456", List.of(
                "6000000000,9999999999,AMEX", "0000000000,1999999999,VISA")),
            List.of("1234560000000000,1234565999999999,VISA", "1234566000000000,1234569999999999,AMEX"));
        Check.eq("base: full single interval unchanged", () -> CardRangeFiller.fill("400000", List.of(
                "0000000000,9999999999,VISA")), List.of("4000000000000000,4000009999999999,VISA"));
        Check.eq("base: single point grows to the whole range", () -> CardRangeFiller.fill("400000", List.of(
                "5000000000,5000000000,VISA")), List.of("4000000000000000,4000009999999999,VISA"));
        Check.eq("base: same-brand neighbours are kept apart", () -> CardRangeFiller.fill("400000", List.of(
                "0000000000,0000000009,VISA", "0000000010,9999999999,VISA")),
            List.of("4000000000000000,4000000000000009,VISA", "4000000000000010,4000009999999999,VISA"));
        Check.eq("base: no lines gives no intervals", () -> CardRangeFiller.fill("400000", List.of()), List.of());
        Check.eq("base: overlap rejected", () -> thrown(() -> CardRangeFiller.fill("400000", List.of(
                "0000000000,0000000010,VISA", "0000000010,0000000020,AMEX"))), "IllegalArgumentException");
        Check.eq("base: bad BIN rejected", () -> thrown(() -> CardRangeFiller.fill("40000", List.of())), "IllegalArgumentException");
        Check.eq("base: short offset rejected", () -> thrown(() -> CardRangeFiller.fill("400000", List.of("1,2,VISA"))), "IllegalArgumentException");
        Check.eq("base: start > end rejected", () -> thrown(() -> CardRangeFiller.fill("400000", List.of(
                "0000000005,0000000004,VISA"))), "IllegalArgumentException");
        Check.eq("base: bad brand rejected", () -> thrown(() -> CardRangeFiller.fill("400000", List.of(
                "0000000000,0000000004,VI SA"))), "IllegalArgumentException");
        Check.eq("base: random against brute force", CardRangeFillerTest::random, "ok");
    }

    static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static String random() {
        Random rnd = new Random(7);
        String[] brands = {"VISA", "MC", "AMEX"};
        for (int iter = 0; iter < 2000; iter++) {
            int size = 1 + rnd.nextInt(30);
            List<long[]> ranges = new ArrayList<>();
            List<String> names = new ArrayList<>();
            int x = rnd.nextInt(3);
            while (x < size) {                                   // disjoint, random gaps
                int len = 1 + rnd.nextInt(4);
                long e = Math.min(size - 1, x + len - 1);
                ranges.add(new long[]{x, e});
                names.add(brands[rnd.nextInt(brands.length)]);
                x = (int) e + 1 + rnd.nextInt(3);
            }
            List<String> lines = new ArrayList<>();
            for (int i = 0; i < ranges.size(); i++) lines.add(Brute.line(ranges.get(i)[0], ranges.get(i)[1], names.get(i)));
            Collections.shuffle(lines, rnd);
            List<String> want = Brute.fill("555555", ranges, names, size, false);
            List<String> got = CardRangeFiller.fill("555555", lines);
            if (!want.equals(got)) return "iter " + iter + " lines " + lines + " want " + want + " got " + got;
        }
        return "ok";
    }
}
