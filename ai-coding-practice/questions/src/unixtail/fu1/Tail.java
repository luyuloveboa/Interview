package unixtail.fu1;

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
 *
 * FU1: tail -c N (lastBytes), which moves its start forward to a character boundary so it never prints
 * half a UTF-8 character; raw-byte variants for the command-line front end (TailCommand).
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

    /** [FU1 NEW] The raw bytes of the last n lines, exactly as tail prints them. */
    public static byte[] lastLinesBytes(Path file, int n, int chunk) throws IOException {
        if (n < 0) throw new IllegalArgumentException("n must be >= 0");
        if (chunk < 1) throw new IllegalArgumentException("chunk must be >= 1");
        try (RandomAccessFile raf = open(file)) {
            return readRange(raf, startOfLastLines(raf, n, chunk), raf.length());
        }
    }

    /**
     * [FU1 NEW] tail -c N: the last N bytes, except that a start inside a multi-byte UTF-8 character moves
     * forward to the next character, so the result may be up to 3 bytes shorter but always decodes cleanly.
     */
    public static byte[] lastBytes(Path file, long n) throws IOException {
        if (n < 0) throw new IllegalArgumentException("n must be >= 0");
        try (RandomAccessFile raf = open(file)) {
            long len = raf.length();
            long start = Math.max(0, len - n);
            // 10xxxxxx: inside a character. A character has at most 3 continuation bytes, so skip at most 3
            // (invalid UTF-8 with longer runs is then passed through rather than eaten).
            for (int k = 0; k < 3 && start > 0 && start < len && isContinuation(byteAt(raf, start)); k++) start++;
            return readRange(raf, start, len);
        }
    }

    static boolean isContinuation(int b) { return (b & 0xC0) == 0x80; }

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
