package kvstore;

/** Provided API: saves / returns one binary blob. */
public interface Medium {
    void saveBlob(byte[] data);

    /** The most recently saved blob, or null if nothing was saved. */
    byte[] getBlob();
}
