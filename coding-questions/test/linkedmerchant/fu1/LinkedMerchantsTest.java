package linkedmerchant.fu1;

import testutil.Check;
import java.util.*;
import linkedmerchant.fu1.LinkedMerchants.Merchant;
import static linkedmerchant.LinkedMerchantSuite.*;

public final class LinkedMerchantsTest {
    public static void main(String[] args) { run(); }

    static List<Merchant> of(String[][] rows) {
        List<Merchant> out = new ArrayList<>();
        for (String[] r : rows) out.add(new Merchant(r[0], r[1], r[2], r[3]));
        return out;
    }

    static final int[] S = {20, 30, 50};

    public static void run() {
        Check.section("Linked merchant FU1");
        Check.eq("fu1: threshold 0 = any field", () -> LinkedMerchants.linked(of(prompt()), "m1", S, 0), List.of("m2", "m3"));
        Check.eq("fu1: score equal to threshold does not count", () -> LinkedMerchants.linked(of(prompt()), "m1", S, 20), List.of("m3"));
        Check.eq("fu1: scores add up", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "e", "x"}, {"c", "x", "e", "x"}}), "a", S, 30), List.of("b"));
        Check.eq("fu1: all three fields = 100", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "e", "p"}}), "a", S, 99), List.of("b"));
        Check.eq("fu1: above max score -> nothing", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "e", "p"}}), "a", S, 100), List.of());
        Check.eq("fu1: zero-score field never helps", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "x", "y"}}), "a", new int[]{0, 30, 50}, 0), List.of());
        Check.eq("fu1: empty fields never match", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "", "", "p"}, {"b", "", "", "q"}}), "a", S, 0), List.of());
        Check.eq("fu1: huge scores do not overflow", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "e", "p"}}), "a",
                new int[]{Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE}, Integer.MAX_VALUE), List.of("b"));
        Check.eq("fu1: negative threshold rejected", () -> thrown(() -> LinkedMerchants.linked(of(prompt()), "m1", S, -1)),
                "IllegalArgumentException");
        Check.eq("fu1: negative score rejected", () -> thrown(() -> LinkedMerchants.linked(of(prompt()), "m1", new int[]{-1, 1, 1}, 0)),
                "IllegalArgumentException");
        Check.eq("fu1: wrong score count rejected", () -> thrown(() -> LinkedMerchants.linked(of(prompt()), "m1", new int[]{1, 1}, 0)),
                "IllegalArgumentException");
        Check.eq("fu1: unknown source", () -> thrown(() -> LinkedMerchants.linked(of(prompt()), "x", S, 0)), "IllegalArgumentException");
        Check.eq("fu1: matches brute force on random inputs", () -> {
            Random rnd = new Random(2);
            for (int t = 0; t < 500; t++) {
                String[][] m = random(rnd, 1 + rnd.nextInt(12));
                String src = m[rnd.nextInt(m.length)][0];
                int[] sc = {rnd.nextInt(4) * 10, rnd.nextInt(4) * 10, rnd.nextInt(4) * 10};
                int th = rnd.nextInt(8) * 10;
                if (!LinkedMerchants.linked(of(m), src, sc, th).equals(brute(m, src, sc, th, 1))) return "mismatch at " + t;
            }
            return "ok"; }, "ok");
    }
}
