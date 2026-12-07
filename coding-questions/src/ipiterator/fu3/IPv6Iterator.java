package ipiterator.fu3;

import java.math.BigInteger;

/** [FU3 NEW] 128-bit addresses "hhhh.hhhh.(x8)", upward by `step`; 128 bits needs BigInteger. */
public class IPv6Iterator {
    static final BigInteger MAX = BigInteger.TWO.pow(128).subtract(BigInteger.ONE);   // ffff.ffff. ... .ffff
    private final BigInteger step;
    private BigInteger cur;

    public IPv6Iterator(String startIp, int step) {
        cur = new BigInteger(startIp.replace(".", ""), 16);         // 8 segments x 4 hex digits = 32 hex digits
        this.step = BigInteger.valueOf(step);
    }

    public boolean hasNext() { return cur.compareTo(MAX) <= 0; }

    public String next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();   // past the end: don't return a wrapped address
        String hex = String.format("%032x", cur);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 32; i += 4) sb.append(i > 0 ? "." : "").append(hex, i, i + 4);
        cur = cur.add(step);
        return sb.toString();
    }
}
