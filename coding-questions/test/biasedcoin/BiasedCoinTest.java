package biasedcoin;

import java.util.*;
import testutil.Check;

public class BiasedCoinTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
    }

    /** Base solution whose biased coin follows a script, then counts calls. */
    static class Scripted extends biasedcoin.base.Solution {
        final int[] flips;
        int at = 0;
        Scripted(int... flips) { super(0.5); this.flips = flips; }
        @Override protected int getRandom01Biased() { return flips[at++]; }
    }

    static class Counting extends biasedcoin.base.Solution {
        long calls = 0;
        Counting(double p, long seed) { super(p, new Random(seed)); }
        @Override protected int getRandom01Biased() { calls++; return super.getRandom01Biased(); }
    }

    /** The problem's validation helper: 10,000 outputs, zeros within 300 of 5000, each pair within 350 of 2499.75. */
    static String validate(java.util.function.IntSupplier gen) {
        int[] out = new int[10_000];
        int zeros = 0;
        int[] pairs = new int[4];
        for (int i = 0; i < out.length; i++) {
            out[i] = gen.getAsInt();
            if (out[i] != 0 && out[i] != 1) return "bad output " + out[i];
            if (out[i] == 0) zeros++;
            if (i > 0) pairs[out[i - 1] * 2 + out[i]]++;
        }
        if (Math.abs(zeros - 5000) >= 300) return "zeros = " + zeros;
        for (int c : pairs) if (Math.abs(c - 2499.75) >= 350) return "pairs = " + Arrays.toString(pairs);
        return "ok";
    }

    static void base() {
        Check.section("Biased coin: base (fair bit, von Neumann)");
        long seed = 1;
        for (double p : new double[]{0.5, 0.2, 0.8, 0.01, 0.99}) {
            biasedcoin.base.Solution s = new biasedcoin.base.Solution(p, new Random(seed++));
            Check.eq("validation helper, p = " + p, () -> validate(s::getRandom01Uniform), "ok");
        }
        Check.eq("script 0,1 -> 0", () -> new Scripted(0, 1).getRandom01Uniform(), 0);
        Check.eq("script 1,0 -> 1", () -> new Scripted(1, 0).getRandom01Uniform(), 1);
        Check.eq("script 0,0 / 1,1 are thrown away, then 1,0 -> 1 (6 flips used)", () -> {
            Scripted s = new Scripted(0, 0, 1, 1, 1, 0);
            return s.getRandom01Uniform() + " " + s.at;
        }, "1 6");
        Check.eq("flips are paired, never overlapped: 0,0,1,0 -> pair (0,0) then (1,0) -> 1", () -> new Scripted(0, 0, 1, 0).getRandom01Uniform(), 1);
        Check.eq("successive calls use fresh flips", () -> {
            Scripted s = new Scripted(0, 1, 1, 1, 1, 0, 0, 1);
            return "" + s.getRandom01Uniform() + s.getRandom01Uniform() + s.getRandom01Uniform();
        }, "010");
        Check.eq("expected flips per bit = 1/(p(1-p)): p = 0.2 -> 6.25 (±5%)", () -> {
            Counting c = new Counting(0.2, 9);
            for (int i = 0; i < 100_000; i++) c.getRandom01Uniform();
            return Math.abs(c.calls / 100_000.0 - 6.25) < 0.31;
        }, true);
        Check.eq("all 8 triples equally likely, p = 0.3 (±6%)", () -> {
            biasedcoin.base.Solution s = new biasedcoin.base.Solution(0.3, new Random(10));
            int[] t = new int[8];
            for (int i = 0; i < 80_000; i++) t[s.getRandom01Uniform() * 4 + s.getRandom01Uniform() * 2 + s.getRandom01Uniform()]++;
            for (int c : t) if (Math.abs(c - 10_000) > 600) return Arrays.toString(t);
            return "ok";
        }, "ok");
    }

    /** FU1 solution whose fair bits follow a script. */
    static class ScriptedBits extends biasedcoin.fu1.Solution {
        final int[] bits;
        int at = 0;
        ScriptedBits(int... bits) { super(0.5); this.bits = bits; }
        @Override public int getRandom01Uniform() { return bits[at++]; }
    }

    /** Draws `runs` values; returns "ok" if all in range and every count within 5 sigma of runs/n. */
    static String uniform(int n, double p, int runs, long seed) {
        biasedcoin.fu1.Solution s = new biasedcoin.fu1.Solution(p, new Random(seed));
        int[] cnt = new int[n];
        for (int i = 0; i < runs; i++) {
            int x = s.getRandom0NUniform(n);
            if (x < 0 || x >= n) return "out of range: " + x;
            cnt[x]++;
        }
        double mean = (double) runs / n, tol = 5 * Math.sqrt(mean);
        for (int v = 0; v < n; v++) if (Math.abs(cnt[v] - mean) > tol) return v + " seen " + cnt[v] + " times, expected ~" + mean;
        return "ok";
    }

    static void fu1() {
        Check.section("Biased coin: FU1 (uniform 0..n-1 by rejection sampling)");
        Check.eq("ex1: n = 7, p = 0.2", () -> uniform(7, 0.2, 70_000, 21), "ok");
        Check.eq("ex2: n = 8 (power of two, never rejects), p = 0.8", () -> uniform(8, 0.8, 80_000, 22), "ok");
        Check.eq("ex3: n = 10, p = 0.5", () -> uniform(10, 0.5, 100_000, 23), "ok");
        Check.eq("n = 3, p = 0.05", () -> uniform(3, 0.05, 30_000, 24), "ok");
        Check.eq("n = 1000 (just under 2^10), p = 0.3", () -> uniform(1000, 0.3, 400_000, 25), "ok");
        Check.eq("n = 1: always 0, uses no bits", () -> {
            ScriptedBits s = new ScriptedBits();
            return s.getRandom0NUniform(1) + " " + s.at;
        }, "0 0");
        Check.eq("n = 2: one bit is the answer", () -> new ScriptedBits(1).getRandom0NUniform(2), 1);
        Check.eq("n = 5: 3 bits, 111 = 7 rejected, then 011 = 3", () -> {
            ScriptedBits s = new ScriptedBits(1, 1, 1, 0, 1, 1);
            return s.getRandom0NUniform(5) + " " + s.at;
        }, "3 6");
        Check.eq("n = 5: 100 = 4 accepted (the largest value)", () -> new ScriptedBits(1, 0, 0).getRandom0NUniform(5), 4);
        Check.eq("n = 10^6: in range, mean ~ (n-1)/2, fast", () -> {
            biasedcoin.fu1.Solution s = new biasedcoin.fu1.Solution(0.4, new Random(26));
            long sum = 0, t = System.nanoTime();
            for (int i = 0; i < 20_000; i++) { int x = s.getRandom0NUniform(1_000_000); if (x < 0 || x >= 1_000_000) return false; sum += x; }
            double mean = sum / 20_000.0;
            return Math.abs(mean - 499_999.5) < 5 * 288_675 / Math.sqrt(20_000) && (System.nanoTime() - t) / 1_000_000 < 3000;
        }, true);
        Check.eq("bits per draw < 2 * bits(n-1): n = 513 (worst case, ~1.99 rounds of 10 bits)", () -> {
            ScriptedCount c = new ScriptedCount(0.5, 27);
            for (int i = 0; i < 50_000; i++) c.getRandom0NUniform(513);
            double perDraw = c.bits / 50_000.0;
            return perDraw > 18.5 && perDraw < 20.5;
        }, true);
    }

    static class ScriptedCount extends biasedcoin.fu1.Solution {
        long bits = 0;
        ScriptedCount(double p, long seed) { super(p, new Random(seed)); }
        @Override public int getRandom01Uniform() { bits++; return super.getRandom01Uniform(); }
    }
}
