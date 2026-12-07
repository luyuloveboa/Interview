package ipiterator.fu2;

/** [FU2 NEW] Addresses of a CIDR block, from the network address upward by `step`. */
public class CIDRIterator {
    private final long last, step;
    private long cur;

    public CIDRIterator(String cidr, int step) {
        String[] p = cidr.split("/");
        long size = 1;                                               // addresses in the block: 2^(32 - prefix)
        for (int i = Integer.parseInt(p[1]); i < 32; i++) size *= 2;    // /0 -> 2^32, fits a long
        cur = IPv4Iterator.parse(p[0]) / size * size;                // network address: round down to the block start
        last = cur + size - 1;
        this.step = step;
    }

    public boolean hasNext() { return cur <= last; }

    public String next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();   // past the end: don't return a wrapped address
        String s = IPv4Iterator.format(cur);
        cur += step;                                                 // long: can't overflow past 2^32
        return s;
    }
}
