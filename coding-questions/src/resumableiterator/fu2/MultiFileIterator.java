package resumableiterator.fu2;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import resumableiterator.ResumableIterator;
import resumableiterator.fu1.FileLineIterator;

/**
 * [FU2 NEW] Lines of several files, one after another, as one resumable iterator.
 * Only the current file is open. Empty files are skipped. The state is (file index, state of the
 * file iterator), so it nests: any ResumableIterator with a Serializable state could be the inner one.
 */
public class MultiFileIterator implements ResumableIterator<String>, Closeable {
    public record State(int file, FileLineIterator.State inner) implements Serializable {}   // inner is null at the end

    private final List<Path> paths;
    private int file = 0;
    private FileLineIterator current;                              // open iterator for paths[file], or null

    public MultiFileIterator(List<Path> paths) {
        this.paths = List.copyOf(paths);
    }

    @Override public boolean hasNext() {
        while (file < paths.size()) {
            if (current == null) current = open(paths.get(file));
            if (current.hasNext()) return true;
            closeCurrent();                                        // this file is done: move to the next one
            file++;
        }
        return false;
    }

    @Override public String next() {
        if (!hasNext()) throw new NoSuchElementException();
        return current.next();
    }

    /**
     * Calls hasNext() first so the state points at the line next() would return; otherwise a
     * state taken at the end of a file and a state at the start of the next file would differ.
     */
    @Override public Object getState() {
        if (!hasNext()) return new State(paths.size(), null);
        return new State(file, (FileLineIterator.State) current.getState());
    }

    @Override public void setState(Object state) {
        if (!(state instanceof State s) || s.file() < 0 || s.file() > paths.size())
            throw new IllegalArgumentException("bad state: " + state);
        FileLineIterator opened = null;
        if (s.file() < paths.size()) {                             // validate on a new iterator first, so a bad
            opened = open(paths.get(s.file()));                    // inner state leaves this one where it was
            try {
                opened.setState(s.inner());
            } catch (RuntimeException e) {
                closeQuietly(opened);
                throw e;
            }
        }
        closeCurrent();
        file = s.file();
        current = opened;
    }

    @Override public void close() {
        closeCurrent();
    }

    private FileLineIterator open(Path p) {
        try {
            return new FileLineIterator(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void closeCurrent() {
        if (current != null) closeQuietly(current);
        current = null;
    }

    private static void closeQuietly(FileLineIterator it) {
        try {
            it.close();
        } catch (IOException ignored) {
        }
    }
}
