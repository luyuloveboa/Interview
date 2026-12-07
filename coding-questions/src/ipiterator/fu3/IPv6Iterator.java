package ipiterator.fu3;

/**
 * [FU3 NEW] 128-bit addresses "hhhh.hhhh.(x8)", upward by `step`.
 * 128 bits don't fit in a long, so keep the 8 segments as 8 numbers (each 0..65535 = one base-65536 digit)
 * and add `step` like column addition on paper: rightmost segment first, carry to the left.
 */
public class IPv6Iterator {
    private final int[] seg = new int[8];                            // seg[0] = leftmost segment
    private final int step;
    private boolean done;                                            // stepped past ffff.ffff. ... .ffff

    public IPv6Iterator(String startIp, int step) {
        String[] p = startIp.split("\\.");
        for (int i = 0; i < 8; i++) seg[i] = Integer.parseInt(p[i], 16);   // "00ff" -> 255
        this.step = step;
    }

    public boolean hasNext() { return !done; }

    public String next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();   // past the end: don't return a wrapped address
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(i > 0 ? "." : "").append(String.format("%04x", seg[i]));   // 255 -> "00ff"

        long carry = step;                                           // long: 65535 + step can't overflow
        for (int i = 7; i >= 0 && carry > 0; i--) {
            long sum = seg[i] + carry;
            seg[i] = (int) (sum % 65536);                            // what stays in this segment
            carry = sum / 65536;                                     // what moves one segment left
        }
        if (carry > 0) done = true;                                  // carried out of the leftmost segment: past the max
        return sb.toString();
    }
}
