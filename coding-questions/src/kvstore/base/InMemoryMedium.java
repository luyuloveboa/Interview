package kvstore.base;

import kvstore.Medium;

/** Provided implementation. */
public class InMemoryMedium implements Medium {
    private byte[] blob;

    public void saveBlob(byte[] data) { blob = data.clone(); }

    public byte[] getBlob() { return blob == null ? null : blob.clone(); }
}
