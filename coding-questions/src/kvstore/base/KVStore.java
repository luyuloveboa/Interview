package kvstore.base;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import kvstore.Medium;

/**
 * Binary format (big-endian ints, strings as UTF-8 bytes):
 *   [count] then, per entry, [keyLength][key bytes][valueLength][value bytes]
 * Lengths are in BYTES, so any Unicode text and empty strings round-trip exactly.
 */
public class KVStore {
    private final Medium medium;
    private final Map<String, String> data = new HashMap<>();
    private boolean closed = false;

    public KVStore(Medium medium) { this.medium = medium; }

    public void put(String key, String value) {
        checkOpen();
        data.put(key, value);
    }

    public String get(String key) {
        checkOpen();
        return data.getOrDefault(key, "");
    }

    public void shutdown() {
        medium.saveBlob(serialize(data));
        closed = true;
    }

    /** Replaces the in-memory state with the saved blob (empty if nothing was saved), and reopens the store. */
    public void restore() {
        data.clear();
        closed = false;                                              // a shut-down store is usable again after restore
        byte[] blob = medium.getBlob();
        if (blob != null && blob.length > 0) data.putAll(deserialize(blob));
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("store is shut down");
    }

    static byte[] serialize(Map<String, String> map) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeInt(out, map.size());
        for (Map.Entry<String, String> e : map.entrySet()) {
            writeString(out, e.getKey());
            writeString(out, e.getValue());
        }
        return out.toByteArray();
    }

    static Map<String, String> deserialize(byte[] blob) {
        ByteBuffer in = ByteBuffer.wrap(blob);
        Map<String, String> map = new HashMap<>();
        for (int i = in.getInt(); i > 0; i--) map.put(readString(in), readString(in));   // key first, then value
        return map;
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static String readString(ByteBuffer in) {
        byte[] b = new byte[in.getInt()];
        in.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(ByteBuffer.allocate(4).putInt(v).array(), 0, 4);
    }
}
