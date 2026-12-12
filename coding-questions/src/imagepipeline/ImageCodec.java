package imagepipeline;

import java.nio.charset.StandardCharsets;

/**
 * A tiny text image format standing in for PNG / JPEG: "IMG <width> <height> <p1> <p2> ...",
 * whitespace-separated. Any other first token = an unsupported format.
 */
public final class ImageCodec {
    private ImageCodec() {}

    /** Why a file could not be decoded. FU3 reports {@link #getMessage()} per file. */
    public static final class BadImageException extends Exception {
        public BadImageException(String message) { super(message); }
    }

    public static byte[] encode(Image img) {
        StringBuilder sb = new StringBuilder("IMG ").append(img.width).append(' ').append(img.height);
        for (int y = 0; y < img.height; y++)
            for (int x = 0; x < img.width; x++) sb.append(' ').append(img.get(x, y));
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static Image decode(byte[] data) throws BadImageException { return decode(data, Long.MAX_VALUE); }

    /**
     * Rejects images with more than {@code maxPixels} pixels after reading only the header,
     * before allocating the pixel array (a "decompression bomb" guard). Works on the bytes
     * directly: no String for the whole file or for each pixel.
     */
    public static Image decode(byte[] data, long maxPixels) throws BadImageException {
        Tokens in = new Tokens(data);
        if (!in.next() || !in.text().equals("IMG")) throw new BadImageException("unsupported format");
        if (!in.next()) throw new BadImageException("corrupt: missing size");
        String ws = in.text();
        if (!in.next()) throw new BadImageException("corrupt: missing size");
        String hs = in.text();
        long w = parse(ws), h = parse(hs);                       // long: a huge header is "too large", not corrupt
        if (w <= 0 || h <= 0) throw new BadImageException("corrupt: bad size " + ws + "x" + hs);
        if (w > maxPixels / h || w * h > Integer.MAX_VALUE)     // division form cannot overflow
            throw new BadImageException("too large: " + w + "x" + h);

        int bodyStart = in.pos;                                  // count first: a wrong count wins over a bad number
        long count = 0;
        while (in.next()) count++;
        if (count != w * h)
            throw new BadImageException("corrupt: expected " + w * h + " pixels, got " + count);
        in.pos = bodyStart;
        int[] p = new int[(int) (w * h)];
        for (int i = 0; i < p.length; i++) { in.next(); p[i] = in.intValue(); }
        return new Image((int) w, (int) h, p);
    }

    private static long parse(String s) throws BadImageException {
        try { return Long.parseLong(s); }
        catch (NumberFormatException e) { throw new BadImageException("corrupt: not a number: " + s); }
    }

    /** Whitespace-separated tokens over the raw bytes; next() moves to the next token [start, pos). */
    private static final class Tokens {
        final byte[] b;
        int start, pos;

        Tokens(byte[] b) { this.b = b; }

        static boolean space(byte c) { return c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\f' || c == 0x0B; }

        boolean next() {
            while (pos < b.length && space(b[pos])) pos++;
            start = pos;
            while (pos < b.length && !space(b[pos])) pos++;
            return pos > start;
        }

        String text() { return new String(b, start, pos - start, StandardCharsets.UTF_8); }

        /** Same rules as Integer.parseInt for ASCII digits, without building a String. */
        int intValue() throws BadImageException {
            int i = start;
            boolean neg = i < pos && b[i] == '-';
            if (i < pos && (b[i] == '-' || b[i] == '+')) i++;
            if (i == pos) throw bad();
            long v = 0;
            for (; i < pos; i++) {
                if (b[i] < '0' || b[i] > '9') throw bad();
                v = v * 10 + (b[i] - '0');
                if (v > (long) Integer.MAX_VALUE + 1) throw bad();
            }
            if (neg) v = -v;
            if (v > Integer.MAX_VALUE) throw bad();
            return (int) v;
        }

        BadImageException bad() { return new BadImageException("corrupt: not a number: " + text()); }
    }
}
