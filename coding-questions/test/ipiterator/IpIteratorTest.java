package ipiterator;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.*;
import testutil.Check;

public class IpIteratorTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsReference();
    }

    /** Calls next() n times, then reports hasNext(): "[a, b, c] hasNext=false". */
    static String take(Object it, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add((String) call(it, "next"));
        return out + " hasNext=" + call(it, "hasNext");
    }

    /** Drains the iterator (at most `limit` items) and returns how many it produced plus the last one. */
    static String drain(Object it, int limit) {
        int n = 0;
        String last = null;
        while ((Boolean) call(it, "hasNext") && n < limit) { last = (String) call(it, "next"); n++; }
        return n + " last=" + last;
    }

    /** Drain the iterator, then call next() once more: must throw NoSuchElementException. */
    static String pastEnd(Object it) {
        while ((Boolean) call(it, "hasNext")) call(it, "next");
        try { return "returned " + call(it, "next"); } catch (NoSuchElementException e) { return "NoSuchElementException"; }
    }

    static Object call(Object t, String name) {
        try {
            Method m = t.getClass().getMethod(name);
            return m.invoke(t);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    static void base() {
        Check.section("IP iterator: base (IPv4 forward)");
        Check.eq("ex", () -> take(new ipiterator.base.IPv4Iterator("255.255.255.253"), 3),
                "[255.255.255.253, 255.255.255.254, 255.255.255.255] hasNext=false");
        Check.eq("starts at 0.0.0.0", () -> take(new ipiterator.base.IPv4Iterator("0.0.0.0"), 2), "[0.0.0.0, 0.0.0.1] hasNext=true");
        Check.eq("first address is exactly startIp", () -> take(new ipiterator.base.IPv4Iterator("10.20.30.40"), 1), "[10.20.30.40] hasNext=true");
        Check.eq("carry into the 3rd octet", () -> take(new ipiterator.base.IPv4Iterator("1.2.3.255"), 2), "[1.2.3.255, 1.2.4.0] hasNext=true");
        Check.eq("carry through every octet", () -> take(new ipiterator.base.IPv4Iterator("9.255.255.255"), 2), "[9.255.255.255, 10.0.0.0] hasNext=true");
        Check.eq("only the maximum is left", () -> take(new ipiterator.base.IPv4Iterator("255.255.255.255"), 1), "[255.255.255.255] hasNext=false");
        Check.eq("hasNext before any next()", () -> call(new ipiterator.base.IPv4Iterator("255.255.255.255"), "hasNext"), true);
        Check.eq("no leading zeros in octets", () -> take(new ipiterator.base.IPv4Iterator("010.000.000.009"), 2), "[10.0.0.9, 10.0.0.10] hasNext=true");
        Check.eq("high octet >= 128 (unsigned)", () -> take(new ipiterator.base.IPv4Iterator("200.1.1.1"), 1), "[200.1.1.1] hasNext=true");
        Check.eq("drain from 255.255.0.0: 65536 addresses", () -> drain(new ipiterator.base.IPv4Iterator("255.255.0.0"), 1 << 20),
                "65536 last=255.255.255.255");
    }

    static void fu1() {
        Check.section("IP iterator: FU1 (IPv4 backward, step)");
        Check.eq("ex", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("10.0.0.5", 2), 3), "[10.0.0.5, 10.0.0.3, 10.0.0.1] hasNext=true");
        Check.eq("borrow across octets", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("1.2.4.0", 1), 2), "[1.2.4.0, 1.2.3.255] hasNext=true");
        Check.eq("ends exactly at 0.0.0.0", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("0.0.0.4", 2), 3), "[0.0.0.4, 0.0.0.2, 0.0.0.0] hasNext=false");
        Check.eq("would step below 0", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("0.0.0.4", 3), 2), "[0.0.0.4, 0.0.0.1] hasNext=false");
        Check.eq("start at 0.0.0.0", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("0.0.0.0", 1), 1), "[0.0.0.0] hasNext=false");
        Check.eq("start at the maximum", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("255.255.255.255", 1), 2), "[255.255.255.255, 255.255.255.254] hasNext=true");
        Check.eq("huge step from the maximum", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("255.255.255.255", Integer.MAX_VALUE), 3),
                "[255.255.255.255, 128.0.0.0, 0.0.0.1] hasNext=false");
        Check.eq("step 256 keeps the last octet", () -> take(new ipiterator.fu1.ReverseIPv4Iterator("0.0.2.7", 256), 3), "[0.0.2.7, 0.0.1.7, 0.0.0.7] hasNext=false");
        Check.eq("count from 0.0.1.0 down by 1: 257 addresses", () -> drain(new ipiterator.fu1.ReverseIPv4Iterator("0.0.1.0", 1), 10_000), "257 last=0.0.0.0");
        Check.eq("forward iterator still works", () -> take(new ipiterator.fu1.IPv4Iterator("255.255.255.254"), 2), "[255.255.255.254, 255.255.255.255] hasNext=false");
    }

    static void fu2() {
        Check.section("IP iterator: FU2 (CIDR block, step)");
        Check.eq("ex", () -> take(new ipiterator.fu2.CIDRIterator("192.168.1.0/28", 3), 6),
                "[192.168.1.0, 192.168.1.3, 192.168.1.6, 192.168.1.9, 192.168.1.12, 192.168.1.15] hasNext=false");
        Check.eq("host bits in the input are cleared", () -> take(new ipiterator.fu2.CIDRIterator("192.168.1.77/24", 100), 3),
                "[192.168.1.0, 192.168.1.100, 192.168.1.200] hasNext=false");
        Check.eq("/32: exactly one address", () -> take(new ipiterator.fu2.CIDRIterator("8.8.8.8/32", 1), 1), "[8.8.8.8] hasNext=false");
        Check.eq("/31: two addresses", () -> take(new ipiterator.fu2.CIDRIterator("10.0.0.7/31", 1), 2), "[10.0.0.6, 10.0.0.7] hasNext=false");
        Check.eq("/0: the whole space, starting at 0.0.0.0", () -> take(new ipiterator.fu2.CIDRIterator("123.45.67.89/0", 1 << 30), 4),
                "[0.0.0.0, 64.0.0.0, 128.0.0.0, 192.0.0.0] hasNext=false");
        Check.eq("/1 upper half", () -> take(new ipiterator.fu2.CIDRIterator("200.0.0.0/1", Integer.MAX_VALUE), 2),
                "[128.0.0.0, 255.255.255.255] hasNext=false");
        Check.eq("step larger than the block", () -> take(new ipiterator.fu2.CIDRIterator("10.1.2.3/30", 10), 1), "[10.1.2.0] hasNext=false");
        Check.eq("block at the very top doesn't overflow", () -> take(new ipiterator.fu2.CIDRIterator("255.255.255.255/30", 1), 4),
                "[255.255.255.252, 255.255.255.253, 255.255.255.254, 255.255.255.255] hasNext=false");
        Check.eq("/22 crosses octets: 1024 addresses", () -> drain(new ipiterator.fu2.CIDRIterator("172.16.5.9/22", 1), 10_000), "1024 last=172.16.7.255");
        Check.eq("odd prefix /27", () -> take(new ipiterator.fu2.CIDRIterator("10.0.0.100/27", 16), 2), "[10.0.0.96, 10.0.0.112] hasNext=false");
    }

    static void fu3() {
        Check.section("IP iterator: FU3 (128-bit hex addresses)");
        Check.eq("next() past the end throws, every iterator", () -> List.of(
                pastEnd(new ipiterator.base.IPv4Iterator("255.255.255.250")),
                pastEnd(new ipiterator.fu1.ReverseIPv4Iterator("0.0.0.3", 2)),
                pastEnd(new ipiterator.fu2.CIDRIterator("10.0.0.0/30", 1)),
                pastEnd(new ipiterator.fu3.IPv4Iterator("255.255.255.255")),
                pastEnd(new ipiterator.fu3.ReverseIPv4Iterator("0.0.0.0", 1)),
                pastEnd(new ipiterator.fu3.CIDRIterator("10.0.0.0/31", 5)),
                pastEnd(new ipiterator.fu3.IPv6Iterator("ffff.ffff.ffff.ffff.ffff.ffff.ffff.fff0", 7))).stream().distinct().toList(),
                List.of("NoSuchElementException"));
        String f7 = "ffff.ffff.ffff.ffff.ffff.ffff.ffff.";
        String z7 = "0000.0000.0000.0000.0000.0000.0000.";
        Check.eq("ex", () -> take(new ipiterator.fu3.IPv6Iterator(f7 + "fffd", 1), 3), "[" + f7 + "fffd, " + f7 + "fffe, " + f7 + "ffff] hasNext=false");
        Check.eq("carry into the next segment", () -> take(new ipiterator.fu3.IPv6Iterator(z7 + "ffff", 1), 2),
                "[" + z7 + "ffff, 0000.0000.0000.0000.0000.0000.0001.0000] hasNext=true");
        Check.eq("minimum address", () -> take(new ipiterator.fu3.IPv6Iterator(z7 + "0000", 1), 2), "[" + z7 + "0000, " + z7 + "0001] hasNext=true");
        Check.eq("only the maximum is left", () -> take(new ipiterator.fu3.IPv6Iterator(f7 + "ffff", 1), 1), "[" + f7 + "ffff] hasNext=false");
        Check.eq("step jumps past the maximum", () -> take(new ipiterator.fu3.IPv6Iterator(f7 + "fff0", 10), 2), "[" + f7 + "fff0, " + f7 + "fffa] hasNext=false");
        Check.eq("carry through all eight segments", () -> take(new ipiterator.fu3.IPv6Iterator("7fff." + f7.substring(5) + "ffff", 1), 2),
                "[7fff." + f7.substring(5) + "ffff, 8000.0000.0000.0000.0000.0000.0000.0000] hasNext=true");
        Check.eq("lowercase, zero-padded segments", () -> take(new ipiterator.fu3.IPv6Iterator("00ab.0000.0000.0000.0000.0000.0000.0009", 1), 2),
                "[00ab.0000.0000.0000.0000.0000.0000.0009, 00ab.0000.0000.0000.0000.0000.0000.000a] hasNext=true");
        Check.eq("big step", () -> take(new ipiterator.fu3.IPv6Iterator(z7 + "0000", Integer.MAX_VALUE), 2),
                "[" + z7 + "0000, 0000.0000.0000.0000.0000.0000.7fff.ffff] hasNext=true");
        Check.eq("count the last 65536 addresses", () -> drain(new ipiterator.fu3.IPv6Iterator(f7 + "0000", 1), 1 << 20), "65536 last=" + f7 + "ffff");
        Check.eq("IPv4 iterators still work", () -> take(new ipiterator.fu3.CIDRIterator("192.168.1.0/28", 3), 1) + " "
                + take(new ipiterator.fu3.ReverseIPv4Iterator("0.0.0.1", 1), 2), "[192.168.1.0] hasNext=true [0.0.0.1, 0.0.0.0] hasNext=false");
    }

    // ---- reference: BigInteger arithmetic + string formatting, no bit tricks ----
    static String v4(BigInteger v) {
        long x = v.longValue();
        int[] o = new int[4];
        for (int i = 3; i >= 0; i--) { o[i] = (int) (x % 256); x /= 256; }
        return o[0] + "." + o[1] + "." + o[2] + "." + o[3];
    }

    static void randomVsReference() {
        Check.section("IP iterator: random starts and steps vs reference");
        Random r = new Random(121);
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        int mismatches = 0;
        String first = null;
        for (int it = 0; it < 3000; it++) {
            long start = r.nextInt(4) == 0 ? (1L << 32) - 1 - r.nextInt(20) : r.nextInt(4) == 0 ? r.nextInt(20) : (r.nextLong() & 0xffffffffL);
            int step = r.nextInt(3) == 0 ? 1 + r.nextInt(5) : 1 + r.nextInt(Integer.MAX_VALUE);
            String ip = v4(BigInteger.valueOf(start));
            int prefix = r.nextInt(33);
            // expected sequences (first 5 + hasNext)
            List<String> fwd = new ArrayList<>(), rev = new ArrayList<>(), cidr = new ArrayList<>();
            BigInteger c = BigInteger.valueOf(start);
            for (int i = 0; i < 5 && c.compareTo(two32) < 0; i++, c = c.add(BigInteger.ONE)) fwd.add(v4(c));
            boolean fwdMore = c.compareTo(two32) < 0;
            c = BigInteger.valueOf(start);
            for (int i = 0; i < 5 && c.signum() >= 0; i++, c = c.subtract(BigInteger.valueOf(step))) rev.add(v4(c));
            boolean revMore = c.signum() >= 0;
            BigInteger size = BigInteger.ONE.shiftLeft(32 - prefix);
            BigInteger net = BigInteger.valueOf(start).divide(size).multiply(size), lastAddr = net.add(size).subtract(BigInteger.ONE);
            c = net;
            for (int i = 0; i < 5 && c.compareTo(lastAddr) <= 0; i++, c = c.add(BigInteger.valueOf(step))) cidr.add(v4(c));
            boolean cidrMore = c.compareTo(lastAddr) <= 0;
            String exp = fwd + " hasNext=" + fwdMore + " | " + rev + " hasNext=" + revMore + " | " + cidr + " hasNext=" + cidrMore;
            String got = take(new ipiterator.fu3.IPv4Iterator(ip), fwd.size()) + " | " + take(new ipiterator.fu3.ReverseIPv4Iterator(ip, step), rev.size())
                    + " | " + take(new ipiterator.fu3.CIDRIterator(ip + "/" + prefix, step), cidr.size());
            if (!got.equals(exp) && mismatches++ == 0) first = "ip " + ip + " step " + step + " prefix " + prefix + "\n  expected " + exp + "\n  got      " + got;
        }
        if (mismatches == 0) Check.eq("IPv4 forward / reverse / CIDR: random", 0, 0);
        else Check.fail("IPv4 forward / reverse / CIDR: random", mismatches + " mismatches. First:\n" + first);

        mismatches = 0;
        first = null;
        BigInteger max = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);
        for (int it = 0; it < 2000; it++) {
            BigInteger start = r.nextBoolean() ? new BigInteger(128, r) : max.subtract(BigInteger.valueOf(r.nextInt(40)));
            int step = 1 + r.nextInt(r.nextBoolean() ? 10 : Integer.MAX_VALUE);
            StringBuilder s = new StringBuilder();
            String hex = String.format("%032x", start);
            for (int i = 0; i < 32; i += 4) s.append(i > 0 ? "." : "").append(hex, i, i + 4);
            List<String> exp = new ArrayList<>();
            BigInteger c = start;
            for (int i = 0; i < 5 && c.compareTo(max) <= 0; i++, c = c.add(BigInteger.valueOf(step))) {
                String h = String.format("%032x", c);
                StringBuilder t = new StringBuilder();
                for (int j = 0; j < 32; j += 4) t.append(j > 0 ? "." : "").append(h, j, j + 4);
                exp.add(t.toString());
            }
            String e = exp + " hasNext=" + (c.compareTo(max) <= 0);
            String got = take(new ipiterator.fu3.IPv6Iterator(s.toString(), step), exp.size());
            if (!got.equals(e) && mismatches++ == 0) first = s + " step " + step + "\n  expected " + e + "\n  got      " + got;
        }
        if (mismatches == 0) Check.eq("IPv6: random", 0, 0);
        else Check.fail("IPv6: random", mismatches + " mismatches. First:\n" + first);
    }
}
