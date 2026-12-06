package ipiterator.base;

public class IPv4Iterator {
    static final long MAX = (1L << 32) - 1;                          // 255.255.255.255
    private long cur;                                                // long: no overflow past MAX

    public IPv4Iterator(String startIp) { cur = parse(startIp); }

    public boolean hasNext() { return cur <= MAX; }

    public String next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();   // past the end: don't return a wrapped address
        return format(cur++);
    }

    /** "A.B.C.D" -> the 32-bit unsigned value. */
    static long parse(String ip) {
        long v = 0;
        for (String part : ip.split("\\.")) v = (v << 8) | Integer.parseInt(part);
        return v;
    }

    static String format(long v) {
        return (v >>> 24 & 255) + "." + (v >>> 16 & 255) + "." + (v >>> 8 & 255) + "." + (v & 255);
    }
}
