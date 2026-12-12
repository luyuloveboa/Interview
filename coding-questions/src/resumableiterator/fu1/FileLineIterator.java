package resumableiterator.fu1;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import resumableiterator.ResumableIterator;

/**
 * [FU1 NEW] Resumable iterator over the lines of a file, read lazily (the file can be larger than
 * memory). The state is the byte offset of the next line, so resuming is a seek, O(1), instead of
 * re-reading and skipping k lines. Lines are split on '\n'; a trailing '\r' is dropped.
 */
public class FileLineIterator implements ResumableIterator<String>, Closeable {
    public record State(long offset) implements Serializable {}

    private final RandomAccessFile file;
    private InputStream in;
    private long offset = 0;                                       // byte offset of the next unread byte
    private String nextLine;                                       // read ahead by hasNext, or null
    private long lastLineBytes;                                    // bytes of that line, incl. '\n'

    public FileLineIterator(Path path) throws IOException {
        file = new RandomAccessFile(path.toFile(), "r");
        seek(0);
    }

    @Override public boolean hasNext() {
        if (nextLine == null) nextLine = readLine();
        return nextLine != null;
    }

    @Override public String next() {
        if (!hasNext()) throw new NoSuchElementException();
        String line = nextLine;
        nextLine = null;
        return line;
    }

    /** The offset of the line next() returns next, even if hasNext() already read it. */
    @Override public Object getState() {
        long pending = nextLine == null ? 0 : lastLineBytes;
        return new State(offset - pending);
    }

    @Override public void setState(Object state) {
        try {
            if (!(state instanceof State s) || s.offset() < 0 || s.offset() > file.length())
                throw new IllegalArgumentException("bad state: " + state);
            seek(s.offset());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override public void close() throws IOException {
        file.close();
    }

    private void seek(long pos) throws IOException {
        file.seek(pos);
        in = new BufferedInputStream(Channels.newInputStream(file.getChannel()));
        offset = pos;
        nextLine = null;
    }

    private String readLine() {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            long start = offset;
            int b;
            while ((b = in.read()) != -1) {
                offset++;
                if (b == '\n') break;
                buf.write(b);
            }
            if (b == -1 && offset == start) return null;           // end of file
            lastLineBytes = offset - start;
            byte[] bytes = buf.toByteArray();
            int len = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
            return new String(bytes, 0, len, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
