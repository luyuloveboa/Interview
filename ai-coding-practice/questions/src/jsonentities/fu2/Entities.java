package jsonentities.fu2;

import java.util.List;

/** Parses a JSON array of objects into entities. [FU2 CHANGED] Nested values allowed; errors carry a position. */
public final class Entities {
    private Entities() {}

    public static List<Entity> parse(String json) {
        return JsonParser.parseEntities(json);
    }
}
