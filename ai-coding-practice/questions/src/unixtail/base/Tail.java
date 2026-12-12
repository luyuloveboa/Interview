package unixtail.base;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * tail -n N: the last N lines of a file, read backwards from the end in fixed-size chunks, so the cost
 * depends on the size of the answer, not of the file.
 *
 * A line ends at '\n'. A last line without a trailing '\n' still counts as a line. Searching for the byte
 * 0x0A is safe in UTF-8 (it never appears inside a multi-byte character), and the bytes are decoded only
 * once, from a line start, so a character split across two chunks is never decoded in halves.
 */
public final class Tail {
    public static final int DEFAULT_CHUNK = 8192;

    private Tail() {}

    public static List<String> lastLines(Path file, int n) throws IOException {
        return lastLines(file, n, DEFAULT_CHUNK);
    }

    /** chunk is configurable so tests can force lines and characters to cross chunk boundaries. */
    public static List<String> lastLines(Path file, int n, int chunk) throws IOException {
        if (n < 0) throw new IllegalArgumentException("n must be >= 0");
        if (chunk < 1) throw new IllegalArgumentException("chunk must be >= 1");
        try (RandomAccessFile raf = open(file)) {
            long end = raf.length();
            long start = startOfLastLines(raf, n, chunk);
            String text = new String(readRange(raf, start, end), StandardCharsets.UTF_8);
            return splitLines(text);
        }
    }

    /**
     * Byte offset where the last n lines begin. Scans backwards counting '\n'; a '\n' that is the very last
     * byte ends the last line and does not start a new one, so it is skipped.
     */
    static long startOfLastLines(RandomAccessFile raf, int n, int chunk) throws IOException {
        long len = raf.length();
        if (n == 0 || len == 0) return len;
        long pos = len;                                            // scan bytes [0, pos)
        if (byteAt(raf, len - 1) == '\n') pos = len - 1;
        int seen = 0;
        byte[] buf = new byte[chunk];
        while (pos > 0) {
            int size = (int) Math.min(chunk, pos);
            pos -= size;
            raf.seek(pos);
            raf.readFully(buf, 0, size);
            for (int i = size - 1; i >= 0; i--) {
                if (buf[i] == '\n' && ++seen == n) return pos + i + 1;
            }
        }
        return 0;                                                  // fewer than n lines: the whole file
    }

    static byte[] readRange(RandomAccessFile raf, long from, long to) throws IOException {
        long size = to - from;
        if (size > Integer.MAX_VALUE - 8) throw new IOException("tail too large to hold in memory");
        byte[] out = new byte[(int) size];
        raf.seek(from);
        raf.readFully(out);
        return out;
    }

    /** A missing file becomes NoSuchFileException (RandomAccessFile would throw a vaguer FileNotFoundException). */
    static RandomAccessFile open(Path file) throws IOException {
        if (!Files.exists(file)) throw new NoSuchFileException(file.toString());
        return new RandomAccessFile(file.toFile(), "r");
    }

    private static int byteAt(RandomAccessFile raf, long pos) throws IOException {
        raf.seek(pos);
        return raf.read();
    }

    /** "a\nb\n" -> [a, b]; "a\nb" -> [a, b]; "" -> []; "\n" -> [""]. */
    static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int from = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') { lines.add(text.substring(from, i)); from = i + 1; }
        }
        if (from < text.length()) lines.add(text.substring(from));
        return lines;
    }
}
