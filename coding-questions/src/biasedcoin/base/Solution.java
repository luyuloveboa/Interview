package biasedcoin.base;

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
}
