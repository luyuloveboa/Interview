package secondbrain.fu2;

import java.util.*;

public class SecondBrainSystem {
    static class Note {
        String id, title, content;
        int createdAt, updatedAt;
        String workspace = DEFAULT;                                  // [FU2 NEW]
    }

    static final String DEFAULT = "default";                         // [FU2 NEW] "unassigned", not a real workspace

    /** [FU2 NEW] */
    static class Workspace {
        final int capacity;
        final Set<String> noteIds = new HashSet<>();
        Workspace(int capacity) { this.capacity = capacity; }
    }

    private final Map<String, Note> notes = new HashMap<>();         // noteId -> note
    private final Map<String, String> idByTitle = new HashMap<>();   // lower-case title -> noteId
    private int created = 0;                                         // ids are never reused
    private final Map<String, Workspace> workspaces = new HashMap<>();   // [FU2 NEW]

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
        leaveWorkspace(n);                                           // [FU2 NEW] frees capacity
        return true;
    }

    /** [FU2 NEW] */
    public boolean createWorkspace(int timestamp, String workspaceId, int maxCapacity) {
        if (maxCapacity < 1 || DEFAULT.equals(workspaceId) || workspaces.containsKey(workspaceId)) return false;
        workspaces.put(workspaceId, new Workspace(maxCapacity));
        return true;
    }

    /** [FU2 NEW] "default" = take the note out of its workspace (always true for an existing note). */
    public boolean moveToWorkspace(int timestamp, String noteId, String workspaceId) {
        Note n = notes.get(noteId);
        if (n == null) return false;
        if (DEFAULT.equals(workspaceId)) {
            leaveWorkspace(n);
            return true;
        }
        Workspace w = workspaces.get(workspaceId);
        if (w == null || n.workspace.equals(workspaceId) || w.noteIds.size() >= w.capacity) return false;
        leaveWorkspace(n);
        w.noteIds.add(noteId);
        n.workspace = workspaceId;
        return true;
    }

    /** [FU2 NEW] Sorted by createdAt, then noteId; "default" and unknown workspaces are empty. */
    public List<String> getWorkspaceNotes(int timestamp, String workspaceId) {
        Workspace w = workspaces.get(workspaceId);
        if (w == null) return new ArrayList<>();
        List<String> ids = new ArrayList<>(w.noteIds);
        ids.sort(Comparator.<String>comparingInt(id -> notes.get(id).createdAt).thenComparing(Comparator.naturalOrder()));
        return ids;
    }

    /** [FU2 NEW] */
    private void leaveWorkspace(Note n) {
        Workspace w = workspaces.get(n.workspace);
        if (w != null) w.noteIds.remove(n.id);
        n.workspace = DEFAULT;
    }

    /** Notes this note links to (self excluded), sorted by noteId. */
    public List<String> getOutgoingLinks(int timestamp, String noteId) {
        Note n = notes.get(noteId);
        return n == null ? new ArrayList<>() : new ArrayList<>(links(n));
    }

    /** Other notes whose links resolve to this note, sorted by noteId. */
    public List<String> getIncomingLinks(int timestamp, String noteId) {
        TreeSet<String> res = new TreeSet<>();
        if (!notes.containsKey(noteId)) return new ArrayList<>();
        for (Note other : notes.values())
            if (links(other).contains(noteId)) res.add(other.id);    // links() already drops self-links
        return new ArrayList<>(res);
    }

    /** Resolved, de-duplicated targets of n's "[[title]]" lines, without n itself. */
    private TreeSet<String> links(Note n) {
        TreeSet<String> res = new TreeSet<>();
        for (String line : n.content.split("\n", -1)) {
            if (line.length() < 4 || !line.startsWith("[[") || !line.endsWith("]]")) continue;   // the whole line only
            String target = resolve(line.substring(2, line.length() - 2));
            if (target != null && !target.equals(n.id)) res.add(target);
        }
        return res;
    }

    /** Links are resolved at query time, so renames and deletes are picked up for free. */
    private String resolve(String title) {
        return idByTitle.get(lower(title));
    }

    private static String format(Note n) {
        return n.id + "|" + n.title + "|" + n.content + "|" + n.createdAt + "|" + n.updatedAt + "|" + n.workspace;   // [FU2 CHANGED]
    }

    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
}
