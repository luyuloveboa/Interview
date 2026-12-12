package resumableiterator;

import java.util.Iterator;

/**
 * An iterator that can save where it is and continue from there later, even in a new process.
 * {@code getState()} returns an immutable, Serializable value (a record of numbers), so it can be
 * written to disk, compared, and read back in another process; {@code setState} jumps to a state returned by the same kind of iterator.
 */
public interface ResumableIterator<T> extends Iterator<T> {
    Object getState();

    void setState(Object state);
}
