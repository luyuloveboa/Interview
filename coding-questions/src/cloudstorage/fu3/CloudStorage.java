package cloudstorage.fu3;

import java.util.*;

public class CloudStorage {
    static final String ADMIN = "admin";                             // unlimited, never in `users`
    static final String COMPRESSED = ".COMPRESSED";                  // [FU3 NEW]

    static class FileInfo {
        final String name;
        final int size;
        final String owner;
        final int originalSize;                                      // [FU3 NEW] size before compression (= size if not compressed)
        FileInfo(String name, int size, String owner) { this(name, size, owner, size); }
        FileInfo(String name, int size, String owner, int originalSize) {
            this.name = name; this.size = size; this.owner = owner; this.originalSize = originalSize;
        }
    }

    /** Largest first, then name ascending. */
    static final Comparator<FileInfo> BY_SIZE_DESC = new Comparator<FileInfo>() {
        @Override
        public int compare(FileInfo a, FileInfo b) {
            if (a.size != b.size) return Integer.compare(b.size, a.size);
            return a.name.compareTo(b.name);
        }
    };

    static class User {
        long capacity;
        long used = 0;
        final TreeSet<FileInfo> files = new TreeSet<>(BY_SIZE_DESC); // first() = the next one updateCapacity removes
        User(long capacity) { this.capacity = capacity; }
        long remaining() { return capacity - used; }
    }

    private final Map<String, FileInfo> files = new HashMap<>();     // name -> file; no directories, "/" is just a character
    private final Map<String, User> users = new HashMap<>();

    public CloudStorage() {}

    /** Runs as "admin". */
    public boolean addFile(String name, int size) {
        if (files.containsKey(name)) return false;
        put(new FileInfo(name, size, ADMIN));
        return true;
    }

    /** Fails if nameFrom doesn't exist or nameTo already does. The copy keeps the owner and must fit. */
    public boolean copyFile(String nameFrom, String nameTo) {
        FileInfo f = files.get(nameFrom);
        if (f == null || files.containsKey(nameTo)) return false;
        User u = users.get(f.owner);                                 // null = admin
        if (u != null && f.size > u.remaining()) return false;
        put(new FileInfo(nameTo, f.size, f.owner, f.originalSize));   // [FU3 CHANGED] a copy of a compressed file stays decompressible
        return true;
    }

    public int getFileSize(String name) {
        FileInfo f = files.get(name);
        return f == null ? -1 : f.size;
    }

    /** "name(size)" of every file with this prefix and suffix, largest first, ties by name. */
    public List<String> findFile(String prefix, String suffix) {
        List<FileInfo> matches = new ArrayList<>();
        for (FileInfo f : files.values())
            if (f.name.startsWith(prefix) && f.name.endsWith(suffix)) matches.add(f);
        Collections.sort(matches, BY_SIZE_DESC);
        List<String> res = new ArrayList<>();
        for (FileInfo f : matches) res.add(f.name + "(" + f.size + ")");
        return res;
    }

    /** "admin" can't be created. */
    public boolean addUser(String userId, int capacity) {
        if (ADMIN.equals(userId) || users.containsKey(userId)) return false;
        users.put(userId, new User(capacity));
        return true;
    }

    /** Remaining capacity after adding, or -1. */
    public int addFileBy(String userId, String name, int size) {
        User u = users.get(userId);
        if (u == null || files.containsKey(name) || size > u.remaining()) return -1;
        put(new FileInfo(name, size, userId));
        return (int) u.remaining();
    }

    /** Removes the largest files (ties by name) until the rest fit; returns how many, or -1 (no user / capacity < 0). */
    public int updateCapacity(String userId, int capacity) {
        User u = users.get(userId);
        if (u == null || capacity < 0) return -1;                    // negative: invalid, nothing changes
        u.capacity = capacity;
        int removed = 0;
        while (u.used > u.capacity) {
            remove(u.files.first().name);
            removed++;
        }
        return removed;
    }

    /** [FU3 NEW] name -> name.COMPRESSED at half the size, same owner. Remaining capacity, or -1. */
    public int compressFile(String userId, String name) {
        User u = users.get(userId);
        FileInfo f = files.get(name);
        if (u == null || f == null || !f.owner.equals(userId) || files.containsKey(name + COMPRESSED)) return -1;
        remove(name);
        put(new FileInfo(name + COMPRESSED, f.size / 2, userId, f.size));   // only shrinks, so it always fits
        return (int) u.remaining();
    }

    /** [FU3 NEW] name.COMPRESSED -> name at its original size (exact even when it was odd). Fails if name exists or it wouldn't fit. */
    public int decompressFile(String userId, String name) {
        User u = users.get(userId);
        FileInfo f = files.get(name);
        if (u == null || f == null || !f.owner.equals(userId) || !name.endsWith(COMPRESSED)) return -1;
        String original = name.substring(0, name.length() - COMPRESSED.length());
        if (files.containsKey(original) || f.originalSize - f.size > u.remaining()) return -1;   // grows back by this much
        remove(name);
        put(new FileInfo(original, f.originalSize, userId));
        return (int) u.remaining();
    }

    /** Every add goes through here, so the owner's usage stays right. */
    private void put(FileInfo f) {
        files.put(f.name, f);
        User u = users.get(f.owner);
        if (u != null) {
            u.files.add(f);
            u.used += f.size;
        }
    }

    /** Every removal goes through here. */
    private FileInfo remove(String name) {
        FileInfo f = files.remove(name);
        User u = users.get(f.owner);
        if (u != null) {
            u.files.remove(f);
            u.used -= f.size;
        }
        return f;
    }
}
