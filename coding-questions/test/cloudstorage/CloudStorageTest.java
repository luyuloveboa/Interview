package cloudstorage;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class CloudStorageTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsReference();
    }

    static List<String> L(String... s) { return new ArrayList<>(Arrays.asList(s)); }

    static void base() {
        Check.section("Cloud storage: base");
        steps("ex", new cloudstorage.base.CloudStorage(), new Object[][]{
                {"addFile", "/dir1/dir2/file.txt", 10, true},
                {"copyFile", "/not-existing.file", "/dir1/file.txt", false},
                {"copyFile", "/dir1/dir2/file.txt", "/dir1/file.txt", true},
                {"addFile", "/dir1/file.txt", 15, false},
                {"copyFile", "/dir1/file.txt", "/dir1/dir2/file.txt", false},
                {"getFileSize", "/dir1/file.txt", 10},
                {"getFileSize", "/not-existing.file", -1},
        });
        steps("edge", new cloudstorage.base.CloudStorage(), new Object[][]{
                {"addFile", "/a", 0, true},                                         // size 0 is a real file
                {"getFileSize", "/a", 0},
                {"copyFile", "/a", "/a", false},                                    // target exists (itself)
                {"addFile", "/A", 5, true},                                         // names are case-sensitive
                {"addFile", "/dir", 7, true},
                {"addFile", "/dir/x", 8, true},                                     // "/dir" is a file, not a folder
                {"copyFile", "/dir", "/dir/y", true},
                {"getFileSize", "/dir/y", 7},
                {"addFile", "!@#$%^&*()", 2_000_000_000, true},                     // any visible ASCII, big size
                {"getFileSize", "!@#$%^&*()", 2_000_000_000},
                {"getFileSize", "/dir/", -1},
        });
    }

    static void fu1() {
        Check.section("Cloud storage: FU1 (findFile)");
        steps("ex", new cloudstorage.fu1.CloudStorage(), new Object[][]{
                {"addFile", "/root/dir/another_dir/file.mp3", 10, true},
                {"addFile", "/root/file.mp3", 5, true},
                {"addFile", "/root/music/file.mp3", 7, true},
                {"copyFile", "/root/music/file.mp3", "/root/dir/file.mp3", true},
                {"findFile", "/root", ".mp3", L("/root/dir/another_dir/file.mp3(10)", "/root/dir/file.mp3(7)", "/root/music/file.mp3(7)", "/root/file.mp3(5)")},
                {"findFile", "/root", "file.txt", L()},
                {"findFile", "/dir", "file.mp3", L()},
        });
        steps("edge", new cloudstorage.fu1.CloudStorage(), new Object[][]{
                {"findFile", "", "", L()},                                          // empty storage
                {"addFile", "/b", 3, true},
                {"addFile", "/B", 3, true},
                {"addFile", "/a", 3, true},
                {"addFile", "/ab", 0, true},
                {"findFile", "", "", L("/B(3)", "/a(3)", "/b(3)", "/ab(0)")},       // ties: plain String order ('B' < 'a')
                {"findFile", "/ab", "b", L("/ab(0)")},                              // prefix and suffix may overlap
                {"findFile", "/a", "/ab", L("/ab(0)")},                             // the whole name can be the suffix
                {"findFile", "/ab", "/abc", L()},                                   // suffix longer than the name
                {"findFile", "/A", "", L()},                                        // case-sensitive
                {"copyFile", "/ab", "/abc", true},
                {"findFile", "/ab", "", L("/ab(0)", "/abc(0)")},
        });
    }

    static void fu2() {
        Check.section("Cloud storage: FU2 (users + capacity)");
        steps("negative capacity is rejected, nothing removed", new cloudstorage.fu2.CloudStorage(), new Object[][]{
                {"addUser", "u", 100, true},
                {"addFileBy", "u", "/a", 60, 40},
                {"updateCapacity", "u", -1, -1},
                {"getFileSize", "/a", 60},
                {"updateCapacity", "u", 0, 1},
                {"getFileSize", "/a", -1},
        });
        steps("ex", new cloudstorage.fu2.CloudStorage(), new Object[][]{
                {"addUser", "user1", 125, true},
                {"addUser", "user1", 100, false},
                {"addUser", "user2", 100, true},
                {"addFileBy", "user1", "/dir/file.big", 50, 75},
                {"addFileBy", "user1", "/file.med", 30, 45},
                {"addFileBy", "user2", "/file.med", 40, -1},
                {"copyFile", "/file.med", "/dir/another/file.med", true},
                {"copyFile", "/file.med", "/dir/another/another/file.med", false},
                {"addFileBy", "user1", "/dir/file.small", 10, 5},
                {"addFile", "/dir/admin_file", 200, true},
                {"addFileBy", "user1", "/dir/file.small", 5, -1},
                {"addFileBy", "user1", "/my_folder/file.huge", 100, -1},
                {"addFileBy", "user3", "/my_folder/file.huge", 100, -1},
                {"updateCapacity", "user1", 300, 0},
                {"updateCapacity", "user1", 50, 2},
                {"updateCapacity", "user2", 1000, 0},
        });
        steps("edge", new cloudstorage.fu2.CloudStorage(), new Object[][]{
                {"addUser", "admin", 10, false},                                    // admin can't be created
                {"addFileBy", "admin", "/x", 1, -1},                                // ...and isn't a regular user
                {"updateCapacity", "admin", 1, -1},
                {"addUser", "User1", 10, true},
                {"addUser", "user1", 10, true},                                     // ids are case-sensitive
                {"addFileBy", "user1", "/full", 10, 0},                             // exact fit
                {"addFileBy", "user1", "/one-more", 1, -1},
                {"copyFile", "/full", "/full2", false},                             // the copy counts for the owner
                {"addFile", "/admin", 1_000_000_000, true},
                {"copyFile", "/admin", "/admin2", true},                            // admin is unlimited
                {"addFileBy", "User1", "/m", 4, 6},
                {"addFileBy", "User1", "/k", 4, 2},
                {"addFileBy", "User1", "/z", 2, 0},
                {"updateCapacity", "User1", 6, 1},                                  // tie on 4: "/k" < "/m", so /k goes
                {"getFileSize", "/k", -1},
                {"getFileSize", "/m", 4},
                {"addFileBy", "User1", "/k", 1, -1},                                // 6 used out of 6
                {"addFile", "/k", 9, true},                                         // the removed name is free again
                {"updateCapacity", "User1", 0, 2},                                  // remove everything
                {"findFile", "/", "", L("/admin(1000000000)", "/admin2(1000000000)", "/full(10)", "/k(9)")},
                {"updateCapacity", "User1", 100, 0},
                {"addFileBy", "User1", "/m", 4, 96},
                {"updateCapacity", "nobody", 5, -1},
        });
    }

    static void fu3() {
        Check.section("Cloud storage: FU3 (compression)");
        steps("odd size: decompress restores the exact original", new cloudstorage.fu3.CloudStorage(), new Object[][]{
                {"addUser", "o", 100, true},
                {"addFileBy", "o", "/odd", 5, 95},
                {"compressFile", "o", "/odd", 98},
                {"getFileSize", "/odd.COMPRESSED", 2},
                {"copyFile", "/odd.COMPRESSED", "/x/odd.COMPRESSED", true},
                {"decompressFile", "o", "/odd.COMPRESSED", 93},
                {"getFileSize", "/odd", 5},
                {"decompressFile", "o", "/x/odd.COMPRESSED", 90},
                {"getFileSize", "/x/odd", 5},
                {"updateCapacity", "o", -5, -1},
        });
        steps("ex", new cloudstorage.fu3.CloudStorage(), new Object[][]{
                {"addUser", "user1", 1000, true},
                {"addUser", "user2", 500, true},
                {"addFileBy", "user1", "/dir/file.mp4", 500, 500},
                {"compressFile", "user2", "/dir/file.mp4", -1},
                {"compressFile", "user3", "/dir/file.mp4", -1},
                {"compressFile", "user1", "/folder/non_existing_file", -1},
                {"compressFile", "user1", "/dir/file.mp4", 750},
                {"getFileSize", "/dir/file.mp4.COMPRESSED", 250},
                {"getFileSize", "/dir/file.mp4", -1},
                {"copyFile", "/dir/file.mp4.COMPRESSED", "/file.mp4.COMPRESSED", true},
                {"addFileBy", "user1", "/dir/file.mp4", 500, 0},
                {"decompressFile", "user1", "/dir/file.mp4.COMPRESSED", -1},
                {"updateCapacity", "user1", 2000, 0},
                {"decompressFile", "user2", "/dir/file.mp4.COMPRESSED", -1},
                {"decompressFile", "user3", "/dir/file.mp4.COMPRESSED", -1},
                {"decompressFile", "user1", "/dir/file.mp4.COMPRESSED", -1},
                {"decompressFile", "user1", "/file.mp4.COMPRESSED", 750},
        });
        steps("edge", new cloudstorage.fu3.CloudStorage(), new Object[][]{
                {"addFile", "/adm", 10, true},
                {"compressFile", "admin", "/adm", -1},                              // admin isn't a regular user
                {"addUser", "u", 100, true},
                {"addFileBy", "u", "/a", 60, 40},
                {"compressFile", "u", "/a", 70},
                {"findFile", "/a.", "", L("/a.COMPRESSED(30)")},
                {"addFileBy", "u", "/b", 70, 0},
                {"decompressFile", "u", "/a.COMPRESSED", -1},                       // needs 30 more, has 0
                {"compressFile", "u", "/b", 35},
                {"decompressFile", "u", "/a.COMPRESSED", 5},                        // 35 left, needs 30
                {"decompressFile", "u", "/a", -1},                                  // not a compressed name
                {"decompressFile", "u", "/b.COMPRESSED", -1},                       // needs 35, has 5
                {"updateCapacity", "u", 65, 1},                                     // /a (60) is now the largest
                {"getFileSize", "/b.COMPRESSED", 35},
                {"addFileBy", "u", "/c", 10, 20},
                {"copyFile", "/c", "/c.COMPRESSED", true},
                {"compressFile", "u", "/c", -1},                                    // "/c.COMPRESSED" is taken
                {"getFileSize", "/c", 10},
                {"decompressFile", "u", "/c.COMPRESSED", -1},                       // "/c" exists
                {"decompressFile", "u", "/b.COMPRESSED", -1},                       // 55 of 65 used: needs 35, has 10
                {"updateCapacity", "u", 90, 0},
                {"decompressFile", "u", "/b.COMPRESSED", 0},                        // exact fit
        });
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> call(target, (String) s[0], args), s[s.length - 1]);
        }
    }

    static Object call(Object target, String method, Object[] args) {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                try {
                    return m.invoke(target, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        throw new IllegalArgumentException("no method " + method + "/" + args.length + " on " + target.getClass().getName());
    }

    // ------------------------------------------------------------------------------------------
    // Naive reference: one list of files; every capacity check sums the owner's files from scratch,
    // and updateCapacity finds the largest file by scanning, one removal at a time.
    // ------------------------------------------------------------------------------------------

    public static class Ref {
        static class F {
            String name, owner;
            int size;
            F(String name, int size, String owner) { this.name = name; this.size = size; this.owner = owner; }
        }
        final List<F> files = new ArrayList<>();
        final Map<String, Integer> caps = new HashMap<>();

        F get(String name) { for (F f : files) if (f.name.equals(name)) return f; return null; }
        long used(String u) { long s = 0; for (F f : files) if (f.owner.equals(u)) s += f.size; return s; }
        long left(String u) { return caps.get(u) - used(u); }

        public boolean addFile(String name, int size) {
            if (get(name) != null) return false;
            files.add(new F(name, size, "admin"));
            return true;
        }
        public boolean copyFile(String from, String to) {
            F f = get(from);
            if (f == null || get(to) != null) return false;
            if (caps.containsKey(f.owner) && left(f.owner) < f.size) return false;
            files.add(new F(to, f.size, f.owner));
            return true;
        }
        public int getFileSize(String name) { F f = get(name); return f == null ? -1 : f.size; }
        public List<String> findFile(String p, String s) {
            List<F> m = new ArrayList<>();
            for (F f : files) if (f.name.startsWith(p) && f.name.endsWith(s)) m.add(f);
            m.sort((a, b) -> a.size != b.size ? Integer.compare(b.size, a.size) : a.name.compareTo(b.name));
            List<String> r = new ArrayList<>();
            for (F f : m) r.add(f.name + "(" + f.size + ")");
            return r;
        }
        public boolean addUser(String u, int cap) {
            if (u.equals("admin") || caps.containsKey(u)) return false;
            caps.put(u, cap);
            return true;
        }
        public int addFileBy(String u, String name, int size) {
            if (!caps.containsKey(u) || get(name) != null || left(u) < size) return -1;
            files.add(new F(name, size, u));
            return (int) left(u);
        }
        public int updateCapacity(String u, int cap) {
            if (!caps.containsKey(u)) return -1;
            caps.put(u, cap);
            int n = 0;
            while (used(u) > cap) {
                F big = null;
                for (F f : files)
                    if (f.owner.equals(u) && (big == null || f.size > big.size || (f.size == big.size && f.name.compareTo(big.name) < 0))) big = f;
                files.remove(big);
                n++;
            }
            return n;
        }
        public int compressFile(String u, String name) {
            F f = get(name);
            if (!caps.containsKey(u) || f == null || !f.owner.equals(u) || get(name + ".COMPRESSED") != null) return -1;
            files.remove(f);
            files.add(new F(name + ".COMPRESSED", f.size / 2, u));
            return (int) left(u);
        }
        public int decompressFile(String u, String name) {
            F f = get(name);
            if (!caps.containsKey(u) || f == null || !f.owner.equals(u) || !name.endsWith(".COMPRESSED")) return -1;
            String orig = name.substring(0, name.length() - ".COMPRESSED".length());
            if (get(orig) != null || left(u) - f.size < 0) return -1;
            files.remove(f);
            files.add(new F(orig, f.size * 2, u));
            return (int) left(u);
        }
    }

    static void randomVsReference() {
        Check.section("Cloud storage: random operation streams vs reference");
        String[][] ops = {
                {"addFile", "addFile", "copyFile", "getFileSize"},
                {"addFile", "addFile", "copyFile", "getFileSize", "findFile"},
                {"addFile", "copyFile", "getFileSize", "findFile", "addUser", "addFileBy", "addFileBy", "addFileBy", "updateCapacity"},
                {"addFile", "copyFile", "getFileSize", "findFile", "addUser", "addFileBy", "addFileBy", "addFileBy", "updateCapacity",
                        "compressFile", "compressFile", "decompressFile", "decompressFile"},
        };
        String[] names = {"base", "FU1", "FU2", "FU3"};
        Random rnd = new Random(83);
        int cases = 600;
        for (int v = 0; v < 4; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                Object cs = v == 0 ? new cloudstorage.base.CloudStorage() : v == 1 ? new cloudstorage.fu1.CloudStorage()
                        : v == 2 ? new cloudstorage.fu2.CloudStorage() : new cloudstorage.fu3.CloudStorage();
                Ref ref = new Ref();
                StringBuilder log = new StringBuilder();
                for (int step = 0; step < 50; step++) {
                    String op = ops[v][rnd.nextInt(ops[v].length)];
                    Object[] args = randomArgs(op, rnd);
                    Object exp = call(ref, op, args);
                    log.append("  ").append(op).append(Arrays.deepToString(args)).append(" -> expected ").append(Check.show(exp)).append('\n');
                    Check.Outcome got = Check.attempt(() -> call(cs, op, args));
                    if (!got.matches(exp)) {
                        if (mismatches++ == 0) first = log + "  got: " + got;
                        break;
                    }
                }
            }
            String name = names[v] + ": random operation streams";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random streams went wrong. First one:\n" + first);
        }
    }

    static Object[] randomArgs(String op, Random rnd) {
        String[] base = {"/a", "/a/b", "/b", "/ab", "/a/b/c"};
        String[] userIds = {"u1", "u2", "admin", "ghost"};
        String[] prefixes = {"", "/a", "/b", "/a/"};
        String[] suffixes = {"", "b", "c", ".COMPRESSED"};
        String name = base[rnd.nextInt(base.length)] + (rnd.nextInt(3) == 0 ? ".COMPRESSED" : "");
        String u = userIds[rnd.nextInt(userIds.length)];
        int size = 2 * rnd.nextInt(8);                                       // even, so compression halves exactly
        switch (op) {
            case "addFile": return new Object[]{name, size};
            case "copyFile": return new Object[]{name, base[rnd.nextInt(base.length)] + (rnd.nextInt(3) == 0 ? ".COMPRESSED" : "")};
            case "getFileSize": return new Object[]{name};
            case "findFile": return new Object[]{prefixes[rnd.nextInt(prefixes.length)], suffixes[rnd.nextInt(suffixes.length)]};
            case "addUser": return new Object[]{u, rnd.nextInt(25)};
            case "addFileBy": return new Object[]{u, base[rnd.nextInt(base.length)], size};
            case "updateCapacity": return new Object[]{u, rnd.nextInt(25)};
            case "compressFile": return new Object[]{u, base[rnd.nextInt(base.length)]};
            default: return new Object[]{u, name};
        }
    }
}
