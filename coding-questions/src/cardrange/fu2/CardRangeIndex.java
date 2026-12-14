package cardrange.fu2;

import java.util.*;

/**
 * Card Range Obfuscation, FU2: many BINs, and look up the brand of a card number.
 *
 * [FU2 NEW] put(bin, lines) fills that BIN's range (FU1 rules) and replaces whatever the BIN
 * had before; brandOf(card) answers in O(log n). Since every loaded BIN is covered with no
 * gaps, a card whose BIN is loaded always has a brand; a card whose BIN is not loaded gets null.
 *
 * Idea: one TreeMap over full 16-digit numbers (they fit in a long). A BIN's ranges are a
 * contiguous key block [BIN*10^10, BIN*10^10 + 9999999999], so replacing a BIN is one subMap
 * clear, and a lookup is floorEntry plus an end check.
 */
public final class CardRangeIndex {
    private static final long SPAN = 10_000_000_000L;

    private record Entry(long end, String brand) { }

    private final TreeMap<Long, Entry> ranges = new TreeMap<>();

    /** Loads or replaces one BIN. No lines removes the BIN. */
    public void put(String bin, List<String> lines) {
        CardRangeFiller.checkBin(bin);
        List<CardRangeFiller.Range> filled = CardRangeFiller.fillRanges(lines);  // validate before changing anything
        long base = Long.parseLong(bin) * SPAN;
        ranges.subMap(base, true, base + SPAN - 1, true).clear();
        for (CardRangeFiller.Range r : filled) ranges.put(base + r.start(), new Entry(base + r.end(), r.brand()));
    }

    /** Brand of a 16-digit card number, or null when its BIN is not loaded. */
    public String brandOf(String card) {
        if (card == null || !card.matches("\\d{16}")) throw new IllegalArgumentException("card must be 16 digits: " + card);
        long n = Long.parseLong(card);
        Map.Entry<Long, Entry> e = ranges.floorEntry(n);
        return e != null && e.getValue().end() >= n ? e.getValue().brand() : null;
    }

    public int size() { return ranges.size(); }
}
