package unixtail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import testutil.Check;

public class UnixTailTest {
    public static void main(String[] args) { run(); }

    static Path dir;

    public static void run() {
        try {
            dir = Files.createTempDirectory("unixtail-test");
            try {
                base();
                baseRandomChunks();
                fu1Bytes();
                fu1Command();
                fu2Follow();
                fu2RotationAndLoop();
            } finally {
                deleteTree(dir);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---------------------------------------------------------------- helpers

    static int fileNo = 0;

    static Path file(String content) {
        Path p = dir.resolve("f" + (fileNo++) + ".txt");
        write(p, content);
        return p;
    }

    static void write(Path p, String content) {
        try { Files.write(p, content.getBytes(StandardCharsets.UTF_8)); } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    static void append(Path p, byte[] bytes) {
        try { Files.write(p, bytes, StandardOpenOption.APPEND); } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    static void append(Path p, String s) { append(p, s.getBytes(StandardCharsets.UTF_8)); }

    interface IoCall { Object call() throws IOException; }

    /** Result or the exception's simple class name. */
    static Object io(IoCall c) {
        try { return c.call(); } catch (IOException | RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var s = Files.walk(root)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** Reference: split the whole file and take the last n. */
    static List<String> reference(String content, int n) {
        List<String> lines = new ArrayList<>(Arrays.asList(content.split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        return lines.subList(Math.max(0, lines.size() - n), lines.size());
    }

    // ---------------------------------------------------------------- base

    static void base() {
        Check.section("base: tail -n");
        Path abc = file("a\nb\nc\n");
        Check.eq("last 2", io(() -> unixtail.base.Tail.lastLines(abc, 2)), List.of("b", "c"));
        Check.eq("n = 0", io(() -> unixtail.base.Tail.lastLines(abc, 0)), List.of());
        Check.eq("n larger than the file", io(() -> unixtail.base.Tail.lastLines(abc, 10)), List.of("a", "b", "c"));
        Check.eq("n equals line count", io(() -> unixtail.base.Tail.lastLines(abc, 3)), List.of("a", "b", "c"));
        Path noNl = file("a\nb\nc");
        Check.eq("no trailing newline: last line still counts", io(() -> unixtail.base.Tail.lastLines(noNl, 2)), List.of("b", "c"));
        Check.eq("no trailing newline, n = 1", io(() -> unixtail.base.Tail.lastLines(noNl, 1)), List.of("c"));
        Path empty = file("");
        Check.eq("empty file", io(() -> unixtail.base.Tail.lastLines(empty, 5)), List.of());
        Path nl = file("\n");
        Check.eq("a single empty line", io(() -> unixtail.base.Tail.lastLines(nl, 3)), List.of(""));
        Path blanks = file("x\n\n\ny\n\n");
        Check.eq("blank lines are lines", io(() -> unixtail.base.Tail.lastLines(blanks, 3)), List.of("", "y", ""));
        Path one = file("only");
        Check.eq("one line, no newline", io(() -> unixtail.base.Tail.lastLines(one, 1)), List.of("only"));
        Check.eq("chunk of 1 byte", io(() -> unixtail.base.Tail.lastLines(abc, 2, 1)), List.of("b", "c"));
        Path cjk = file("第一行\n第二行\n第三行\n");
        Check.eq("UTF-8 with 1-byte chunks", io(() -> unixtail.base.Tail.lastLines(cjk, 2, 1)), List.of("第二行", "第三行"));
        Check.eq("missing file", io(() -> unixtail.base.Tail.lastLines(dir.resolve("nope"), 1)), "NoSuchFileException");
        Check.eq("negative n", io(() -> unixtail.base.Tail.lastLines(abc, -1)), "IllegalArgumentException");

        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 200_000; i++) big.append("line ").append(i).append('\n');
        Path bigFile = file(big.toString());
        Check.eq("big file", io(() -> unixtail.base.Tail.lastLines(bigFile, 3)), List.of("line 199997", "line 199998", "line 199999"));
    }

    static void baseRandomChunks() {
        Check.section("base: random files x chunk sizes vs reference");
        Random rnd = new Random(1);
        String alphabet = "ab\n\né中😀 ";
        String firstBad = null;
        int cases = 0;
        for (int t = 0; t < 60; t++) {
            StringBuilder sb = new StringBuilder();
            int len = rnd.nextInt(40);
            for (int i = 0; i < len; i++) sb.appendCodePoint(alphabet.codePointAt(alphabet.offsetByCodePoints(0, rnd.nextInt(alphabet.codePointCount(0, alphabet.length())))));
            String content = sb.toString();
            Path p = file(content);
            for (int chunk = 1; chunk <= 7; chunk++) {
                int n = rnd.nextInt(8), c = chunk;
                Object got = io(() -> unixtail.base.Tail.lastLines(p, n, c));
                Object got2 = io(() -> unixtail.base.Tail.lastLines(p, n, 1));
                cases++;
                if (!got.equals(reference(content, n)) || !got2.equals(got))
                    if (firstBad == null) firstBad = "content=" + content.replace("\n", "\\n") + " n=" + n + " got=" + got;
            }
        }
        Check.eq("all match (" + cases + " cases)", firstBad == null ? "ok" : firstBad, "ok");
    }

    // ---------------------------------------------------------------- FU1

    static String bytesOf(Path p, long n) {
        Object r = io(() -> unixtail.fu1.Tail.lastBytes(p, n));
        return r instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : r.toString();
    }

    static void fu1Bytes() {
        Check.section("FU1: tail -c, UTF-8 safe");
        Path h = file("héllo");                                    // h(1) é(2) l l o = 6 bytes
        Check.eq("cut inside é moves forward", bytesOf(h, 4), "llo");
        Check.eq("cut at a character start", bytesOf(h, 5), "éllo");
        Check.eq("more than the file", bytesOf(h, 100), "héllo");
        Check.eq("zero", bytesOf(h, 0), "");
        Path emoji = file("a😀");                                  // 1 + 4 bytes
        Check.eq("inside a 4-byte character", bytesOf(emoji, 3), "");
        Check.eq("whole emoji", bytesOf(emoji, 4), "😀");
        Check.eq("empty file", bytesOf(file(""), 3), "");
        Check.eq("missing", bytesOf(dir.resolve("nope"), 3), "NoSuchFileException");
        Path junk = dir.resolve("junk.bin");
        io(() -> Files.write(junk, new byte[]{'a', (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80}));
        Check.eq("invalid UTF-8: skips at most 3 continuation bytes",
                io(() -> unixtail.fu1.Tail.lastBytes(junk, 5).length), 2);
        Check.eq("bad chunk rejected", io(() -> unixtail.fu1.Tail.lastLinesBytes(h, 1, 0)), "IllegalArgumentException");
        Check.eq("raw lines keep the missing newline",
                io(() -> new String(unixtail.fu1.Tail.lastLinesBytes(file("a\nb\nc"), 2, 3), StandardCharsets.UTF_8)), "b\nc");
    }

    static String cmd(String... args) {
        var o = unixtail.fu1.TailCommand.execute(args);
        return o.exitCode() + "|" + o.stdout() + "|" + o.stderr();
    }

    static void fu1Command() {
        Check.section("FU1: command line, multiple files");
        StringBuilder twelve = new StringBuilder();
        for (int i = 1; i <= 12; i++) twelve.append(i).append('\n');
        Path a = file(twelve.toString());
        Path b = file("x\ny");                                     // no trailing newline
        String an = a.toString(), bn = b.toString();
        Check.eq("default 10 lines", cmd(an), "0|3\n4\n5\n6\n7\n8\n9\n10\n11\n12\n|");
        Check.eq("-n 2", cmd("-n", "2", an), "0|11\n12\n|");
        Check.eq("-n2", cmd("-n2", an), "0|11\n12\n|");
        Check.eq("-c 3", cmd("-c", "3", an), "0|12\n|");
        Check.eq("last of -n / -c wins", cmd("-c", "3", "-n", "1", an), "0|12\n|");
        Check.eq("headers for several files", cmd("-n", "1", an, bn),
                "0|==> " + an + " <==\n12\n\n==> " + bn + " <==\ny|");
        Check.eq("no newline added after a file without one", cmd("-n", "1", bn, an),
                "0|==> " + bn + " <==\ny\n==> " + an + " <==\n12\n|");
        Check.eq("-q drops headers", cmd("-q", "-n", "1", an, bn), "0|12\ny|");
        String missing = dir.resolve("missing.txt").toString();
        Check.eq("missing file: error, others still printed, exit 1", cmd("-n", "1", missing, an),
                "1|==> " + an + " <==\n12\n|tail: cannot open '" + missing + "' for reading: No such file or directory\n");
        Check.eq("directory", cmd(dir.toString()), "1||tail: error reading '" + dir + "': Is a directory\n");
        Check.eq("bad number", cmd("-n", "abc", an), "1||tail: invalid number of lines: 'abc'\n");
        Check.eq("negative number", cmd("-c", "-5", an), "1||tail: invalid number of bytes: '-5'\n");
        Check.eq("+N form rejected", cmd("-n", "+2", an), "1||tail: '+N' (start at line N) is not supported\n");
        Check.eq("missing argument", cmd(an, "-n"), "1||tail: option requires an argument -- 'n'\n");
        Check.eq("unknown option", cmd("-z", an), "1||tail: invalid option -- 'z'\n");
        Check.eq("no files", cmd("-n", "3"), "1||tail: no files given (reading stdin is not supported)\n");
        Check.eq("huge -n is fine", cmd("-n", "99999999999", bn), "0|x\ny|");

        String text = "甲乙丙\n😀😀\nabc\n丁\n";
        Path u = file(text);
        String firstBad = null;
        for (int chunk = 1; chunk <= 9; chunk++) {
            for (int n = 0; n <= 5; n++) {
                var o = unixtail.fu1.TailCommand.execute(chunk, "-n", String.valueOf(n), u.toString());
                String want = n == 0 ? "" : String.join("\n", reference(text, n)) + "\n";
                if (!o.stdout().equals(want) && firstBad == null) firstBad = "chunk " + chunk + " n " + n + ": " + o.stdout();
            }
        }
        Check.eq("multi-byte text, every chunk size", firstBad == null ? "ok" : firstBad, "ok");
    }

    // ---------------------------------------------------------------- FU2

    static String ev(Object events) { return events.toString(); }

    static void fu2Follow() {
        Check.section("FU2: follow appends, partial lines, truncation");
        Path p = file("1\n2\n3\n");
        var f = new unixtail.fu2.Follower(p, 2);
        Check.eq("start: last lines", ev(io(f::start)), "[2, 3]");
        Check.eq("nothing new", ev(io(f::poll)), "[]");
        append(p, "4\n5\n");
        Check.eq("appended lines", ev(io(f::poll)), "[4, 5]");
        append(p, "hal");
        Check.eq("partial line held back", ev(io(f::poll)), "[]");
        append(p, "f\n");
        Check.eq("completed line", ev(io(f::poll)), "[half]");
        byte[] zhong = "中\n".getBytes(StandardCharsets.UTF_8);
        append(p, Arrays.copyOfRange(zhong, 0, 1));
        Check.eq("first byte of a character only", ev(io(f::poll)), "[]");
        append(p, Arrays.copyOfRange(zhong, 1, zhong.length));
        Check.eq("character split across writes decodes whole", ev(io(f::poll)), "[中]");

        append(p, "tail-without-newline");
        io(f::poll);
        write(p, "new\n");                                         // truncate in place to something shorter
        Check.eq("truncation: pending partial flushed, then marker, then new content",
                ev(io(f::poll)), "[tail-without-newline, [TRUNCATED], new]");
        write(p, "");
        Check.eq("truncated to empty", ev(io(f::poll)), "[[TRUNCATED]]");
        append(p, "again\n");
        Check.eq("then reads from the start", ev(io(f::poll)), "[again]");

        Path q = file("a\nb");
        var g = new unixtail.fu2.Follower(q, 5);
        Check.eq("start holds back a partial last line", ev(io(g::start)), "[a]");
        append(q, "c\n");
        Check.eq("which completes later", ev(io(g::poll)), "[bc]");

        Path r = file("x\ny\n");
        var h = new unixtail.fu2.Follower(r, 0);
        Check.eq("-n 0 prints nothing at start", ev(io(h::start)), "[]");
        append(r, "z\n");
        Check.eq("but follows", ev(io(h::poll)), "[z]");

        Path big = file("");
        var k = new unixtail.fu2.Follower(big, 1, 4);                // tiny chunk: many bounded reads per poll
        io(k::start);
        append(big, "line one\nline two\n");
        Check.eq("poll larger than a chunk", ev(io(k::poll)), "[line one, line two]");
        Check.eq("negative initial lines", io(() -> new unixtail.fu2.Follower(big, -1)), "IllegalArgumentException");
        Check.eq("chunk 0 rejected (would loop forever)", io(() -> new unixtail.fu2.Follower(big, 1, 0)), "IllegalArgumentException");
    }

    static void fu2RotationAndLoop() {
        Check.section("FU2: rotation, removal, follow loop");
        Path p = file("old1\nold2\n");
        var f = new unixtail.fu2.Follower(p, 1);
        Check.eq("start", ev(io(f::start)), "[old2]");
        Path fresh = dir.resolve("fresh.tmp");
        write(fresh, "n1\nn2\nn3\nn4\nn5\nn6\n");                  // longer than the old file: size alone would miss it
        Check.eq("rotate", io(() -> Files.move(fresh, p, StandardCopyOption.REPLACE_EXISTING)).toString(), p.toString());
        Check.eq("replacement detected, new file read from the start",
                ev(io(f::poll)), "[[REPLACED], n1, n2, n3, n4, n5, n6]");
        io(() -> { Files.delete(p); return null; });
        Check.eq("removed", ev(io(f::poll)), "[[MISSING]]");
        Check.eq("reported once", ev(io(f::poll)), "[]");
        write(p, "back\n");
        Check.eq("comes back", ev(io(f::poll)), "[[APPEARED], back]");

        var g = new unixtail.fu2.Follower(dir.resolve("later.log"), 3);
        Check.eq("start on a missing file", ev(io(g::start)), "[]");
        write(dir.resolve("later.log"), "hello\n");
        Check.eq("appears later", ev(io(g::poll)), "[[APPEARED], hello]");

        // follow(): the fake sleeper appends a line per "sleep" and records the interval; no real waiting
        Path log = file("start\n");
        var follower = new unixtail.fu2.Follower(log, 1);
        List<String> seen = new ArrayList<>();
        List<Long> sleeps = new ArrayList<>();
        int[] polls = {0};
        long t0 = System.nanoTime();
        Object res = io(() -> {
            try {
                follower.follow(ms -> { sleeps.add(ms); append(log, "tick" + sleeps.size() + "\n"); },
                        60_000, () -> polls[0]++ < 3, e -> seen.add(e.toString()));
            } catch (InterruptedException e) { throw new IOException(e); }
            return "done";
        });
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        Check.eq("follow ends when told", res, "done");
        Check.eq("follow output", seen, List.of("start", "tick1", "tick2"));
        Check.eq("slept through the injected sleeper", sleeps, List.of(60_000L, 60_000L, 60_000L));
        Check.eq("no real sleeping", elapsedMs < 1500, true);
    }
}
