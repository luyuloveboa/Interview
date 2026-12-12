package imagepipeline.base;

import imagepipeline.Image;
import java.util.*;

/**
 * A pipeline is a list of operation strings applied left to right:
 *   "resize W H"      exact size, nearest-neighbour sampling
 *   "scale F"         both sides times F (> 0), each rounded half up, at least 1
 *   "rotate D"        D a multiple of 90, clockwise; negative = counter-clockwise
 *   "crop X Y W H"    the W x H window whose top-left is (X, Y); must lie inside the image
 *   "flip h" | "flip v"
 * Parsing happens once ({@link #compile}); a compiled pipeline can then run on many images.
 * Sizes are computed in long: an output with more than Integer.MAX_VALUE pixels throws
 * IllegalArgumentException("output too large: WxH") instead of overflowing.
 */
public final class Pipeline {
    /** One parsed operation: knows its output size without touching pixels, and how to apply itself. */
    public interface Step {
        int[] size(int w, int h);
        Image apply(Image img);
    }

    private final List<Step> steps;

    private Pipeline(List<Step> steps) { this.steps = steps; }

    /** Throws IllegalArgumentException for an unknown operation or bad arguments. */
    public static Pipeline compile(List<String> ops) {
        List<Step> steps = new ArrayList<>();
        for (String op : ops) steps.add(parse(op));
        return new Pipeline(steps);
    }

    public Image apply(Image img) {
        for (Step s : steps) img = s.apply(img);
        return img;
    }

    /** Predicts the output size from the input size alone: O(number of steps), no pixels touched. */
    public int[] outputSize(int w, int h) {
        for (Step s : steps) { int[] wh = s.size(w, h); w = wh[0]; h = wh[1]; }
        return new int[]{w, h};
    }

    /** [used by FU3] The biggest image (most pixels) seen on the way, input included, so a caller can refuse before allocating. */
    public int[] largestSize(int w, int h) {
        int[] largest = {w, h};
        for (Step s : steps) {
            int[] wh = s.size(w, h); w = wh[0]; h = wh[1];
            if ((long) w * h > (long) largest[0] * largest[1]) largest = wh;
        }
        return largest;
    }

    public static Image apply(Image img, List<String> ops) { return compile(ops).apply(img); }

    public static int[] outputSize(int w, int h, List<String> ops) { return compile(ops).outputSize(w, h); }

    // ---------------------------------------------------------------- parsing

    static Step parse(String op) {
        String[] t = op.trim().split("\\s+");
        switch (t[0]) {
            case "resize": { args(t, 2); return resize(posInt(t[1]), posInt(t[2])); }
            case "scale": {
                args(t, 1);
                double f = Double.parseDouble(t[1]);
                if (!(f > 0) || Double.isInfinite(f)) throw new IllegalArgumentException("bad scale factor: " + op);
                return scale(f);
            }
            case "rotate": {
                args(t, 1);
                int d = Integer.parseInt(t[1]);
                if (d % 90 != 0) throw new IllegalArgumentException("rotation must be a multiple of 90: " + op);
                return rotate(((d % 360) + 360) % 360);
            }
            case "crop": {
                args(t, 4);
                return crop(Integer.parseInt(t[1]), Integer.parseInt(t[2]), posInt(t[3]), posInt(t[4]));
            }
            case "flip": {
                args(t, 1);
                if (!t[1].equals("h") && !t[1].equals("v")) throw new IllegalArgumentException("flip h or flip v: " + op);
                return flip(t[1].equals("h"));
            }
            default: throw new IllegalArgumentException("unknown operation: " + op);
        }
    }

    private static void args(String[] t, int n) {
        if (t.length != n + 1) throw new IllegalArgumentException(t[0] + " takes " + n + " argument(s)");
    }

    private static int posInt(String s) {
        int v = Integer.parseInt(s);
        if (v <= 0) throw new IllegalArgumentException("must be positive: " + s);
        return v;
    }

