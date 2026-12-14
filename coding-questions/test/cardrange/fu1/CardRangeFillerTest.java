package cardrange.fu1;

import cardrange.Brute;
import testutil.Check;
import java.util.*;

public final class CardRangeFillerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Card range FU1");
        Check.eq("fu1: example still works", () -> CardRangeFiller.fill("777777", List.of(
                "1000000000,3999999999,VISA", "4000000000,5999999999,MASTERCARD")),
            List.of("7777770000000000,7777773999999999,VISA", "7777774000000000,7777779999999999,MASTERCARD"));
        Check.eq("fu1: later line splits an earlier one", () -> CardRangeFiller.fill("400000", List.of(
                "0000000000,9999999999,VISA", "0000000100,0000000199,AMEX")),
            List.of("4000000000000000,4000000000000099,VISA", "4000000000000100,4000000000000199,AMEX",
                    "4000000000000200,4000009999999999,VISA"));
        Check.eq("fu1: later line covers earlier ones", () -> CardRangeFiller.fill("400000", List.of(
                "0000000010,0000000020,AMEX", "0000000030,0000000040,MC", "0000000000,0000000050,VISA")),
            List.of("4000000000000000,4000009999999999,VISA"));
        Check.eq("fu1: overlap on the right edge", () -> CardRangeFiller.fill("400000", List.of(
                "0000000000,0000000020,VISA", "0000000015,0000000030,MC")),
            List.of("4000000000000000,4000000000000014,VISA", "4000000000000015,4000009999999999,MC"));
        Check.eq("fu1: same brand across a gap merges", () -> CardRangeFiller.fill("400000", List.of(
                "0000000000,0000000009,VISA", "0000000020,0000000029,VISA")),
            List.of("4000000000000000,4000009999999999,VISA"));
        Check.eq("fu1: input order decides, not position", () -> CardRangeFiller.fill("400000", List.of(
                "0000000050,0000000060,MC", "0000000000,0000000055,VISA")),
            List.of("4000000000000000,4000000000000055,VISA", "4000000000000056,4000009999999999,MC"));
        Check.eq("fu1: top of range", () -> CardRangeFiller.fill("999999", List.of(
                "9999999999,9999999999,AMEX", "0000000000,9999999998,VISA")),
            List.of("9999990000000000,9999999999999998,VISA", "9999999999999999,9999999999999999,AMEX"));
        Check.eq("fu1: random against brute force", CardRangeFillerTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(11);
        String[] brands = {"VISA", "MC", "AMEX"};
        for (int iter = 0; iter < 3000; iter++) {
            int size = 1 + rnd.nextInt(25);
            int n = rnd.nextInt(7);
            List<long[]> ranges = new ArrayList<>();
            List<String> names = new ArrayList<>();
            List<String> lines = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                long a = rnd.nextInt(size), b = rnd.nextInt(size);
                long s = Math.min(a, b), e = Math.max(a, b);
                String br = brands[rnd.nextInt(brands.length)];
                ranges.add(new long[]{s, e});
                names.add(br);
                lines.add(Brute.line(s, e, br));
            }
            List<String> want = Brute.fill("424242", ranges, names, size, true);
            List<String> got = CardRangeFiller.fill("424242", lines);
            if (!want.equals(got)) return "iter " + iter + " lines " + lines + " want " + want + " got " + got;
        }
        return "ok";
    }
}
