package kvstore.fu1;

import java.io.ByteArrayOutputStream;
import java.util.*;
import kvstore.Medium;

/**
 * [FU1 CHANGED] Stores a blob as parts ("files") of at most sizeLimit bytes each, and getBlob() joins them back in
 * order. KVStore itself is unchanged: it still writes and reads one logical byte stream.
 */
public class InMemoryMedium implements Medium {
    private final int sizeLimit;
    private List<byte[]> parts = null;                               // null = nothing saved yet

    public InMemoryMedium(int sizeLimit) {
        if (sizeLimit <= 0) throw new IllegalArgumentException("sizeLimit must be positive: " + sizeLimit);  // 0 would loop forever
        this.sizeLimit = sizeLimit;
    }

    public void saveBlob(byte[] data) {
        List<byte[]> p = new ArrayList<>();
        for (int i = 0; i < data.length; i += sizeLimit) p.add(Arrays.copyOfRange(data, i, Math.min(data.length, i + sizeLimit)));
        parts = p;                                                   // replace the previous save as a whole
    }

    public byte[] getBlob() {
        if (parts == null) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    /** For tests: the size of each stored part, in order. */
    public List<Integer> partSizes() {
        List<Integer> sizes = new ArrayList<>();
        if (parts != null) for (byte[] part : parts) sizes.add(part.length);
        return sizes;
    }
}
