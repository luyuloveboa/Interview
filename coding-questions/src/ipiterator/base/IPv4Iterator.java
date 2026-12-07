package ipiterator.base;

public class IPv4Iterator {
    static final long MAX = 256L * 256 * 256 * 256 - 1;              // 255.255.255.255 = 4294967295
    private long cur;                                                // long: no overflow past MAX

    public IPv4Iterator(String startIp) { cur = parse(startIp); }

    public boolean hasNext() { return cur <= MAX; }

    public String next() {
        if (!hasNext()) throw new java.util.NoSuchElementException();   // past the end: don't return a wrapped address
        return format(cur++);
    }

    /** "A.B.C.D" -> one number: the address is a 4-digit number in base 256 (like "123" = (1*10 + 2)*10 + 3). */
    static long parse(String ip) {
        long v = 0;
        for (String part : ip.split("\\.")) v = v * 256 + Integer.parseInt(part);
        return v;
    }

    /** The reverse: peel off base-256 digits from the right (% 256 = last octet, / 256 drops it). */
    static String format(long v) {
        String s = String.valueOf(v % 256);
        for (int i = 0; i < 3; i++) {
            v /= 256;
            s = v % 256 + "." + s;
        }
        return s;
    }
}
