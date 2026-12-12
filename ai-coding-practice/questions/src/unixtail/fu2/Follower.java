package unixtail.fu2;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * [FU2 NEW] tail -F: print the last N lines, then report lines appended later, and notice when the file is
 * truncated, replaced (log rotation: a new file under the same name), removed, or comes back.
 *
 * Polling, not file-system events: each poll opens the file, reads from the saved offset to the current
 * end, and closes it again (holding no handle, so rotation by rename or delete also works on Windows).
 * Only complete lines are reported; bytes after the last '\n' wait in a buffer until their '\n' arrives,
 * which also keeps UTF-8 characters whole. When the file is truncated, replaced or removed, that pending
 * partial line is reported as it is, since no more of it will come.
 *
 * Testing: poll() is the unit of work; follow() only loops poll() + sleep through an injected Sleeper, so
 * tests drive it without real sleeps.
 */
public class Follower {
    public interface Sleeper { void sleep(long ms) throws InterruptedException; }

    public enum Kind { LINE, TRUNCATED, REPLACED, MISSING, APPEARED }

    public record Event(Kind kind, String text) {
        @Override public String toString() { return kind == Kind.LINE ? text : "[" + kind + "]"; }
    }

    private final Path path;
    private final int initialLines;
    private final int chunk;
    private long offset;                                           // next byte to read
    private Object identity;                                       // which file we are following
    private boolean missing;
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream();

    public Follower(Path path, int initialLines) { this(path, initialLines, Tail.DEFAULT_CHUNK); }

    public Follower(Path path, int initialLines, int chunk) {
        if (initialLines < 0) throw new IllegalArgumentException("initialLines must be >= 0");
        if (chunk < 1) throw new IllegalArgumentException("chunk must be >= 1");   // 0 would never advance in poll()
        this.path = path;
        this.initialLines = initialLines;
        this.chunk = chunk;
    }

    /**
     * The last N lines; if the file ends without '\n', that partial last line counts as one of the N but is
     * held back until it is complete. A missing file returns [] and is reported when it appears.
     */
    public List<Event> start() throws IOException {
        List<Event> out = new ArrayList<>();
        if (!Files.exists(path)) { missing = true; return out; }
        identity = identity(path);
        try (RandomAccessFile raf = Tail.open(path)) {
            long from = Tail.startOfLastLines(raf, initialLines, chunk);
            long to = raf.length();                                // read after: a write in between only adds
            append(Tail.readRange(raf, from, to), out);
            offset = to;
        }
        return out;
    }

    /** Everything that happened since the last call. */
    public List<Event> poll() throws IOException {
        List<Event> out = new ArrayList<>();
        if (!Files.exists(path)) {
            if (!missing) {
                flushPartial(out);
                out.add(new Event(Kind.MISSING, path.toString()));
                missing = true;
                identity = null;
                offset = 0;
            }
            return out;
        }
        Object id;
        try {
            id = identity(path);
        } catch (NoSuchFileException e) {                          // removed between the two checks: next poll
            return out;
        }
        if (missing) {
            out.add(new Event(Kind.APPEARED, path.toString()));
            missing = false;
            offset = 0;
        } else if (identity != null && !identity.equals(id)) {
            flushPartial(out);
            out.add(new Event(Kind.REPLACED, path.toString()));
            offset = 0;
        }
        identity = id;
        try (RandomAccessFile raf = Tail.open(path)) {
            long len = raf.length();
            if (len < offset) {                                    // truncated in place (e.g. "> file")
                flushPartial(out);
                out.add(new Event(Kind.TRUNCATED, path.toString()));
                offset = 0;
            }
            while (offset < len) {                                 // bounded reads, not one huge array
                long to = Math.min(len, offset + chunk);
                append(Tail.readRange(raf, offset, to), out);
                offset = to;
            }
        } catch (NoSuchFileException e) {
            // removed after the checks above; the next poll reports MISSING
        }
        return out;
    }

    /** Polls until keepGoing says stop, sleeping intervalMs between polls through the injected sleeper. */
    public void follow(Sleeper sleeper, long intervalMs, BooleanSupplier keepGoing, Consumer<Event> sink)
            throws IOException, InterruptedException {
        for (Event e : start()) sink.accept(e);
        while (keepGoing.getAsBoolean()) {
            for (Event e : poll()) sink.accept(e);
            sleeper.sleep(intervalMs);
        }
    }

    /** Adds bytes to the pending buffer and emits every complete line in it. */
    private void append(byte[] data, List<Event> out) {
        int from = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] != '\n') continue;
            partial.write(data, from, i - from);
            out.add(new Event(Kind.LINE, partial.toString(StandardCharsets.UTF_8)));
            partial.reset();
            from = i + 1;
        }
        partial.write(data, from, data.length - from);
    }

    private void flushPartial(List<Event> out) {
        if (partial.size() == 0) return;
        out.add(new Event(Kind.LINE, partial.toString(StandardCharsets.UTF_8)));
        partial.reset();
    }

    /** The inode-like key where the OS gives one (Linux, macOS); otherwise the creation time (Windows). */
    static Object identity(Path p) throws IOException {
        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
        return a.fileKey() != null ? a.fileKey() : a.creationTime();
    }
}
