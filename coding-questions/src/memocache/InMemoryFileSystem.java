package memocache;

import java.util.*;

/** Simulated durable storage (provided by the problem). It outlives any cache object that uses it. */
public class InMemoryFileSystem {
    private final Map<String, List<String>> files = new HashMap<>();

    public void appendLine(String path, String line) {
        files.computeIfAbsent(path, p -> new ArrayList<>()).add(line);
    }

    /** All lines of the file, oldest first; empty if the file doesn't exist. */
    public List<String> readLines(String path) {
        return new ArrayList<>(files.getOrDefault(path, List.of()));
    }
}
