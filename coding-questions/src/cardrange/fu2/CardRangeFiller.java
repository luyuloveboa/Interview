package cardrange.fu2;

import java.util.*;

/**
 * Card Range Obfuscation, FU2: same filler as FU1 (unchanged), used by CardRangeIndex.
 *
 * [FU1 NEW] Lines are applied in input order and a later line wins where it overlaps an
 * earlier one (like painting). After the gaps are filled, neighbours with the same brand are
 * merged into one interval, so the output is the shortest gap-free list.
 *
 * Idea: keep disjoint painted pieces in a TreeMap keyed by start. Painting [s, e] trims the
 * piece that sticks out on the left, keeps the part that sticks out on the right, and removes
 * every piece that starts inside [s, e]. Each line adds at most 3 pieces and every piece is
 * removed at most once, so n lines cost O(n log n) in total.
 */
public final class CardRangeFiller {
    public static final long MAX_OFFSET = 9_999_999_999L;

    private CardRangeFiller() { }

    public record Range(long start, long end, String brand) { }

    private record Piece(long end, String brand) { }

    public static List<String> fill(String bin, List<String> lines) {                // [FU1 CHANGED]
        checkBin(bin);
        List<String> out = new ArrayList<>();
        for (Range r : fillRanges(lines)) out.add(format(bin, r.start(), r.end(), r.brand()));
        return out;
    }

    /** [FU1 NEW] Gap-free, merged ranges over offsets 0..MAX_OFFSET; empty when no lines. */
    public static List<Range> fillRanges(List<String> lines) {
        Objects.requireNonNull(lines, "lines");
        TreeMap<Long, Piece> painted = new TreeMap<>();
        for (String line : lines) paint(painted, parse(line));

        List<Range> out = new ArrayList<>();
        List<Map.Entry<Long, Piece>> pieces = new ArrayList<>(painted.entrySet());
        for (int i = 0; i < pieces.size(); i++) {
            long start = i == 0 ? 0 : pieces.get(i).getKey();
            long end = i + 1 < pieces.size() ? pieces.get(i + 1).getKey() - 1 : MAX_OFFSET;
            String brand = pieces.get(i).getValue().brand();
            Range last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && last.brand().equals(brand)) {
                out.set(out.size() - 1, new Range(last.start(), end, brand));     // merge same brand
            } else {
                out.add(new Range(start, end, brand));
            }
        }
        return out;
    }

    private static void paint(TreeMap<Long, Piece> painted, Range r) {
        long s = r.start(), e = r.end();
        Map.Entry<Long, Piece> left = painted.lowerEntry(s);
        if (left != null && left.getValue().end() >= s) {                        // sticks into [s, e] from the left
            Piece p = left.getValue();
            painted.put(left.getKey(), new Piece(s - 1, p.brand()));
            if (p.end() > e) painted.put(e + 1, new Piece(p.end(), p.brand()));  // covers [s, e] entirely
        }
        Map.Entry<Long, Piece> lastInside = painted.floorEntry(e);
        if (lastInside != null && lastInside.getKey() >= s && lastInside.getValue().end() > e) {
            painted.put(e + 1, new Piece(lastInside.getValue().end(), lastInside.getValue().brand()));
        }
        painted.subMap(s, true, e, true).clear();
        painted.put(s, new Piece(e, r.brand()));
    }

    static void checkBin(String bin) {
        if (bin == null || !bin.matches("\\d{6}")) throw new IllegalArgumentException("BIN must be 6 digits: " + bin);
    }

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
