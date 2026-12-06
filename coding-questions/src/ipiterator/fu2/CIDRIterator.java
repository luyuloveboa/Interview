package ipiterator.fu2;

/** [FU2 NEW] Addresses of a CIDR block, from the network address upward by `step`. */
public class CIDRIterator {
    private final long last, step;
    private long cur;

    public CIDRIterator(String cidr, int step) {
        String[] p = cidr.split("/");
        int prefix = Integer.parseInt(p[1]);
        long mask = prefix == 0 ? 0 : (IPv4Iterator.MAX << (32 - prefix)) & IPv4Iterator.MAX;   // left-most prefix bits
        cur = IPv4Iterator.parse(p[0]) & mask;                       // network address: host bits cleared
        last = cur | (~mask & IPv4Iterator.MAX);                     // all host bits set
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
