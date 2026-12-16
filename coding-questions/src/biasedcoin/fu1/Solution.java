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
     * [FU1 NEW] Rejection sampling: read k = bits(n-1) fair bits as a number x in [0, 2^k); keep it if x < n, else retry.
     * Every kept value has probability 1/2^k per round, so each of 0..n-1 is equally likely. Since 2^k < 2n,
     * a round succeeds with probability > 1/2: fewer than 2 rounds (2k bits) expected. n = 1 uses no bits.
     */
    public int getRandom0NUniform(int n) {
        int bits = 32 - Integer.numberOfLeadingZeros(n - 1);
        while (true) {
            int x = 0;
            for (int i = 0; i < bits; i++) x = x * 2 + getRandom01Uniform();
            if (x < n) return x;
        }
    }
}
