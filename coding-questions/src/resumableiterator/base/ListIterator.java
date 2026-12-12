package resumableiterator.base;

import java.io.Serializable;
import java.util.*;
import resumableiterator.ResumableIterator;

/** Resumable iterator over a list. The state is the index of the next element. */
public class ListIterator<T> implements ResumableIterator<T> {
    public record State(int index) implements Serializable {}   // Serializable: resume in another process

    private final List<T> items;
    private int index = 0;

    public ListIterator(List<T> items) {
        this.items = items;
    }

    @Override public boolean hasNext() {
        return index < items.size();
    }

    @Override public T next() {
        if (!hasNext()) throw new NoSuchElementException();
        return items.get(index++);
    }

    @Override public Object getState() {
        return new State(index);
    }

    @Override public void setState(Object state) {
        if (!(state instanceof State s) || s.index() < 0 || s.index() > items.size())
            throw new IllegalArgumentException("bad state: " + state);
        index = s.index();
    }
}
