package cardrange.base;

import java.util.*;

/**
 * Card Range Obfuscation, Part 1 (Stripe online assessment, reported Dec 5, 2026).
 *
 * A BIN is 6 digits; its range is every 16-digit card number that starts with it, that is
 * BIN + 0000000000 through BIN + 9999999999. The card metadata service returns some intervals
 * "start,end,brand" with inclusive 10-digit offsets inside that range, possibly with gaps.
 * Return intervals that cover the whole range with no gaps, sorted by start, as
 * "fullStart,fullEnd,brand" with 16-digit card numbers.
 *
 * Gap rule: a gap belongs to the interval just before it (its end is extended up to the next
 * start - 1); a gap before the first interval belongs to the first interval (its start moves to
 * 0), and the last interval runs to 9999999999. Base assumes the given intervals don't overlap.
 *
 * Cost: O(n log n) for the sort, O(n) space.
 */
public final class CardRangeFiller {
    public static final long MAX_OFFSET = 9_999_999_999L;

    private CardRangeFiller() { }

    /** One parsed interval with inclusive 10-digit offsets. */
    public record Range(long start, long end, String brand) { }

    public static List<String> fill(String bin, List<String> lines) {
        checkBin(bin);
        Objects.requireNonNull(lines, "lines");
        List<Range> ranges = new ArrayList<>();
        for (String line : lines) ranges.add(parse(line));
        ranges.sort(Comparator.comparingLong(Range::start));
        for (int i = 1; i < ranges.size(); i++) {
            if (ranges.get(i).start() <= ranges.get(i - 1).end()) {
                throw new IllegalArgumentException("intervals overlap: " + ranges.get(i - 1) + " and " + ranges.get(i));
            }
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ranges.size(); i++) {
            long start = i == 0 ? 0 : ranges.get(i).start();
            long end = i + 1 < ranges.size() ? ranges.get(i + 1).start() - 1 : MAX_OFFSET;
            out.add(format(bin, start, end, ranges.get(i).brand()));
        }
        return out;
    }

    static void checkBin(String bin) {
        if (bin == null || !bin.matches("\\d{6}")) throw new IllegalArgumentException("BIN must be 6 digits: " + bin);
    }

    /** Parses "start,end,brand"; offsets are exactly 10 digits, brand is alphanumeric. */
    public static Range parse(String line) {
        if (line == null) throw new IllegalArgumentException("null line");
        String[] p = line.trim().split(",", -1);
        if (p.length != 3) throw new IllegalArgumentException("expected start,end,brand: " + line);
        String s = p[0].trim(), e = p[1].trim(), brand = p[2].trim();
        if (!s.matches("\\d{10}") || !e.matches("\\d{10}")) throw new IllegalArgumentException("offsets must be 10 digits: " + line);
        if (!brand.matches("[A-Za-z0-9]+")) throw new IllegalArgumentException("brand must be alphanumeric: " + line);
        long start = Long.parseLong(s), end = Long.parseLong(e);
        if (start > end) throw new IllegalArgumentException("start > end: " + line);
        return new Range(start, end, brand);
    }

    public static String format(String bin, long start, long end, String brand) {
        return bin + String.format("%010d", start) + "," + bin + String.format("%010d", end) + "," + brand;
    }
}
