package secondbrain.fu1;

import java.util.*;

public class SecondBrainSystem {
    static class Note {
        String id, title, content;
        int createdAt, updatedAt;
    }

    private final Map<String, Note> notes = new HashMap<>();         // noteId -> note
    private final Map<String, String> idByTitle = new HashMap<>();   // lower-case title -> noteId
    private int created = 0;                                         // ids are never reused

    public SecondBrainSystem() {}

    public String createNote(int timestamp, String title, String content) {
        if (title.isEmpty() || idByTitle.containsKey(lower(title))) return "";
        Note n = new Note();
        n.id = "note" + (++created);
        n.title = title;
        n.content = content;
        n.createdAt = n.updatedAt = timestamp;
        notes.put(n.id, n);
        idByTitle.put(lower(title), n.id);
        return n.id;
    }

    public String getNote(int timestamp, String noteId) {
        Note n = notes.get(noteId);
        return n == null ? "" : format(n);
    }

    public boolean updateNote(int timestamp, String noteId, String title, String content) {
        Note n = notes.get(noteId);
        if (n == null || title.isEmpty()) return false;
        String owner = idByTitle.get(lower(title));
        if (owner != null && !owner.equals(noteId)) return false;   // its own title (any case) is fine
        idByTitle.remove(lower(n.title));
        idByTitle.put(lower(title), noteId);
        n.title = title;
        n.content = content;
        n.updatedAt = timestamp;
        return true;
    }

    public boolean deleteNote(int timestamp, String noteId) {
        Note n = notes.remove(noteId);
        if (n == null) return false;
        idByTitle.remove(lower(n.title));                            // the title can be reused
        return true;
    }

    /** [FU1 NEW] Notes this note links to (self excluded), sorted by noteId. */
    public List<String> getOutgoingLinks(int timestamp, String noteId) {
        Note n = notes.get(noteId);
        return n == null ? new ArrayList<>() : new ArrayList<>(links(n));
    }

    /** [FU1 NEW] Other notes whose links resolve to this note, sorted by noteId. */
    public List<String> getIncomingLinks(int timestamp, String noteId) {
        TreeSet<String> res = new TreeSet<>();
        if (!notes.containsKey(noteId)) return new ArrayList<>();
        for (Note other : notes.values())
            if (links(other).contains(noteId)) res.add(other.id);    // links() already drops self-links
        return new ArrayList<>(res);
    }

    /** [FU1 NEW] Resolved, de-duplicated targets of n's "[[title]]" lines, without n itself. */
    private TreeSet<String> links(Note n) {
        TreeSet<String> res = new TreeSet<>();
        for (String line : n.content.split("\n", -1)) {
            if (line.length() < 4 || !line.startsWith("[[") || !line.endsWith("]]")) continue;   // the whole line only
            String target = resolve(line.substring(2, line.length() - 2));
            if (target != null && !target.equals(n.id)) res.add(target);
        }
        return res;
    }

    /** [FU1 NEW] Links are resolved at query time, so renames and deletes are picked up for free. */
    private String resolve(String title) {
        return idByTitle.get(lower(title));
    }

    private static String format(Note n) {
        return n.id + "|" + n.title + "|" + n.content + "|" + n.createdAt + "|" + n.updatedAt + "|default";
    }

    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
}
