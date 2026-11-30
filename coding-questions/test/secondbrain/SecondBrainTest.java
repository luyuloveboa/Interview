package secondbrain;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class SecondBrainTest {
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
        Check.section("Second brain: base (CRUD)");
        steps("ex", new secondbrain.base.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "Quick Ideas", "Idea 1", "note1"},
                {"createNote", 2, "quick ideas", "Duplicate?", ""},
                {"createNote", 3, "", "Empty title", ""},
                {"createNote", 4, "Meeting Notes", "Discuss X", "note2"},
                {"updateNote", 5, "note2", "Meeting Notes", "Keep same title, update content", true},
                {"updateNote", 6, "note2", "", "Try empty title", false},
                {"updateNote", 7, "note2", "Meeting Notes", "Same-title update with new content", true},
                {"updateNote", 8, "note2", "Quick Ideas", "Should fail: title taken", false},
                {"updateNote", 9, "note2", "Random Note", "Title successfully changed", true},
                {"getNote", 10, "note2", "note2|Random Note|Title successfully changed|4|9|default"},
                {"updateNote", 11, "note99", "Ghost Note", "Should fail: non-existent note", false},
                {"deleteNote", 12, "note2", true},
                {"deleteNote", 13, "note2", false},
                {"getNote", 14, "note2", ""},
        });
        steps("edge", new secondbrain.base.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "  Spaced  title ", "  keep\n whitespace ", "note1"},
                {"getNote", 2, "note1", "note1|  Spaced  title |  keep\n whitespace |1|1|default"},
                {"updateNote", 3, "note1", "  SPACED  TITLE ", "", true},           // own title in another case; empty content ok
                {"createNote", 4, "Other", "x", "note2"},
                {"updateNote", 5, "note1", "Renamed", "y", true},
                {"createNote", 6, "  spaced  title ", "z", "note3"},                // old title is free after a rename
                {"deleteNote", 7, "note2", true},
                {"createNote", 8, "other", "w", "note4"},                           // ids never reused; title reusable
                {"getNote", 9, "note1", "note1|Renamed|y|1|5|default"},
        });
    }

    static void fu1() {
        Check.section("Second brain: FU1 (links)");
        steps("ex", new secondbrain.fu1.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "alpha", "no links here", "note1"},
                {"createNote", 2, "beta", "see\n[[Alpha]]\n[[missing]]", "note2"},
                {"createNote", 3, "gamma", "links to\n[[beta]]\n[[alpha]]\n[[gamma]]", "note3"},
                {"getOutgoingLinks", 4, "note2", L("note1")},
                {"getOutgoingLinks", 5, "note3", L("note1", "note2")},
                {"getIncomingLinks", 6, "note1", L("note2", "note3")},
                {"getIncomingLinks", 7, "note3", L()},
                {"deleteNote", 8, "note2", true},
                {"getOutgoingLinks", 9, "note3", L("note1")},
                {"updateNote", 10, "note1", "alpha renamed", "new content", true},
                {"getOutgoingLinks", 11, "note3", L()},
        });
        secondbrain.fu1.SecondBrainSystem s = new secondbrain.fu1.SecondBrainSystem();
        for (int i = 1; i <= 10; i++) s.createNote(i, "t" + i, i == 1 ? "[[t2]]\n[[t10]]\n[[T2]]\nsee [[t3]] inline\n[[t4]] \n[[]]\n[[ t5 ]]" : "x");
        steps("edge", s, new Object[][]{
                {"getOutgoingLinks", 11, "note1", L("note10", "note2")},            // de-duplicated; sorted as strings
                {"getIncomingLinks", 12, "note3", L()},                             // inline link doesn't count
                {"getIncomingLinks", 13, "note4", L()},                             // trailing space: not the whole line
                {"getIncomingLinks", 14, "note5", L()},                             // "[[ t5 ]]" is not "t5"
                {"getIncomingLinks", 15, "note2", L("note1")},
                {"getOutgoingLinks", 16, "note99", L()},
                {"getIncomingLinks", 17, "note99", L()},
                {"updateNote", 18, "note7", "renamed", "[[t1]]", true},
                {"getIncomingLinks", 19, "note1", L("note7")},                      // resolved at query time
                {"createNote", 20, "t7", "", "note11"},                             // reuse note7's old title
                {"updateNote", 21, "note1", "t1", "[[t7]]", true},
                {"getOutgoingLinks", 22, "note1", L("note11")},                     // "t7" now means the new note
        });
    }

    static void fu2() {
        Check.section("Second brain: FU2 (workspaces)");
        steps("ex", new secondbrain.fu2.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "X Notes", "cross-level demo", "note1"},
                {"createNote", 2, "Y Notes", "content here", "note2"},
                {"createNote", 3, "Z Notes", "misc content", "note3"},
                {"createWorkspace", 4, "alpha", 2, true},
                {"createWorkspace", 5, "beta", 1, true},
                {"createWorkspace", 6, "alpha", 3, false},
                {"createWorkspace", 7, "gamma", 0, false},
                {"moveToWorkspace", 8, "note1", "alpha", true},
                {"moveToWorkspace", 9, "note2", "alpha", true},
                {"moveToWorkspace", 10, "note3", "alpha", false},
                {"moveToWorkspace", 11, "note3", "beta", true},
                {"getWorkspaceNotes", 12, "alpha", L("note1", "note2")},
                {"getWorkspaceNotes", 13, "beta", L("note3")},
                {"moveToWorkspace", 14, "note1", "default", true},
                {"moveToWorkspace", 15, "note1", "default", true},
                {"getWorkspaceNotes", 16, "alpha", L("note2")},
                {"getWorkspaceNotes", 17, "gamma", L()},
                {"getWorkspaceNotes", 18, "nonexistent", L()},
                {"moveToWorkspace", 19, "note2", "alpha", false},
                {"moveToWorkspace", 20, "note99", "alpha", false},
                {"moveToWorkspace", 21, "note2", "gamma", false},
                {"moveToWorkspace", 22, "note3", "nonexistent", false},
                {"deleteNote", 23, "note2", true},
                {"getWorkspaceNotes", 24, "alpha", L()},
                {"getNote", 25, "note2", ""},
        });
        steps("edge", new secondbrain.fu2.SecondBrainSystem(), new Object[][]{
                {"createWorkspace", 1, "default", 5, false},                       // "default" is not a workspace
                {"getWorkspaceNotes", 2, "default", L()},
                {"createNote", 3, "a", "", "note1"},
                {"createNote", 3, "b", "", "note2"},                                // same createdAt as note1
                {"createNote", 4, "c", "", "note3"},
                {"createWorkspace", 5, "w1", 1, true},
                {"createWorkspace", 6, "w2", 5, true},
                {"moveToWorkspace", 7, "note1", "w1", true},
                {"getNote", 8, "note1", "note1|a||3|3|w1"},                         // workspace shown; updatedAt unchanged
                {"moveToWorkspace", 9, "note1", "w2", true},                        // a move between workspaces
                {"moveToWorkspace", 10, "note2", "w1", true},                       // ...freed w1's slot
                {"moveToWorkspace", 11, "note3", "w2", true},
                {"moveToWorkspace", 12, "note2", "w2", true},
                {"getWorkspaceNotes", 13, "w2", L("note1", "note2", "note3")},      // createdAt, then id
                {"getWorkspaceNotes", 14, "w1", L()},
                {"deleteNote", 15, "note3", true},
                {"getWorkspaceNotes", 16, "w2", L("note1", "note2")},
                {"moveToWorkspace", 17, "note2", "default", true},
                {"getNote", 18, "note2", "note2|b||3|3|default"},
        });
    }

    static void fu3() {
        Check.section("Second brain: FU3 (merge + history)");
        steps("ex1", new secondbrain.fu3.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "Main", "Main content", "note1"},
                {"createNote", 2, "Appendix", "Extra details", "note2"},
                {"updateNote", 3, "note1", "Main", "Main content updated", true},
                {"createNote", 4, "Linker", "See\n[[Appendix]]\nfor more", "note3"},
                {"getOutgoingLinks", 5, "note3", L("note2")},
                {"getIncomingLinks", 6, "note2", L("note3")},
                {"mergeNotes", 7, "note1", "note2", true},
                {"getNote", 8, "note1", "note1|Main|Main content updated\nExtra details|1|7|default"},
                {"getNote", 9, "note2", ""},
                {"getNoteAt", 10, "note2", 5, "note2|Appendix|Extra details|2|2|default"},
                {"getNoteAt", 11, "note2", 7, ""},
                {"getOutgoingLinks", 12, "note3", L("note1")},
                {"getIncomingLinks", 13, "note1", L("note3")},
                {"mergeNotes", 14, "note1", "note1", false},
                {"getNoteAt", 15, "note1", 1, "note1|Main|Main content|1|1|default"},
                {"getNoteAt", 16, "note1", 7, "note1|Main|Main content updated\nExtra details|1|7|default"},
        });
        steps("ex2", new secondbrain.fu3.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "Note A", "Content A\n[[Note B]]", "note1"},
                {"createNote", 2, "Note B", "Content B", "note2"},
                {"createNote", 3, "Note C", "Links to\n[[Note A]]\n[[Note B]]", "note3"},
                {"createWorkspace", 4, "ws1", 5, true},
                {"moveToWorkspace", 5, "note1", "ws1", true},
                {"moveToWorkspace", 6, "note2", "ws1", true},
                {"getWorkspaceNotes", 7, "ws1", L("note1", "note2")},
                {"mergeNotes", 8, "note1", "note2", true},
                {"getWorkspaceNotes", 9, "ws1", L("note1")},
                {"getOutgoingLinks", 10, "note1", L()},
                {"getOutgoingLinks", 11, "note3", L("note1")},
        });
        steps("edge", new secondbrain.fu3.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "A", "a", "note1"},
                {"createNote", 2, "B", "b", "note2"},
                {"createNote", 3, "C", "c", "note3"},
                {"createNote", 4, "L", "[[a]]\n[[b]]\n[[c]]", "note4"},
                {"getNoteAt", 5, "note1", 0, ""},                                   // before it existed
                {"mergeNotes", 6, "note2", "note1", true},                          // A -> B
                {"mergeNotes", 7, "note3", "note2", true},                          // B -> C: A's alias follows
                {"getOutgoingLinks", 8, "note4", L("note3")},
                {"getNote", 9, "note3", "note3|C|c\nb\na|3|7|default"},
                {"createNote", 10, "a", "new A", ""},                               // a merged-away title stays taken
                {"createNote", 11, "E", "e", "note5"},
                {"updateNote", 12, "note5", "B", "e", false},                       // ...for renames too
                {"getOutgoingLinks", 12, "note4", L("note3")},
                {"mergeNotes", 12, "note3", "note99", false},
                {"createWorkspace", 13, "w", 1, true},
                {"moveToWorkspace", 14, "note3", "w", true},
                {"getNoteAt", 15, "note3", 13, "note3|C|c\nb\na|3|7|default"},
                {"getNoteAt", 16, "note3", 14, "note3|C|c\nb\na|3|7|w"},             // moves are part of history
                {"mergeNotes", 17, "note3", "note5", true},                         // target keeps its workspace
                {"getNote", 18, "note3", "note3|C|c\nb\na\ne|3|17|w"},
                {"deleteNote", 19, "note3", true},
                {"getOutgoingLinks", 20, "note4", L()},                             // aliases die with their target
                {"getNoteAt", 21, "note3", 18, "note3|C|c\nb\na\ne|3|17|w"},
                {"getNoteAt", 22, "note3", 19, ""},
                {"getNoteAt", 23, "note2", 6, "note2|B|b\na|2|6|default"},
                {"createNote", 24, "a", "new A", "note6"},                          // ...and so do the titles they hold
                {"getOutgoingLinks", 25, "note4", L("note6")},
        });
        steps("ex3 (merged title can't be reused)", new secondbrain.fu3.SecondBrainSystem(), new Object[][]{
                {"createNote", 1, "Note A", "Content A\n[[Note B]]", "note1"},
                {"createNote", 2, "Note B", "Content B", "note2"},
                {"createNote", 3, "Note C", "Links to\n[[Note A]]\n[[Note B]]", "note3"},
                {"createWorkspace", 4, "ws1", 5, true},
                {"moveToWorkspace", 5, "note1", "ws1", true},
                {"moveToWorkspace", 6, "note2", "ws1", true},
                {"getWorkspaceNotes", 7, "ws1", L("note1", "note2")},
                {"mergeNotes", 8, "note1", "note2", true},
                {"getWorkspaceNotes", 9, "ws1", L("note1")},
                {"getOutgoingLinks", 10, "note1", L()},
                {"getOutgoingLinks", 11, "note3", L("note1")},
                {"createNote", 12, "Note B", "Trying to reuse merged title", ""},
                {"getNoteAt", 13, "note2", 6, "note2|Note B|Content B|2|2|ws1"},
                {"getNoteAt", 14, "note2", 8, ""},
                {"getNoteAt", 15, "note1", 8, "note1|Note A|Content A\n[[Note B]]\nContent B|1|8|ws1"},
        });
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args).replace("\n", "\\n"), () -> call(target, (String) s[0], args), s[s.length - 1]);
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
    // Naive reference: snapshots every note after every step; resolves merged titles by searching
    // every note ever created for the most recent absorption of that title (no alias map).
    // ------------------------------------------------------------------------------------------

    public static class Ref {
        static class N {
            String id, title, content, ws = "default";
            int createdAt, updatedAt;
            boolean alive = true;
            Map<String, Integer> absorbed = new HashMap<>();          // lower title -> merge sequence number
        }
        final Map<String, N> all = new LinkedHashMap<>();
        final Map<String, Integer> caps = new HashMap<>();
        final TreeMap<Integer, Map<String, String>> snaps = new TreeMap<>();
        int created = 0, mergeSeq = 0;

        N live(String id) { N n = all.get(id); return n != null && n.alive ? n : null; }
        N byTitle(String t) { for (N n : all.values()) if (n.alive && n.title.equalsIgnoreCase(t)) return n; return null; }
        String fmt(N n) { return n.id + "|" + n.title + "|" + n.content + "|" + n.createdAt + "|" + n.updatedAt + "|" + n.ws; }
        <T> T done(int ts, T r) {
            Map<String, String> m = new HashMap<>();
            for (N n : all.values()) if (n.alive) m.put(n.id, fmt(n));
            snaps.put(ts, m);
            return r;
        }
        String resolve(String title) {
            N n = byTitle(title);
            if (n != null) return n.id;
            N best = null;
            int bestSeq = -1;
            for (N x : all.values()) {
                Integer s = x.absorbed.get(title.toLowerCase());
                if (s != null && s > bestSeq) { bestSeq = s; best = x; }
            }
            return best != null && best.alive ? best.id : null;
        }
        TreeSet<String> links(N n) {
            TreeSet<String> r = new TreeSet<>();
            for (String line : n.content.split("\n", -1))
                if (line.length() >= 4 && line.startsWith("[[") && line.endsWith("]]")) {
                    String t = resolve(line.substring(2, line.length() - 2));
                    if (t != null && !t.equals(n.id)) r.add(t);
                }
            return r;
        }

        public String createNote(int ts, String title, String content) {
            if (title.isEmpty() || resolve(title) != null) return done(ts, "");
            N n = new N();
            n.id = "note" + (++created); n.title = title; n.content = content; n.createdAt = n.updatedAt = ts;
            all.put(n.id, n);
            return done(ts, n.id);
        }
        public String getNote(int ts, String id) { N n = live(id); return done(ts, n == null ? "" : fmt(n)); }
        public boolean updateNote(int ts, String id, String title, String content) {
            N n = live(id);
            String o = title.isEmpty() ? null : resolve(title);
            if (n == null || title.isEmpty() || (o != null && !o.equals(id))) return done(ts, false);
            n.title = title; n.content = content; n.updatedAt = ts;
            return done(ts, true);
        }
        public boolean deleteNote(int ts, String id) { N n = live(id); if (n == null) return done(ts, false); n.alive = false; return done(ts, true); }
        public List<String> getOutgoingLinks(int ts, String id) { N n = live(id); return done(ts, n == null ? List.of() : new ArrayList<>(links(n))); }
        public List<String> getIncomingLinks(int ts, String id) {
            TreeSet<String> r = new TreeSet<>();
            if (live(id) != null) for (N o : all.values()) if (o.alive && links(o).contains(id)) r.add(o.id);
            return done(ts, new ArrayList<>(r));
        }
        public boolean createWorkspace(int ts, String w, int cap) {
            if (cap < 1 || w.equals("default") || caps.containsKey(w)) return done(ts, false);
            caps.put(w, cap);
            return done(ts, true);
        }
        int count(String w) { int c = 0; for (N n : all.values()) if (n.alive && n.ws.equals(w)) c++; return c; }
        public boolean moveToWorkspace(int ts, String id, String w) {
            N n = live(id);
            if (n == null) return done(ts, false);
            if (w.equals("default")) { n.ws = "default"; return done(ts, true); }
            if (!caps.containsKey(w) || n.ws.equals(w) || count(w) >= caps.get(w)) return done(ts, false);
            n.ws = w;
            return done(ts, true);
        }
        public List<String> getWorkspaceNotes(int ts, String w) {
            List<N> m = new ArrayList<>();
            if (caps.containsKey(w)) for (N n : all.values()) if (n.alive && n.ws.equals(w)) m.add(n);
            m.sort(Comparator.<N>comparingInt(n -> n.createdAt).thenComparing(n -> n.id));
            List<String> r = new ArrayList<>();
            for (N n : m) r.add(n.id);
            return done(ts, r);
        }
        public boolean mergeNotes(int ts, String t, String s) {
            N a = live(t), b = live(s);
            if (a == null || b == null || t.equals(s)) return done(ts, false);
            a.content = a.content + "\n" + b.content; a.updatedAt = ts;
            a.absorbed.putAll(b.absorbed);                              // keeps their original sequence numbers
            b.absorbed.clear();
            a.absorbed.put(b.title.toLowerCase(), ++mergeSeq);
            b.alive = false;
            return done(ts, true);
        }
        public String getNoteAt(int ts, String id, int at) {
            Map.Entry<Integer, Map<String, String>> e = snaps.floorEntry(at);
            String r = e == null ? "" : e.getValue().getOrDefault(id, "");
            return done(ts, r);
        }
    }

    static void randomVsReference() {
        Check.section("Second brain: random operation streams vs reference");
        String[] crud = {"createNote", "createNote", "getNote", "updateNote", "deleteNote"};
        String[] links = {"getOutgoingLinks", "getIncomingLinks"};
        String[] ws = {"createWorkspace", "moveToWorkspace", "moveToWorkspace", "getWorkspaceNotes"};
        String[] hist = {"mergeNotes", "mergeNotes", "getNoteAt", "getNoteAt"};
        List<String[]> opsByVersion = new ArrayList<>();
        opsByVersion.add(crud);
        opsByVersion.add(concat(crud, links));
        opsByVersion.add(concat(crud, links, ws));
        opsByVersion.add(concat(crud, links, ws, hist));
        String[] names = {"base", "FU1", "FU2", "FU3"};
        Random rnd = new Random(51);
        int cases = 600;
        for (int v = 0; v < 4; v++) {
            String[] ops = opsByVersion.get(v);
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                Object sys = v == 0 ? new secondbrain.base.SecondBrainSystem() : v == 1 ? new secondbrain.fu1.SecondBrainSystem()
                        : v == 2 ? new secondbrain.fu2.SecondBrainSystem() : new secondbrain.fu3.SecondBrainSystem();
                Ref ref = new Ref();
                StringBuilder log = new StringBuilder();
                for (int t = 1; t <= 35; t++) {
                    String op = ops[rnd.nextInt(ops.length)];
                    Object[] args = randomArgs(op, rnd, t);
                    Object exp = call(ref, op, args);
                    log.append("  ").append(op).append(Arrays.deepToString(args).replace("\n", "\\n")).append(" -> expected ")
                            .append(String.valueOf(exp).replace("\n", "\\n")).append('\n');
                    Check.Outcome got = Check.attempt(() -> call(sys, op, args));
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

    static String[] concat(String[]... parts) {
        List<String> r = new ArrayList<>();
        for (String[] p : parts) r.addAll(Arrays.asList(p));
        return r.toArray(new String[0]);
    }

    static Object[] randomArgs(String op, Random rnd, int t) {
        String[] titles = {"A", "a", "B", "b", "C", "Note", ""};
        String[] lines = {"[[A]]", "[[b]]", "[[c]]", "[[note]]", "text", "[[A]] inline", "[[]]"};
        String[] wss = {"w1", "w2", "default", "zz"};
        String id = "note" + (1 + rnd.nextInt(6)), id2 = "note" + (1 + rnd.nextInt(6));
        String title = titles[rnd.nextInt(titles.length)];
        StringBuilder content = new StringBuilder();
        for (int i = 0, n = rnd.nextInt(4); i < n; i++) content.append(i > 0 ? "\n" : "").append(lines[rnd.nextInt(lines.length)]);
        switch (op) {
            case "createNote": return new Object[]{t, title, content.toString()};
            case "updateNote": return new Object[]{t, id, title, content.toString()};
            case "createWorkspace": return new Object[]{t, wss[rnd.nextInt(wss.length)], rnd.nextInt(3)};
            case "moveToWorkspace": return new Object[]{t, id, wss[rnd.nextInt(wss.length)]};
            case "getWorkspaceNotes": return new Object[]{t, wss[rnd.nextInt(wss.length)]};
            case "mergeNotes": return new Object[]{t, id, id2};
            case "getNoteAt": return new Object[]{t, id, rnd.nextInt(t + 1)};
            default: return new Object[]{t, id};
        }
    }
}
