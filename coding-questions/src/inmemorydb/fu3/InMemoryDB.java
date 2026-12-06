package inmemorydb.fu3;

import java.util.*;

public class InMemoryDB {
    static final long NEVER = Long.MAX_VALUE;                      // expireAt of a field with no TTL

    /** Alive during [set time, expireAt). */
    static class Entry {
        final String value;
        final long expireAt;

        Entry(String value, long expireAt) { this.value = value; this.expireAt = expireAt; }

        boolean aliveAt(long t) { return t < expireAt; }
    }

    private final Map<String, TreeMap<String, Entry>> records = new HashMap<>();
    private final TreeMap<Integer, Map<String, Map<String, Entry>>> backups = new TreeMap<>();   // [FU3 NEW]
    // A backed-up Entry stores the REMAINING ttl in expireAt (NEVER stays NEVER).

    // A test never mixes the two APIs, and fields written without a timestamp never
    // expire, so the old methods can run as the new ones at any fixed time.
    static final int NO_TS = 0;

    public InMemoryDB() {}

    public void setData(String key, String field, String value) { setDataAt(key, field, value, NO_TS); }

    public String getData(String key, String field) { return getDataAt(key, field, NO_TS); }

    public boolean deleteData(String key, String field) { return deleteDataAt(key, field, NO_TS); }

    public List<String> scanData(String key) { return scanDataAt(key, NO_TS); }

    public List<String> scanDataByPrefix(String key, String prefix) { return scanDataByPrefixAt(key, prefix, NO_TS); }

    /** Overwriting replaces the TTL too: a plain set makes the field permanent. */
    public void setDataAt(String key, String field, String value, int timestamp) {
        records.computeIfAbsent(key, k -> new TreeMap<>()).put(field, new Entry(value, NEVER));
    }

    public void setDataAtWithTtl(String key, String field, String value, int timestamp, int ttl) {
        records.computeIfAbsent(key, k -> new TreeMap<>()).put(field, new Entry(value, (long) timestamp + ttl));
    }

    public String getDataAt(String key, String field, int timestamp) {
        Entry e = live(key, field, timestamp);
        return e == null ? "" : e.value;
    }

    /** An expired field counts as missing. */
    public boolean deleteDataAt(String key, String field, int timestamp) {
        if (live(key, field, timestamp) == null) return false;
        records.get(key).remove(field);
        return true;
    }

    public List<String> scanDataAt(String key, int timestamp) {
        return scanDataByPrefixAt(key, "", timestamp);
    }

    /** Walk from the prefix onward, skipping expired fields. */
    public List<String> scanDataByPrefixAt(String key, String prefix, int timestamp) {
        List<String> out = new ArrayList<>();
        TreeMap<String, Entry> rec = records.get(key);
        if (rec == null) return out;
        for (Map.Entry<String, Entry> e : rec.tailMap(prefix, true).entrySet()) {
            if (!e.getKey().startsWith(prefix)) break;
            if (e.getValue().aliveAt(timestamp)) out.add(e.getKey() + "(" + e.getValue().value + ")");
        }
        return out;
    }

    /** [FU3 NEW] Copies every alive field with its remaining ttl; returns the number of non-empty records. */
    public int backup(int timestamp) {
        Map<String, Map<String, Entry>> snap = new HashMap<>();
        for (Map.Entry<String, TreeMap<String, Entry>> rec : records.entrySet()) {
            Map<String, Entry> fields = new HashMap<>();
            for (Map.Entry<String, Entry> f : rec.getValue().entrySet()) {
                Entry e = f.getValue();
                if (!e.aliveAt(timestamp)) continue;
                fields.put(f.getKey(), new Entry(e.value, e.expireAt == NEVER ? NEVER : e.expireAt - timestamp));
            }
            if (!fields.isEmpty()) snap.put(rec.getKey(), fields);
        }
        backups.put(timestamp, snap);
        return snap.size();
    }

    /** [FU3 NEW] Replaces everything with the latest backup at or before timestampToRestore. */
    public void restore(int timestamp, int timestampToRestore) {
        Map.Entry<Integer, Map<String, Map<String, Entry>>> b = backups.floorEntry(timestampToRestore);
        if (b == null) return;                                     // the problem guarantees one exists
        records.clear();
        for (Map.Entry<String, Map<String, Entry>> rec : b.getValue().entrySet()) {
            TreeMap<String, Entry> fields = new TreeMap<>();
            for (Map.Entry<String, Entry> f : rec.getValue().entrySet()) {
                Entry s = f.getValue();
                // the remaining ttl starts counting again from the restore time
                fields.put(f.getKey(), new Entry(s.value, s.expireAt == NEVER ? NEVER : timestamp + s.expireAt));
            }
            records.put(rec.getKey(), fields);
        }
    }

    /** The field if it exists and is alive at t. Expired fields are never removed: every read checks aliveAt. */
    private Entry live(String key, String field, long t) {
        TreeMap<String, Entry> rec = records.get(key);
        Entry e = rec == null ? null : rec.get(field);
        return e != null && e.aliveAt(t) ? e : null;
    }
}
