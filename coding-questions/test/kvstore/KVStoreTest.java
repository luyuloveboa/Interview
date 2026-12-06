package kvstore;

import java.util.*;
import testutil.Check;

public class KVStoreTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        randomRoundTrips();
    }

    static String throwsOnClosed(Runnable r) {
        try { r.run(); return "no error"; } catch (IllegalStateException e) { return "IllegalStateException"; }
    }

    static void base() {
        Check.section("KV store: base");
        kvstore.base.InMemoryMedium medium = new kvstore.base.InMemoryMedium();
        kvstore.base.KVStore s1 = new kvstore.base.KVStore(medium);
        s1.put("key1", "value1");
        s1.put("key2", "value2_is_longer");
        s1.put("key3", "value3");
        Check.eq("ex: get key1", () -> s1.get("key1"), "value1");
        Check.eq("ex: get missing", () -> s1.get("key4"), "");
        s1.shutdown();
        kvstore.base.KVStore s2 = new kvstore.base.KVStore(medium);
        Check.eq("ex: new store is empty before restore", () -> s2.get("key1"), "");
        s2.put("key4", "value4");
        s2.restore();
        Check.eq("ex: restored values", () -> s2.get("key1") + "|" + s2.get("key2") + "|" + s2.get("key3"), "value1|value2_is_longer|value3");
        Check.eq("ex: unsaved key4 discarded by restore", () -> s2.get("key4"), "");

        Check.eq("get after shutdown throws", () -> throwsOnClosed(() -> s1.get("key1")), "IllegalStateException");
        Check.eq("put after shutdown throws", () -> throwsOnClosed(() -> s1.put("a", "b")), "IllegalStateException");
        Check.eq("restore with nothing saved: empty store", () -> {
            kvstore.base.KVStore s = new kvstore.base.KVStore(new kvstore.base.InMemoryMedium());
            s.put("x", "y");
            s.restore();
            return s.get("x");
        }, "");
        Check.eq("Unicode, empty strings, separators and digits round-trip", () -> {
            kvstore.base.InMemoryMedium m = new kvstore.base.InMemoryMedium();
            kvstore.base.KVStore s = new kvstore.base.KVStore(m);
            s.put("", "empty key");
            s.put("empty value", "");
            s.put("中文键", "值😀 emoji é");
            s.put("a:b,c\n=d", "\u0000\t|]}");
            s.put("12", "34");
            s.shutdown();
            kvstore.base.KVStore t = new kvstore.base.KVStore(m);
            t.restore();
            return List.of(t.get(""), t.get("empty value"), t.get("中文键"), t.get("a:b,c\n=d"), t.get("12"));
        }, List.of("empty key", "", "值😀 emoji é", "\u0000\t|]}", "34"));
        Check.eq("update keeps the latest value", () -> {
            kvstore.base.InMemoryMedium m = new kvstore.base.InMemoryMedium();
            kvstore.base.KVStore s = new kvstore.base.KVStore(m);
            s.put("k", "v1");
            s.put("k", "v2");
            s.shutdown();
            kvstore.base.KVStore t = new kvstore.base.KVStore(m);
            t.restore();
            return t.get("k");
        }, "v2");
        Check.eq("10^4 keys, 10^6 chars total", () -> {
            kvstore.base.InMemoryMedium m = new kvstore.base.InMemoryMedium();
            kvstore.base.KVStore s = new kvstore.base.KVStore(m);
            for (int i = 0; i < 10_000; i++) s.put("k" + i, "v".repeat(90) + i);
            s.shutdown();
            kvstore.base.KVStore t = new kvstore.base.KVStore(m);
            t.restore();
            return t.get("k0").length() + " " + t.get("k9999").endsWith("9999");
        }, "91 true");
        Check.eq("restore is a full replace, also of keys loaded earlier", () -> {
            kvstore.base.InMemoryMedium m = new kvstore.base.InMemoryMedium();
            kvstore.base.KVStore a = new kvstore.base.KVStore(m);
            a.put("only-a", "1");
            a.shutdown();
            kvstore.base.KVStore b = new kvstore.base.KVStore(m);
            b.restore();
            b.put("only-b", "2");
            b.shutdown();
            kvstore.base.KVStore c = new kvstore.base.KVStore(m);
            c.restore();
            return c.get("only-a") + "," + c.get("only-b");
        }, "1,2");
    }

    static void fu1() {
        Check.section("KV store: FU1 (blob split into parts of at most sizeLimit bytes)");
        kvstore.fu1.InMemoryMedium medium = new kvstore.fu1.InMemoryMedium(64);
        kvstore.fu1.KVStore s1 = new kvstore.fu1.KVStore(medium);
        s1.put("user1", "Alice_Johnson_from_New_York");
        s1.put("user2", "Bob_Smith_from_Los_Angeles");
        s1.put("user3", "Charlie_Brown_from_Chicago");
        s1.put("user4", "Diana_Prince_from_San_Francisco");
        s1.put("user5", "Eve_Williams_from_Seattle");
        Check.eq("ex: gets before shutdown", () -> s1.get("user1") + "|" + s1.get("user3") + "|" + s1.get("user_nonexistent"),
                "Alice_Johnson_from_New_York|Charlie_Brown_from_Chicago|");
        s1.shutdown();
        Check.eq("ex: data split into several parts, each <= 64 bytes", () -> {
            List<Integer> sizes = medium.partSizes();
            return sizes.size() >= 3 && sizes.stream().allMatch(x -> x <= 64);
        }, true);
        kvstore.fu1.KVStore s2 = new kvstore.fu1.KVStore(medium);
        Check.eq("ex: empty before restore", () -> s2.get("user1"), "");
        s2.put("temp_key", "temp_value");
        s2.restore();
        Check.eq("ex: restored from all parts", () -> s2.get("user1") + "|" + s2.get("user2") + "|" + s2.get("user5"),
                "Alice_Johnson_from_New_York|Bob_Smith_from_Los_Angeles|Eve_Williams_from_Seattle");
        Check.eq("ex: temp_key gone", () -> s2.get("temp_key"), "");

        for (int limit : new int[]{1, 3, 7, 64, 1_000_000}) {
            Check.eq("sizeLimit " + limit + ": every part fits and everything comes back", () -> {
                kvstore.fu1.InMemoryMedium m = new kvstore.fu1.InMemoryMedium(limit);
                kvstore.fu1.KVStore s = new kvstore.fu1.KVStore(m);
                for (int i = 0; i < 50; i++) s.put("key" + i, "value-" + i);
                s.shutdown();
                kvstore.fu1.KVStore t = new kvstore.fu1.KVStore(m);
                t.restore();
                boolean ok = m.partSizes().stream().allMatch(x -> x <= limit);
                for (int i = 0; i < 50; i++) ok &= t.get("key" + i).equals("value-" + i);
                return ok;
            }, true);
        }
        Check.eq("a second save replaces all old parts", () -> {
            kvstore.fu1.InMemoryMedium m = new kvstore.fu1.InMemoryMedium(5);
            kvstore.fu1.KVStore a = new kvstore.fu1.KVStore(m);
            for (int i = 0; i < 20; i++) a.put("k" + i, "long-value-" + i);
            a.shutdown();
            int before = m.partSizes().size();
            kvstore.fu1.KVStore b = new kvstore.fu1.KVStore(m);
            b.put("x", "y");
            b.shutdown();
            kvstore.fu1.KVStore c = new kvstore.fu1.KVStore(m);
            c.restore();
            return (m.partSizes().size() < before) + " " + c.get("x") + " [" + c.get("k0") + "]";
        }, "true y []");
        Check.eq("an empty store saves just the 4-byte header and restores empty", () -> {
            kvstore.fu1.InMemoryMedium m = new kvstore.fu1.InMemoryMedium(8);
            new kvstore.fu1.KVStore(m).shutdown();
            kvstore.fu1.KVStore t = new kvstore.fu1.KVStore(m);
            t.put("a", "b");
            t.restore();
            return t.get("a");
        }, "");
        Check.eq("closed store still throws", () -> throwsOnClosed(() -> s1.get("user1")), "IllegalStateException");
        Check.eq("restore reopens a shut-down store", () -> {
            kvstore.fu1.KVStore s = new kvstore.fu1.KVStore(new kvstore.fu1.InMemoryMedium(8));
            s.put("a", "1");
            s.shutdown();
            s.restore();
            s.put("b", "2");
            return s.get("a") + s.get("b");
        }, "12");
        Check.eq("base: restore reopens too", () -> {
            kvstore.base.KVStore s = new kvstore.base.KVStore(new kvstore.base.InMemoryMedium());
            s.shutdown();
            s.restore();
            return s.get("x");
        }, "");
        Check.eq("sizeLimit <= 0 is rejected (it would loop forever)", () -> {
            try { new kvstore.fu1.InMemoryMedium(0); return "accepted"; } catch (IllegalArgumentException e) { return "IllegalArgumentException"; }
        }, "IllegalArgumentException");
    }

    static void randomRoundTrips() {
        Check.section("KV store: random maps round-trip through both versions");
        Random r = new Random(131);
        int bad = 0;
        String first = null;
        String alphabet = "ab:,|\n\u0000é中😀";
        for (int it = 0; it < 500; it++) {
            Map<String, String> expected = new HashMap<>();
            kvstore.base.InMemoryMedium m0 = new kvstore.base.InMemoryMedium();
            kvstore.fu1.InMemoryMedium m1 = new kvstore.fu1.InMemoryMedium(1 + r.nextInt(20));
            kvstore.base.KVStore a = new kvstore.base.KVStore(m0);
            kvstore.fu1.KVStore b = new kvstore.fu1.KVStore(m1);
            for (int i = 0, n = r.nextInt(30); i < n; i++) {
                String k = rnd(r, alphabet), v = rnd(r, alphabet);
                expected.put(k, v);
                a.put(k, v);
                b.put(k, v);
            }
            a.shutdown();
            b.shutdown();
            kvstore.base.KVStore a2 = new kvstore.base.KVStore(m0);
            kvstore.fu1.KVStore b2 = new kvstore.fu1.KVStore(m1);
            a2.restore();
            b2.restore();
            for (Map.Entry<String, String> e : expected.entrySet())
                if (!a2.get(e.getKey()).equals(e.getValue()) || !b2.get(e.getKey()).equals(e.getValue())) {
                    if (bad++ == 0) first = "key " + e.getKey() + " expected " + e.getValue();
                    break;
                }
        }
        if (bad == 0) Check.eq("random maps (Unicode, separators, empty strings)", 0, 0);
        else Check.fail("random maps", bad + " maps lost data. First: " + first);
    }

    static String rnd(Random r, String alphabet) {
        StringBuilder sb = new StringBuilder();
        int[] cps = alphabet.codePoints().toArray();
        for (int i = 0, n = r.nextInt(6); i < n; i++) sb.appendCodePoint(cps[r.nextInt(cps.length)]);
        return sb.toString();
    }
}
