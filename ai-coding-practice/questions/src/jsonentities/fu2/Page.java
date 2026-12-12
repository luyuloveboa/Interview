package jsonentities.fu2;

import java.util.List;

/** [FU2 NEW] One page of results; nextCursor is null on the last page. */
public final class Page {
    public final List<Entity> items;
    public final String nextCursor;

    Page(List<Entity> items, String nextCursor) {
        this.items = items;
        this.nextCursor = nextCursor;
    }
}