    // ---------------------------------------------------------------- operations

    /** Checks a size computed in long: the pixel count must fit an int array index. */
    static int[] dims(long w, long h) {
        if (w > Integer.MAX_VALUE || h > Integer.MAX_VALUE || w * h > Integer.MAX_VALUE)
            throw new IllegalArgumentException("output too large: " + w + "x" + h);
        return new int[]{(int) w, (int) h};
    }

    /** Nearest neighbour: target pixel (x, y) takes source pixel (x * W / w, y * H / h), rounded down. */
    static Step resize(int nw, int nh) {
        return new Step() {
            public int[] size(int w, int h) { return dims(nw, nh); }
            public Image apply(Image img) {
                size(img.width, img.height);                             // too large -> throw before allocating
                int[] p = new int[nw * nh];
                for (int y = 0; y < nh; y++)
                    for (int x = 0; x < nw; x++)
                        p[y * nw + x] = img.get((int) ((long) x * img.width / nw), (int) ((long) y * img.height / nh));
                return new Image(nw, nh, p);
            }
        };
    }

    static Step scale(double f) {
        return new Step() {
            public int[] size(int w, int h) { return dims(scaled(w, f), scaled(h, f)); }
            public Image apply(Image img) {
                int[] wh = size(img.width, img.height);
                return resize(wh[0], wh[1]).apply(img);
            }
        };
    }

    /** Math.round rounds half up for positive values; never below 1 pixel. Long, so a huge factor can't wrap. */
    static long scaled(int side, double f) { return Math.max(1, Math.round(side * f)); }

    /** Clockwise by 0, 90, 180 or 270 degrees. 90 and 270 swap width and height. */
    static Step rotate(int deg) {
        return new Step() {
            public int[] size(int w, int h) { return deg % 180 == 0 ? new int[]{w, h} : new int[]{h, w}; }
            public Image apply(Image img) {
                int w = img.width, h = img.height;
                int[] wh = size(w, h);
                int nw = wh[0], nh = wh[1];
                int[] p = new int[nw * nh];
                for (int y = 0; y < nh; y++)
                    for (int x = 0; x < nw; x++) {
                        int v = switch (deg) {
                            case 0 -> img.get(x, y);
                            case 90 -> img.get(y, h - 1 - x);           // top-left goes to the top-right corner
                            case 180 -> img.get(w - 1 - x, h - 1 - y);
                            default -> img.get(w - 1 - y, x);           // 270: top-left goes to the bottom-left
                        };
                        p[y * nw + x] = v;
                    }
                return new Image(nw, nh, p);
            }
        };
    }

    static Step crop(int cx, int cy, int cw, int ch) {
        return new Step() {
            public int[] size(int w, int h) { check(w, h); return new int[]{cw, ch}; }
            public Image apply(Image img) {
                check(img.width, img.height);
                int[] p = new int[cw * ch];
                for (int y = 0; y < ch; y++)
                    for (int x = 0; x < cw; x++) p[y * cw + x] = img.get(cx + x, cy + y);
                return new Image(cw, ch, p);
            }
            /** The window must lie inside the image (checked at run time: it depends on the input size). */
            void check(int w, int h) {
                if (cx < 0 || cy < 0 || (long) cx + cw > w || (long) cy + ch > h)
                    throw new IllegalArgumentException("crop " + cx + " " + cy + " " + cw + " " + ch + " is outside a " + w + "x" + h + " image");
            }
        };
    }

    static Step flip(boolean horizontal) {
        return new Step() {
            public int[] size(int w, int h) { return new int[]{w, h}; }
            public Image apply(Image img) {
                int w = img.width, h = img.height;
                int[] p = new int[w * h];
                for (int y = 0; y < h; y++)
                    for (int x = 0; x < w; x++) p[y * w + x] = horizontal ? img.get(w - 1 - x, y) : img.get(x, h - 1 - y);
                return new Image(w, h, p);
            }
        };
    }
}
