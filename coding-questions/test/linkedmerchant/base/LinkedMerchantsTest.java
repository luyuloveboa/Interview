package linkedmerchant.base;

import testutil.Check;
import java.util.*;
import linkedmerchant.base.LinkedMerchants.Merchant;
import static linkedmerchant.LinkedMerchantSuite.*;

public final class LinkedMerchantsTest {
    public static void main(String[] args) { run(); }

    static List<Merchant> of(String[][] rows) {
        List<Merchant> out = new ArrayList<>();
        for (String[] r : rows) out.add(new Merchant(r[0], r[1], r[2], r[3]));
        return out;
    }

    public static void run() {
        Check.section("Linked merchant base");
        Check.eq("base: prompt m1 -> name and email matches", () -> LinkedMerchants.linked(of(prompt()), "m1"), List.of("m2", "m3"));
        Check.eq("base: prompt m2 -> name and phone", () -> LinkedMerchants.linked(of(prompt()), "m2"), List.of("m1", "m4"));
        Check.eq("base: no match", () -> LinkedMerchants.linked(of(prompt()), "m5"), List.of());
        Check.eq("base: case-sensitive, no trim", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "Acme", "e", "p"}, {"b", "acme", "E", "p "}, {"c", "Acme ", "e ", "P"}}), "a"), List.of());
        Check.eq("base: empty and null never match", () -> LinkedMerchants.linked(List.of(
                new Merchant("a", "", null, "1"), new Merchant("b", "", null, "2")), "a"), List.of());
        Check.eq("base: matching on several fields listed once", () -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"b", "n", "e", "p"}}), "a"), List.of("b"));
        Check.eq("base: string sort order m10 < m2", () -> LinkedMerchants.linked(of(new String[][]{
                {"s", "n", "e1", "p1"}, {"m2", "n", "e2", "p2"}, {"m10", "n", "e3", "p3"}}), "s"), List.of("m10", "m2"));
        Check.eq("base: only direct matches (no 2 hops)", () -> LinkedMerchants.linked(of(prompt()), "m1").contains("m4"), false);
        Check.eq("base: unknown source", () -> thrown(() -> LinkedMerchants.linked(of(prompt()), "zz")), "IllegalArgumentException");
        Check.eq("base: duplicate id", () -> thrown(() -> LinkedMerchants.linked(of(new String[][]{
                {"a", "n", "e", "p"}, {"a", "x", "y", "z"}}), "a")), "IllegalArgumentException");
        Check.eq("base: single merchant", () -> LinkedMerchants.linked(of(new String[][]{{"a", "n", "e", "p"}}), "a"), List.of());
        Check.eq("base: matches brute force on random inputs", () -> {
            Random rnd = new Random(1);
            for (int t = 0; t < 300; t++) {
                String[][] m = random(rnd, 1 + rnd.nextInt(12));
                String src = m[rnd.nextInt(m.length)][0];
                if (!LinkedMerchants.linked(of(m), src).equals(brute(m, src, new int[]{1, 1, 1}, 0, 1))) return "mismatch at " + t;
            }
            return "ok"; }, "ok");
    }
}
