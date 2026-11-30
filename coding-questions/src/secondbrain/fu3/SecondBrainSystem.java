package secondbrain.fu3;

import java.util.*;

public class SecondBrainSystem {
    static class Note {
        String id, title, content;
        int createdAt, updatedAt;
        String workspace = DEFAULT;
    }

    static final String DEFAULT = "default";                         // "unassigned", not a real workspace

    static class Workspace {
        final int capacity;
        final Set<String> noteIds = new HashSet<>();
        Workspace(int capacity) { this.capacity = capacity; }
    }

    private final Map<String, Note> notes = new HashMap<>();         // noteId -> note
    private final Map<String, String> idByTitle = new HashMap<>();   // lower-case title -> noteId
    private int created = 0;                                         // ids are never reused
    private final Map<String, Workspace> workspaces = new HashMap<>();
    // [FU3 NEW] after a merge, the source's old title still resolves, to the target
    private final Map<String, String> mergedTitleTo = new HashMap<>();     // lower-case title -> noteId
    // [FU3 NEW] noteId -> (time -> state after all changes at that time); null = gone
    private final Map<String, TreeMap<Integer, Version>> history = new HashMap<>();

    /** [FU3 NEW] Immutable snapshot of a note (the strings are shared, not copied). */
    static final class Version {
        private final String title, content, workspace;
        private final int createdAt, updatedAt;

        Version(String title, String content, int createdAt, int updatedAt, String workspace) {
            this.title = title;
            this.content = content;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.workspace = workspace;
        }

        String getTitle() { return title; }
        String getContent() { return content; }
        int getCreatedAt() { return createdAt; }
        int getUpdatedAt() { return updatedAt; }
        String getWorkspace() { return workspace; }
    }

    public SecondBrainSystem() {}

    public String createNote(int timestamp, String title, String content) {
        if (title.isEmpty() || resolve(title) != null) return "";      // [FU3] a merged-away title stays taken
        Note n = new Note();
        n.id = "note" + (++created);
        n.title = title;
        n.content = content;
        n.createdAt = n.updatedAt = timestamp;
        notes.put(n.id, n);
        idByTitle.put(lower(title), n.id);
        record(timestamp, n);                                        // [FU3 NEW]
        return n.id;
    }

    public String getNote(int timestamp, String noteId) {
        Note n = notes.get(noteId);
        return n == null ? "" : format(n);
    }

    public boolean updateNote(int timestamp, String noteId, String title, String content) {
        Note n = notes.get(noteId);
        if (n == null || title.isEmpty()) return false;
        String owner = resolve(title);                               // [FU3] real title or live merge alias
        if (owner != null && !owner.equals(noteId)) return false;   // its own title (any case) is fine
        idByTitle.remove(lower(n.title));
        idByTitle.put(lower(title), noteId);
        n.title = title;
        n.content = content;
        n.updatedAt = timestamp;
        record(timestamp, n);                                        // [FU3 NEW]
        return true;
    }

    public boolean deleteNote(int timestamp, String noteId) {
        Note n = notes.remove(noteId);
        if (n == null) return false;
        idByTitle.remove(lower(n.title));                            // the title can be reused
        leaveWorkspace(n);                                           // frees capacity
        history.get(noteId).put(timestamp, null);                    // [FU3 NEW] gone from now on
        return true;
    }

    public boolean createWorkspace(int timestamp, String workspaceId, int maxCapacity) {
        if (maxCapacity < 1 || DEFAULT.equals(workspaceId) || workspaces.containsKey(workspaceId)) return false;
        workspaces.put(workspaceId, new Workspace(maxCapacity));
        return true;
    }

    /** "default" = take the note out of its workspace (always true for an existing note). */
    public boolean moveToWorkspace(int timestamp, String noteId, String workspaceId) {
        Note n = notes.get(noteId);
        if (n == null) return false;
        if (DEFAULT.equals(workspaceId)) {
            leaveWorkspace(n);
            record(timestamp, n);                                    // [FU3 NEW] workspace is part of the state
            return true;
        }
        Workspace w = workspaces.get(workspaceId);
        if (w == null || n.workspace.equals(workspaceId) || w.noteIds.size() >= w.capacity) return false;
        leaveWorkspace(n);
        w.noteIds.add(noteId);
        n.workspace = workspaceId;
        record(timestamp, n);                                        // [FU3 NEW]
        return true;
    }

    /** Sorted by createdAt, then noteId; "default" and unknown workspaces are empty. */
    public List<String> getWorkspaceNotes(int timestamp, String workspaceId) {
        Workspace w = workspaces.get(workspaceId);
        if (w == null) return new ArrayList<>();
        List<String> ids = new ArrayList<>(w.noteIds);
        ids.sort(Comparator.<String>comparingInt(id -> notes.get(id).createdAt).thenComparing(Comparator.naturalOrder()));
        return ids;
    }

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

    /** [FU3 NEW] Append source to target; links to the source's title now resolve to the target. */
    public boolean mergeNotes(int timestamp, String targetNoteId, String sourceNoteId) {
        Note t = notes.get(targetNoteId), s = notes.get(sourceNoteId);
        if (t == null || s == null || targetNoteId.equals(sourceNoteId)) return false;
        t.content = t.content + "\n" + s.content;
        t.updatedAt = timestamp;
        record(timestamp, t);
        for (Map.Entry<String, String> e : mergedTitleTo.entrySet())  // earlier merges into the source follow it
            if (e.getValue().equals(sourceNoteId)) e.setValue(targetNoteId);
        mergedTitleTo.put(lower(s.title), targetNoteId);
        return deleteNote(timestamp, sourceNoteId);                  // frees its title and workspace slot
    }

    /** [FU3 NEW] State after all operations with timestamp <= atTimestamp; "" if it didn't exist then. */
    public String getNoteAt(int timestamp, String noteId, int atTimestamp) {
        TreeMap<Integer, Version> h = history.get(noteId);
        Map.Entry<Integer, Version> e = h == null ? null : h.floorEntry(atTimestamp);
        if (e == null || e.getValue() == null) return "";
        Version v = e.getValue();
        return noteId + "|" + v.getTitle() + "|" + v.getContent() + "|" + v.getCreatedAt() + "|" + v.getUpdatedAt() + "|" + v.getWorkspace();
    }

    /** [FU3 NEW] */
    private void record(int timestamp, Note n) {
        history.computeIfAbsent(n.id, k -> new TreeMap<>())
                .put(timestamp, new Version(n.title, n.content, n.createdAt, n.updatedAt, n.workspace));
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
        String id = idByTitle.get(lower(title));                     // a real title
        if (id == null) id = mergedTitleTo.get(lower(title));       // [FU3 NEW] else a merged-away title
        return id != null && notes.containsKey(id) ? id : null;     // [FU3 NEW] the target may be deleted since
    }

    private static String format(Note n) {
        return n.id + "|" + n.title + "|" + n.content + "|" + n.createdAt + "|" + n.updatedAt + "|" + n.workspace;
    }

    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
}
