package cardrange;

import java.util.*;

/** Independent model for small offsets (all < SIZE): paint cell by cell, then fill gaps. */
public final class Brute {
    private Brute() { }

    /** Expected output for lines whose offsets are all below size; later lines win. */
    public static List<String> fill(String bin, List<long[]> ranges, List<String> brands, int size, boolean merge) {
        if (ranges.isEmpty()) return List.of();
        String[] owner = new String[size];
        for (int i = 0; i < ranges.size(); i++) {
            for (long x = ranges.get(i)[0]; x <= ranges.get(i)[1]; x++) owner[(int) x] = brands.get(i);
        }
        // piece starts: positions where a painted run begins (a run = consecutive cells of one painting)
        int[] paintIdx = new int[size];
        Arrays.fill(paintIdx, -1);
        for (int i = 0; i < ranges.size(); i++) {
            for (long x = ranges.get(i)[0]; x <= ranges.get(i)[1]; x++) paintIdx[(int) x] = i;
        }
        List<long[]> segs = new ArrayList<>();
        List<String> segBrand = new ArrayList<>();
        for (int x = 0; x < size; x++) {
            if (owner[x] == null) continue;
            boolean newPiece = segs.isEmpty() || paintIdx[x] != paintIdx[x - 1] || owner[x - 1] == null;
            if (merge && !segs.isEmpty() && segBrand.get(segBrand.size() - 1).equals(owner[x])) newPiece = false;
            if (newPiece) { segs.add(new long[]{x, x}); segBrand.add(owner[x]); }
        }
        // fill: first starts at 0, each end runs to next start - 1, last to MAX
        List<String> out = new ArrayList<>();
        for (int i = 0; i < segs.size(); i++) {
            long s = i == 0 ? 0 : segs.get(i)[0];
            long e = i + 1 < segs.size() ? segs.get(i + 1)[0] - 1 : 9_999_999_999L;
            out.add(bin + String.format("%010d", s) + "," + bin + String.format("%010d", e) + "," + segBrand.get(i));
        }
        return out;
    }

    public static String line(long s, long e, String b) {
        return String.format("%010d,%010d,%s", s, e, b);
    }
}
