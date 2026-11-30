package cloudstorage.fu1;

import java.util.*;

public class CloudStorage {
    static class FileInfo {
        final String name;
        final int size;
        FileInfo(String name, int size) { this.name = name; this.size = size; }
    }

    /** [FU1 NEW] Largest first, then name ascending. */
    static final Comparator<FileInfo> BY_SIZE_DESC = new Comparator<FileInfo>() {
        @Override
        public int compare(FileInfo a, FileInfo b) {
            if (a.size != b.size) return Integer.compare(b.size, a.size);
            return a.name.compareTo(b.name);
        }
    };

    private final Map<String, FileInfo> files = new HashMap<>();     // name -> file; no directories, "/" is just a character

    public CloudStorage() {}

    public boolean addFile(String name, int size) {
        if (files.containsKey(name)) return false;
        files.put(name, new FileInfo(name, size));
        return true;
    }

    /** Fails if nameFrom doesn't exist or nameTo already does. */
    public boolean copyFile(String nameFrom, String nameTo) {
        FileInfo f = files.get(nameFrom);
        if (f == null || files.containsKey(nameTo)) return false;
        files.put(nameTo, new FileInfo(nameTo, f.size));
        return true;
    }

    public int getFileSize(String name) {
        FileInfo f = files.get(name);
        return f == null ? -1 : f.size;
    }

    /** [FU1 NEW] "name(size)" of every file with this prefix and suffix, largest first, ties by name. */
    public List<String> findFile(String prefix, String suffix) {
        List<FileInfo> matches = new ArrayList<>();
        for (FileInfo f : files.values())
            if (f.name.startsWith(prefix) && f.name.endsWith(suffix)) matches.add(f);
        Collections.sort(matches, BY_SIZE_DESC);
        List<String> res = new ArrayList<>();
        for (FileInfo f : matches) res.add(f.name + "(" + f.size + ")");
        return res;
    }
}
