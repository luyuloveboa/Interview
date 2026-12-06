package ipiterator.fu1;

/** [FU1 NEW] Walks down from endIp by `step` until it would go below 0.0.0.0. */
public class ReverseIPv4Iterator {
    private final long step;
    private long cur;                                                // long: going below 0 is just "done"

    public ReverseIPv4Iterator(String endIp, int step) {
        this.cur = IPv4Iterator.parse(endIp);
        this.step = step;
    }

    public boolean hasNext() { return cur >= 0; }

    public String next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();   // past the end: don't return a wrapped address
        String s = IPv4Iterator.format(cur);
        cur -= step;
        return s;
    }
}
