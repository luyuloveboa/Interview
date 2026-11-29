package secondbrain.base;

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

    private static String format(Note n) {
        return n.id + "|" + n.title + "|" + n.content + "|" + n.createdAt + "|" + n.updatedAt + "|default";
    }

    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
}
