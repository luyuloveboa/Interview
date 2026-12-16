package biasedcoin.fu1;

import java.util.*;

public class Solution {
    private final double p;
    private final Random rnd;

    public Solution(double p) { this(p, new Random()); }

    public Solution(double p, Random rnd) { this.p = p; this.rnd = rnd; }

    /** Provided: 0 with probability p, 1 with probability 1 - p (simulated here; protected so tests can script it). */
    protected int getRandom01Biased() { return rnd.nextDouble() < p ? 0 : 1; }

    /**
     * Von Neumann: flip twice. P(0 then 1) = p(1-p) = P(1 then 0), so on a mismatch the first flip is a fair bit.
     * On 00 / 11 throw both away and retry (fresh flips, so successive outputs are independent).
     * Expected flips per bit: 2 / (2p(1-p)) = 1 / (p(1-p)).
     */
    public int getRandom01Uniform() {
        while (true) {
            int a = getRandom01Biased(), b = getRandom01Biased();
            if (a != b) return a;
        }
    }

    /**
     * [FU1 NEW] Keep v uniform in [0, c). One fair coin doubles the range: 2v + coin is uniform in [0, 2c).
     * Once c >= n: if v < n return it; otherwise v - n is still uniform in [0, c - n), so keep it instead of
     * starting over. Uses about log2(n) coins per draw. n = 1 returns 0 without a coin.
     */
    public int getRandom0NUniform(int n) {
        long v = 0, c = 1;
        while (true) {
            if (c >= n) {
                if (v < n) return (int) v;
                v -= n;                                              // rejected, but the leftover is still uniform
                c -= n;
            }
            v = 2 * v + getRandom01Uniform();
            c = 2 * c;
        }
    }
}
