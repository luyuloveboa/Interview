package cloudstorage.base;

import java.util.*;

public class CloudStorage {
    static class FileInfo {
        final String name;
        final int size;
        FileInfo(String name, int size) { this.name = name; this.size = size; }
    }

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
}
