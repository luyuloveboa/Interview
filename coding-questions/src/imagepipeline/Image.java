package imagepipeline;

import java.util.Arrays;

/** An immutable grayscale image: width x height ints, row-major (pixel (x, y) is pixels[y * width + x]). */
public final class Image {
    public final int width, height;
    private final int[] pixels;

    public Image(int width, int height, int[] pixels) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("size must be positive: " + width + "x" + height);
        long n = (long) width * height;
        if (n > Integer.MAX_VALUE) throw new IllegalArgumentException("output too large: " + width + "x" + height);
        if (pixels.length != n) throw new IllegalArgumentException("expected " + n + " pixels, got " + pixels.length);
        this.width = width;
        this.height = height;
        this.pixels = pixels.clone();
    }

    public int get(int x, int y) { return pixels[y * width + x]; }

    /** Builds an image from rows, e.g. of(new int[][]{{1, 2, 3}, {4, 5, 6}}) is 3 wide, 2 high. */
    public static Image of(int[][] rows) {
        int h = rows.length, w = rows[0].length;
        int[] p = new int[w * h];
        for (int y = 0; y < h; y++) System.arraycopy(rows[y], 0, p, y * w, w);
        return new Image(w, h, p);
    }

    @Override public boolean equals(Object o) {
        return o instanceof Image i && i.width == width && i.height == height && Arrays.equals(i.pixels, pixels);
    }

    @Override public int hashCode() { return 31 * (31 * width + height) + Arrays.hashCode(pixels); }

    /** "3x2[1 2 3/4 5 6]": size, then rows separated by '/'. */
    @Override public String toString() {
        StringBuilder sb = new StringBuilder().append(width).append('x').append(height).append('[');
        for (int y = 0; y < height; y++) {
            if (y > 0) sb.append('/');
            for (int x = 0; x < width; x++) { if (x > 0) sb.append(' '); sb.append(get(x, y)); }
        }
        return sb.append(']').toString();
    }
}
