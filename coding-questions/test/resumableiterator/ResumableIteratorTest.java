package resumableiterator;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import testutil.Check;

public class ResumableIteratorTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        try {
            fu1();
            fu2();
            randomResume();
        } catch (IOException e) {
            Check.fail("io", e.toString());
        }
    }

    static <T> List<T> drain(Iterator<T> it) {
        List<T> out = new ArrayList<>();
        while (it.hasNext()) out.add(it.next());
        return out;
    }

    /** Writes a state to bytes and reads it back, as saving it and loading it in another process would. */
    static Object roundTrip(Object state) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (var out = new ObjectOutputStream(bytes)) { out.writeObject(state); }
            try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) { return in.readObject(); }
        } catch (IOException | ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static void base() {
        Check.section("base: list iterator");
        var it = new resumableiterator.base.ListIterator<>(List.of("a", "b", "c", "d"));
        Check.eq("first", it.next(), "a");
        Object s1 = it.getState();
        Check.eq("state is a value", s1, new resumableiterator.base.ListIterator.State(1));
        Check.eq("second", it.next(), "b");
        Check.eq("rest", drain(it), List.of("c", "d"));
        Check.eq("exhausted", it.hasNext(), false);
        Check.eq("next past end", err(it::next), "NoSuchElementException");
        it.setState(s1);
        Check.eq("resume from saved state", drain(it), List.of("b", "c", "d"));
        var other = new resumableiterator.base.ListIterator<>(List.of("a", "b", "c", "d"));
        other.setState(roundTrip(s1));
        Check.eq("serialized state works on a new iterator", other.next(), "b");
        Check.eq("bad state rejected", err(() -> other.setState("nonsense")), "IllegalArgumentException");
        Check.eq("out of range rejected", err(() -> other.setState(new resumableiterator.base.ListIterator.State(9))), "IllegalArgumentException");
        var empty = new resumableiterator.base.ListIterator<>(List.<String>of());
        Check.eq("empty list", empty.hasNext(), false);
        Check.eq("end state", empty.getState(), new resumableiterator.base.ListIterator.State(0));
    }

    static Path write(Path dir, String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
    }

    static void fu1() throws IOException {
        Check.section("FU1: lines of a file, state = byte offset");
        Path dir = Files.createTempDirectory("ri");
        Path f = write(dir, "a.txt", "one\ntwo\r\n\nnaïve 字\nlast");
        Object saved;
        try (var it = new resumableiterator.fu1.FileLineIterator(f)) {
            Check.eq("first", it.next(), "one");
            Check.eq("state after one line", it.getState(), new resumableiterator.fu1.FileLineIterator.State(4));
            Check.eq("hasNext does not move the state", it.hasNext() + " " + it.getState(), "true State[offset=4]");
            Object s = it.getState();
            saved = roundTrip(s);
            Check.eq("\\r dropped", it.next(), "two");
            Check.eq("empty line kept", it.next(), "");
            Check.eq("UTF-8", it.next(), "naïve 字");
            Check.eq("last line without newline", it.next(), "last");
            Check.eq("end", it.hasNext(), false);
            Object end = it.getState();
            it.setState(s);
            Check.eq("resume", drain(it), List.of("two", "", "naïve 字", "last"));
            it.setState(end);
            Check.eq("resume at end", it.hasNext(), false);
            Check.eq("bad state", err(() -> it.setState(new resumableiterator.fu1.FileLineIterator.State(-1))), "IllegalArgumentException");
        }
        try (var it2 = new resumableiterator.fu1.FileLineIterator(f)) {
            it2.setState(saved);
            Check.eq("resume from serialized state in a new iterator (new process)", it2.next(), "two");
        }
        try (var e = new resumableiterator.fu1.FileLineIterator(write(dir, "e.txt", ""))) {
            Check.eq("empty file", e.hasNext(), false);
        }
        try (var t = new resumableiterator.fu1.FileLineIterator(write(dir, "t.txt", "x\n"))) {
            Check.eq("trailing newline: no extra empty line", drain(t), List.of("x"));
        }
    }

    static void fu2() throws IOException {
        Check.section("FU2: many files, nested state");
        Path dir = Files.createTempDirectory("ri2");
        List<Path> files = List.of(write(dir, "1", "a\nb\n"), write(dir, "2", ""), write(dir, "3", "c"), write(dir, "4", ""), write(dir, "5", "d\ne\n"));
        try (var it = new resumableiterator.fu2.MultiFileIterator(files)) {
            Check.eq("all lines, empty files skipped", drain(it), List.of("a", "b", "c", "d", "e"));
            Check.eq("end state", it.getState(), new resumableiterator.fu2.MultiFileIterator.State(5, null));
        }
        try (var it = new resumableiterator.fu2.MultiFileIterator(files)) {
            it.next();
            it.next();
            Object atBoundary = it.getState();
            Check.eq("state at a file boundary points at the next non-empty file",
                    atBoundary, new resumableiterator.fu2.MultiFileIterator.State(2, new resumableiterator.fu1.FileLineIterator.State(0)));
            Check.eq("next", it.next(), "c");
            Object mid = it.getState();
            Check.eq("rest", drain(it), List.of("d", "e"));
            it.setState(mid);
            Check.eq("resume mid", drain(it), List.of("d", "e"));
            it.setState(atBoundary);
            Check.eq("resume at boundary", drain(it), List.of("c", "d", "e"));
            Check.eq("bad state", err(() -> it.setState(new resumableiterator.fu2.MultiFileIterator.State(9, null))), "IllegalArgumentException");
        }
        try (var it = new resumableiterator.fu2.MultiFileIterator(files)) {
            Check.eq("first", it.next(), "a");
            Check.eq("null inner state rejected",
                    err(() -> it.setState(new resumableiterator.fu2.MultiFileIterator.State(2, null))), "IllegalArgumentException");
            Check.eq("inner offset past end rejected",
                    err(() -> it.setState(new resumableiterator.fu2.MultiFileIterator.State(2, new resumableiterator.fu1.FileLineIterator.State(99)))),
                    "IllegalArgumentException");
            Check.eq("bad inner state leaves the position unchanged", it.next(), "b");
        }
        try (var it = new resumableiterator.fu2.MultiFileIterator(files)) {
            it.next();
            it.next();
            it.next();
            Object saved = roundTrip(it.getState());
            try (var fresh = new resumableiterator.fu2.MultiFileIterator(files)) {
                fresh.setState(saved);
                Check.eq("serialized nested state resumes in a new iterator", drain(fresh), List.of("d", "e"));
            }
        }
        try (var none = new resumableiterator.fu2.MultiFileIterator(List.of())) {
            Check.eq("no files", none.hasNext(), false);
        }
        try (var allEmpty = new resumableiterator.fu2.MultiFileIterator(List.of(files.get(1), files.get(3)))) {
            Check.eq("only empty files", drain(allEmpty), List.of());
        }
    }

    /** Stop at a random point, save, continue in a new iterator: output must equal one straight read. */
    static void randomResume() throws IOException {
        Check.section("random: save anywhere, serialize, resume in a new iterator");
        Random rnd = new Random(11);
        Path dir = Files.createTempDirectory("ri3");
        int bad = 0;
        for (int round = 0; round < 150; round++) {
            List<Path> files = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            for (int f = rnd.nextInt(5); f >= 0; f--) {
                StringBuilder sb = new StringBuilder();
                for (int l = rnd.nextInt(4); l > 0; l--) {
                    String line = "x".repeat(rnd.nextInt(3)) + rnd.nextInt(100);
                    expected.add(line);
                    sb.append(line).append(rnd.nextBoolean() ? "\n" : "\r\n");
                }
                files.add(write(dir, round + "_" + f, sb.toString()));
            }
            List<String> got = new ArrayList<>();
            Object state;
            try (var it = new resumableiterator.fu2.MultiFileIterator(files)) {
                for (int k = rnd.nextInt(expected.size() + 1); k > 0; k--) got.add(it.next());
                if (rnd.nextBoolean()) it.hasNext();
                state = it.getState();
            }
            try (var it = new resumableiterator.fu2.MultiFileIterator(files)) {
                it.setState(roundTrip(state));
                got.addAll(drain(it));
            }
            if (!got.equals(expected)) bad++;
        }
        Check.eq("150 random resumes", bad, 0);
    }
}
