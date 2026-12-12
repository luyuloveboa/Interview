package imagepipeline;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for the disk. Thread-safe, so the parallel versions can share one store.
 * Counts reads so the tests can check that each input file is decoded only once.
 */
public class ImageStore {
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();

    public byte[] read(String path) throws IOException {
        reads.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
        byte[] data = files.get(path);
        if (data == null) throw new FileNotFoundException(path);
        return data.clone();
    }

    public void write(String path, byte[] data) throws IOException { files.put(path, data.clone()); }

    public boolean exists(String path) { return files.containsKey(path); }

    public int readCount(String path) { AtomicInteger c = reads.get(path); return c == null ? 0 : c.get(); }

    public int totalReads() { return reads.values().stream().mapToInt(AtomicInteger::get).sum(); }
}
