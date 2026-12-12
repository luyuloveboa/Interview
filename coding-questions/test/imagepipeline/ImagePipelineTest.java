package imagepipeline;

import imagepipeline.base.Pipeline;
import imagepipeline.fu1.BatchRunner;
import imagepipeline.fu2.ParallelBatchRunner;
import imagepipeline.fu3.RobustBatchRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import testutil.Check;

public class ImagePipelineTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsReference();
    }

    static final Image I23 = Image.of(new int[][]{{1, 2, 3}, {4, 5, 6}});           // 3 wide, 2 high

    static List<String> ops(String... s) { return List.of(s); }

    static String size(int w, int h, String... o) { return Arrays.toString(Pipeline.outputSize(w, h, ops(o))); }

    static Supplier<Object> err(Supplier<?> f) {
        return () -> { try { return "ok " + f.get(); } catch (RuntimeException e) { return e.getClass().getSimpleName(); } };
    }

    /** The exception's message, for checks that care about the reason. */
    static Supplier<Object> errMsg(Supplier<?> f) {
        return () -> { try { return "ok " + f.get(); } catch (RuntimeException e) { return e.getMessage(); } };
    }

    static void base() {
        Check.section("Image pipeline: base (operations, exact sizes)");
        Check.eq("rotate 90", Pipeline.apply(I23, ops("rotate 90")).toString(), "2x3[4 1/5 2/6 3]");
        Check.eq("rotate 180", Pipeline.apply(I23, ops("rotate 180")).toString(), "3x2[6 5 4/3 2 1]");
        Check.eq("rotate 270", Pipeline.apply(I23, ops("rotate 270")).toString(), "2x3[3 6/2 5/1 4]");
        Check.eq("rotate -90 = 270", Pipeline.apply(I23, ops("rotate -90")), Pipeline.apply(I23, ops("rotate 270")));
        Check.eq("rotate 360 = identity", Pipeline.apply(I23, ops("rotate 360")), I23);
        Check.eq("4 x rotate 90 = identity", Pipeline.apply(I23, ops("rotate 90", "rotate 90", "rotate 90", "rotate 90")), I23);
        Check.eq("flip h", Pipeline.apply(I23, ops("flip h")).toString(), "3x2[3 2 1/6 5 4]");
        Check.eq("flip v", Pipeline.apply(I23, ops("flip v")).toString(), "3x2[4 5 6/1 2 3]");
        Check.eq("crop", Pipeline.apply(I23, ops("crop 1 0 2 2")).toString(), "2x2[2 3/5 6]");
        Check.eq("resize up (nearest)", Pipeline.apply(I23, ops("resize 6 2")).toString(), "6x2[1 1 2 2 3 3/4 4 5 5 6 6]");
        Check.eq("resize down", Pipeline.apply(I23, ops("resize 1 1")).toString(), "1x1[1]");
        Check.eq("scale 2", Pipeline.apply(I23, ops("scale 2")).toString(), "6x4[1 1 2 2 3 3/1 1 2 2 3 3/4 4 5 5 6 6/4 4 5 5 6 6]");
        Check.eq("empty pipeline", Pipeline.apply(I23, ops()), I23);
        Check.eq("input not modified", I23.toString(), "3x2[1 2 3/4 5 6]");

        Check.eq("size: rotate 90 swaps", size(640, 480, "rotate 90"), "[480, 640]");
        Check.eq("size: scale rounds half up", size(5, 3, "scale 0.5"), "[3, 2]");             // 2.5 -> 3, 1.5 -> 2
        Check.eq("size: scale never below 1", size(5, 3, "scale 0.01"), "[1, 1]");
        Check.eq("size: chain", size(1920, 1080, "resize 1000 500", "rotate 90", "crop 0 0 100 200", "scale 1.5"), "[150, 300]");
        Check.eq("size: odd scale", size(333, 777, "scale 0.333"), "[111, 259]");

        Check.eq("unknown op", err(() -> Pipeline.compile(ops("blur 3"))), "IllegalArgumentException");
        Check.eq("rotate 45", err(() -> Pipeline.compile(ops("rotate 45"))), "IllegalArgumentException");
        Check.eq("resize 0", err(() -> Pipeline.compile(ops("resize 0 5"))), "IllegalArgumentException");
        Check.eq("scale -1", err(() -> Pipeline.compile(ops("scale -1"))), "IllegalArgumentException");
        Check.eq("too few args", err(() -> Pipeline.compile(ops("crop 1 2"))), "IllegalArgumentException");
        Check.eq("crop outside", err(() -> Pipeline.apply(I23, ops("crop 2 0 2 2"))), "IllegalArgumentException");
        Check.eq("crop outside: size check too", err(() -> Pipeline.outputSize(3, 2, ops("crop 0 1 1 2"))), "IllegalArgumentException");

        // Sizes are long math: more than Integer.MAX_VALUE pixels is an error, never a wrapped int.
        Check.eq("overflow: huge scale", errMsg(() -> size(10, 10, "scale 1e10")), "output too large: 100000000000x100000000000");
        Check.eq("overflow: resize just over int", errMsg(() -> size(1, 1, "resize 46341 46341")), "output too large: 46341x46341");
        Check.eq("no overflow: resize just under int", size(1, 1, "resize 46340 46340"), "[46340, 46340]");
        Check.eq("overflow: apply throws before allocating", errMsg(() -> Pipeline.apply(Image.of(new int[][]{{1}}), ops("resize 65536 65536"))),
                "output too large: 65536x65536");
        Check.eq("overflow: Image constructor", errMsg(() -> new Image(65536, 65536, new int[0])), "output too large: 65536x65536");
    }

    static ImageStore store(Object... pathAndImage) {
        ImageStore s = new ImageStore();
        try {
            for (int k = 0; k < pathAndImage.length; k += 2) {
                Object v = pathAndImage[k + 1];
                byte[] data = v instanceof Image img ? ImageCodec.encode(img) : ((String) v).getBytes(StandardCharsets.UTF_8);
                s.write((String) pathAndImage[k], data);
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return s;
    }

    static Image read(ImageStore s, String path) {
        try { return ImageCodec.decode(s.read(path)); } catch (Exception e) { return null; }
    }

    static void fu1() {
        Check.section("Image pipeline: FU1 (m images x n pipelines, no repeated work)");
        ImageStore s = store("a.png", I23, "b.png", Image.of(new int[][]{{7}}));
        List<List<String>> pipes = List.of(ops("rotate 90"), ops(), ops("scale 2", "flip h"));
        Supplier<Object> run = () -> {
            try { return BatchRunner.run(List.of("a.png", "b.png", "a.png"), s, pipes, "out//"); }
            catch (Exception e) { return e.toString(); }
        };
        Check.eq("outputs in (i, j) order", run, List.of(
                "out/img0_pipe0.png 2x3", "out/img0_pipe1.png 3x2", "out/img0_pipe2.png 6x4",
                "out/img1_pipe0.png 1x1", "out/img1_pipe1.png 1x1", "out/img1_pipe2.png 2x2",
                "out/img2_pipe0.png 2x3", "out/img2_pipe1.png 3x2", "out/img2_pipe2.png 6x4"));
        Check.eq("repeated path read once", s.readCount("a.png"), 1);
        Check.eq("other path read once", s.readCount("b.png"), 1);
        Check.eq("written pixels", read(s, "out/img0_pipe0.png").toString(), "2x3[4 1/5 2/6 3]");
        Check.eq("repeated path written twice", read(s, "out/img2_pipe0.png"), read(s, "out/img0_pipe0.png"));
        Check.eq("empty pipeline copies", read(s, "out/img1_pipe1.png").toString(), "1x1[7]");

        Check.eq("dir: trailing slashes stripped", BatchRunner.outputPath("res///", 1, 2), "res/img1_pipe2.png");
        Check.eq("dir: empty", BatchRunner.outputPath("", 0, 0), "img0_pipe0.png");
        Check.eq("dir: only slashes = root", BatchRunner.outputPath("//", 0, 0), "/img0_pipe0.png");
        Check.eq("dir: root", BatchRunner.outputPath("/", 0, 0), "/img0_pipe0.png");
        Check.eq("no images", (Supplier<Object>) () -> {
            try { return BatchRunner.run(List.of(), s, pipes, "o"); } catch (Exception e) { return e.toString(); }
        }, List.of());
        ImageStore s2 = store("a.png", I23);
        Check.eq("no pipelines: no outputs (input still decoded)", (Supplier<Object>) () -> {
            try { return BatchRunner.run(List.of("a.png"), s2, List.of(), "o").size() + " reads=" + s2.totalReads(); }
            catch (Exception e) { return e.toString(); }
        }, "0 reads=1");                                                       // decoding without pipelines is allowed but harmless
        Check.eq("bad file stops the batch", (Supplier<Object>) () -> {
            try { return BatchRunner.run(List.of("x"), store("x", "GIF89a"), pipes, "o"); }
            catch (Exception e) { return e.getClass().getSimpleName(); }
        }, "IOException");
    }

    static void fu2() {
        Check.section("Image pipeline: FU2 (parallel, same results)");
        ImageStore s = store("a.png", I23, "b.png", Image.of(new int[][]{{7}}));
        List<List<String>> pipes = List.of(ops("rotate 90"), ops(), ops("scale 2", "flip h"));
        for (int threads : new int[]{1, 2, 8}) {
            Check.eq("threads=" + threads, (Supplier<Object>) () -> {
                try { return ParallelBatchRunner.run(List.of("a.png", "b.png", "a.png"), s, pipes, "out", threads); }
                catch (Exception e) { return e.toString(); }
            }, List.of(
                    "out/img0_pipe0.png 2x3", "out/img0_pipe1.png 3x2", "out/img0_pipe2.png 6x4",
                    "out/img1_pipe0.png 1x1", "out/img1_pipe1.png 1x1", "out/img1_pipe2.png 2x2",
                    "out/img2_pipe0.png 2x3", "out/img2_pipe1.png 3x2", "out/img2_pipe2.png 6x4"));
        }
        Check.eq("each path read once per run", s.readCount("a.png") + "," + s.readCount("b.png"), "3,3");   // 3 runs above
        Check.eq("written pixels", read(s, "out/img0_pipe2.png").toString(), "6x4[3 3 2 2 1 1/3 3 2 2 1 1/6 6 5 5 4 4/6 6 5 5 4 4]");
        Check.eq("bad file still fails the batch", (Supplier<Object>) () -> {
            try { return ParallelBatchRunner.run(List.of("a", "x"), store("a", I23, "x", "IMG 2 2 1"), pipes, "o", 4); }
            catch (Exception e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
        }, "IOException: x: corrupt: expected 4 pixels, got 1");
        Check.eq("missing file", (Supplier<Object>) () -> {
            try { return ParallelBatchRunner.run(List.of("nope"), new ImageStore(), pipes, "o", 2); }
            catch (Exception e) { return e.getClass().getSimpleName(); }
        }, "FileNotFoundException");

        // Really parallel: each read waits until two reads are in flight at once. A sequential runner
        // never gets there, so its first read times out and the batch fails. Called directly (not in a
        // Check lambda) because the barrier wait is longer than Check's 2 s timeout.
        CyclicBarrier bothReading = new CyclicBarrier(2);
        ImageStore meet = new ImageStore() {
            @Override public byte[] read(String path) throws IOException {
                try { bothReading.await(5, TimeUnit.SECONDS); }
                catch (Exception e) { throw new IOException("reads did not overlap: " + e); }
                return super.read(path);
            }
        };
        try { meet.write("a", ImageCodec.encode(I23)); meet.write("b", ImageCodec.encode(I23)); }
        catch (Exception e) { throw new RuntimeException(e); }
        Object overlap;
        try { overlap = ParallelBatchRunner.run(List.of("a", "b"), meet, List.of(ops("flip h")), "p", 2); }
        catch (Exception e) { overlap = e.toString(); }
        Check.eq("two reads overlap with threads=2", overlap, List.of("p/img0_pipe0.png 3x2", "p/img1_pipe0.png 3x2"));
    }

    /** The size check runs on the header alone: an oversized body is never tokenized or parsed. */
    static void bombGuard() {
        Check.eq("too large wins over a bad body", decodeMsg("IMG 5000 5000 x 1 2".getBytes(StandardCharsets.UTF_8), 1_000_000),
                "too large: 5000x5000");
        Check.eq("bad size still reported", decodeMsg("IMG 0 5 1".getBytes(StandardCharsets.UTF_8), 100), "corrupt: bad size 0x5");
        Check.eq("huge header is too large", decodeMsg("IMG 3000000000 1 0".getBytes(StandardCharsets.UTF_8), 1_000_000),
                "too large: 3000000000x1");
        Check.eq("header past long is corrupt", decodeMsg("IMG 99999999999999999999 1".getBytes(StandardCharsets.UTF_8), 100),
                "corrupt: not a number: 99999999999999999999");
        Check.eq("missing size", decodeMsg("IMG 5".getBytes(StandardCharsets.UTF_8), 100), "corrupt: missing size");
        Check.eq("empty file", decodeMsg(new byte[0], 100), "unsupported format");
        Check.eq("too many pixels", decodeMsg("IMG 1 1 1 2".getBytes(StandardCharsets.UTF_8), 100), "corrupt: expected 1 pixels, got 2");
        Check.eq("int overflow pixel", decodeMsg("IMG 1 1 2147483648".getBytes(StandardCharsets.UTF_8), 100),
                "corrupt: not a number: 2147483648");
        Check.eq("min int pixel", decodeMsg("IMG 2 1 -2147483648 +7".getBytes(StandardCharsets.UTF_8), 100), "2x1[-2147483648 7]");

        // A real 4M-token body ("0 0 0 ..."). Splitting it into Strings would allocate well over 8 MB;
        // reading just the header allocates almost nothing. Measured on this thread, HotSpot only.
        byte[] bomb = new byte[8_000_000];
        byte[] head = "IMG 5000 5000 ".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(head, 0, bomb, 0, head.length);
        for (int i = head.length; i < bomb.length; i++) bomb[i] = (byte) ((i - head.length) % 2 == 0 ? '0' : ' ');
        Check.eq("oversized body rejected", decodeMsg(bomb, 1_000_000), "too large: 5000x5000");
        java.lang.management.ThreadMXBean mx = java.lang.management.ManagementFactory.getThreadMXBean();
        if (mx instanceof com.sun.management.ThreadMXBean hs && hs.isThreadAllocatedMemorySupported()) {
            hs.setThreadAllocatedMemoryEnabled(true);
            long tid = Thread.currentThread().getId();
            decodeMsg(bomb, 1_000_000);                                       // warm up
            long before = hs.getThreadAllocatedBytes(tid);
            decodeMsg(bomb, 1_000_000);
            long used = hs.getThreadAllocatedBytes(tid) - before;
            Check.eq("oversized body not read (allocates < 1 MB)", used < 1_000_000 ? "ok" : used + " bytes", "ok");
        }
    }

    static String decodeMsg(byte[] data, long maxPixels) {
        try { return ImageCodec.decode(data, maxPixels).toString(); }
        catch (ImageCodec.BadImageException e) { return e.getMessage(); }
    }

    static void fu3() {
        Check.section("Image pipeline: FU3 (bad inputs don't stop the batch)");
        ImageStore s = store(
                "ok.png", I23,
                "gif.gif", "GIF89a....",
                "short.png", "IMG 2 2 1 2 3",
                "nan.png", "IMG 1 1 x",
                "big.png", "IMG 5000 5000",                                   // header alone; pixels never read
                "tiny.png", Image.of(new int[][]{{9}}));
        List<String> inputs = List.of("ok.png", "gif.gif", "short.png", "nan.png", "big.png", "missing.png", "tiny.png", "ok.png", "gif.gif");
        List<List<String>> pipes = List.of(ops("crop 1 1 2 1"), ops("blur 9"), ops("rotate 90"));
        List<RobustBatchRunner.Result> r = RobustBatchRunner.run(inputs, s, pipes, "o", 4, 1_000_000);
        List<String> got = new ArrayList<>();
        for (RobustBatchRunner.Result x : r) got.add(x.toString());
        Check.eq("one result per pair", r.size(), 27);
        Check.eq("ok + crop", got.get(0), "o/img0_pipe0.png 2x1");
        Check.eq("bad pipeline fails its own column", got.get(1), "o/img0_pipe1.png FAILED bad pipeline: unknown operation: blur 9");
        Check.eq("ok + rotate", got.get(2), "o/img0_pipe2.png 2x3");
        Check.eq("unsupported", got.get(3), "o/img1_pipe0.png FAILED unsupported format");
        Check.eq("corrupt: short", got.get(6), "o/img2_pipe0.png FAILED corrupt: expected 4 pixels, got 3");
        Check.eq("corrupt: not a number", got.get(9), "o/img3_pipe0.png FAILED corrupt: not a number: x");
        Check.eq("too large", got.get(12), "o/img4_pipe0.png FAILED too large: 5000x5000");
        bombGuard();
        Check.eq("missing", got.get(15), "o/img5_pipe0.png FAILED not found");
        Check.eq("op fails on a small image only", got.get(18), "o/img6_pipe0.png FAILED crop 1 1 2 1 is outside a 1x1 image");
        Check.eq("small image + rotate ok", got.get(20), "o/img6_pipe2.png 1x1");
        Check.eq("bad input reason wins over bad pipeline", got.get(4), "o/img1_pipe1.png FAILED unsupported format");
        Check.eq("repeated good path read once", s.readCount("ok.png"), 1);
        Check.eq("repeated bad path: 2nd copy fails too", got.subList(24, 27), List.of(
                "o/img8_pipe0.png FAILED unsupported format", "o/img8_pipe1.png FAILED unsupported format",
                "o/img8_pipe2.png FAILED unsupported format"));
        Check.eq("repeated bad path read once", s.readCount("gif.gif"), 1);
        Check.eq("failed outputs not written", s.exists("o/img1_pipe0.png"), false);
        Check.eq("good outputs written", read(s, "o/img7_pipe2.png").toString(), "2x3[4 1/5 2/6 3]");
        long okCount = r.stream().filter(RobustBatchRunner.Result::ok).count();
        Check.eq("ok count", okCount, 5L);                                    // ok.png x2 (crop, rotate) x2 copies + tiny rotate

        // A failed write fails only its own pair.
        ImageStore full = new ImageStore() {
            @Override public void write(String path, byte[] data) throws IOException {
                if (path.equals("w/img0_pipe1.png")) throw new IOException("disk full");
                super.write(path, data);
            }
        };
        try { full.write("a.png", ImageCodec.encode(I23)); } catch (Exception e) { throw new RuntimeException(e); }
        List<RobustBatchRunner.Result> w = RobustBatchRunner.run(List.of("a.png", "a.png"), full,
                List.of(ops("rotate 90"), ops("flip h")), "w", 2, 1_000_000);
        Check.eq("write fails only that pair", w.stream().map(Object::toString).toList(), List.of(
                "w/img0_pipe0.png 2x3", "w/img0_pipe1.png FAILED write failed: disk full",
                "w/img1_pipe0.png 2x3", "w/img1_pipe1.png 3x2"));
        Check.eq("failed write left no file", full.exists("w/img0_pipe1.png"), false);

        // A huge output (or intermediate) is refused from the predicted size, before any allocation.
        List<RobustBatchRunner.Result> big = RobustBatchRunner.run(List.of("a.png"), full,
                List.of(ops("rotate 90"), ops("resize 40000 40000"), ops("resize 40000 40000", "resize 1 1"), ops("scale 1e10")),
                "h", 2, 100);
        Check.eq("huge resize fails only that pair", big.stream().map(Object::toString).toList(), List.of(
                "h/img0_pipe0.png 2x3", "h/img0_pipe1.png FAILED output too large: 40000x40000",
                "h/img0_pipe2.png FAILED output too large: 40000x40000",
                "h/img0_pipe3.png FAILED output too large: 30000000000x20000000000"));
    }

    static void randomVsReference() {
        Check.section("Image pipeline: random (predicted size, parallel vs sequential, FU3 on good input)");
        Random rnd = new Random(7);
        String[] kinds = {"resize", "scale", "rotate", "flip", "crop"};
        int sizeMismatch = 0, parallelMismatch = 0, robustMismatch = 0;
        for (int iter = 0; iter < 200; iter++) {
            Image img = randomImage(rnd);
            List<String> o = new ArrayList<>();
            int w = img.width, h = img.height;
            for (int k = rnd.nextInt(5); k > 0; k--) {
                String kind = kinds[rnd.nextInt(kinds.length)];
                String op = switch (kind) {
                    case "resize" -> "resize " + (1 + rnd.nextInt(6)) + " " + (1 + rnd.nextInt(6));
                    case "scale" -> "scale " + (0.25 + rnd.nextInt(8) * 0.25);
                    case "rotate" -> "rotate " + (90 * (rnd.nextInt(9) - 4));
                    case "flip" -> rnd.nextBoolean() ? "flip h" : "flip v";
                    default -> {
                        int cw = 1 + rnd.nextInt(w), ch = 1 + rnd.nextInt(h);
                        yield "crop " + rnd.nextInt(w - cw + 1) + " " + rnd.nextInt(h - ch + 1) + " " + cw + " " + ch;
                    }
                };
                o.add(op);
                int[] wh = Pipeline.outputSize(w, h, List.of(op));
                w = wh[0]; h = wh[1];
            }
            Image out = Pipeline.apply(img, o);
            int[] predicted = Pipeline.outputSize(img.width, img.height, o);
            if (out.width != predicted[0] || out.height != predicted[1]) sizeMismatch++;
        }
        Check.eq("predicted size = actual size (200 pipelines)", sizeMismatch, 0);

        for (int iter = 0; iter < 30; iter++) {
            int m = rnd.nextInt(6), n = rnd.nextInt(4);
            ImageStore a = new ImageStore(), b = new ImageStore(), c = new ImageStore();
            List<String> paths = new ArrayList<>();
            for (int i = 0; i < m; i++) {
                String p = "in" + rnd.nextInt(3);
                paths.add(p);
                if (!a.exists(p)) {
                    Image img = randomImage(rnd);
                    for (ImageStore s : List.of(a, b, c)) try { s.write(p, ImageCodec.encode(img)); } catch (Exception e) { throw new RuntimeException(e); }
                }
            }
            List<List<String>> pipes = new ArrayList<>();
            for (int j = 0; j < n; j++) pipes.add(List.of("rotate " + 90 * rnd.nextInt(4), rnd.nextBoolean() ? "flip h" : "scale 1.5"));
            try {
                List<BatchRunner.Output> seq = BatchRunner.run(paths, a, pipes, "o");
                List<BatchRunner.Output> par = ParallelBatchRunner.run(paths, b, pipes, "o", 1 + rnd.nextInt(6));
                List<RobustBatchRunner.Result> rob = RobustBatchRunner.run(paths, c, pipes, "o", 3, Long.MAX_VALUE);
                if (!seq.equals(par)) parallelMismatch++;
                for (int k = 0; k < seq.size(); k++) {
                    BatchRunner.Output s = seq.get(k);
                    if (!Arrays.equals(a.read(s.path()), b.read(s.path()))) parallelMismatch++;
                    RobustBatchRunner.Result x = rob.get(k);
                    if (!x.ok() || !x.path().equals(s.path()) || x.width() != s.width() || !Arrays.equals(a.read(s.path()), c.read(s.path())))
                        robustMismatch++;
                }
                if (rob.size() != seq.size()) robustMismatch++;
            } catch (Exception e) {
                parallelMismatch++;
            }
        }
        Check.eq("parallel = sequential (30 batches)", parallelMismatch, 0);
        Check.eq("FU3 on good input = sequential", robustMismatch, 0);
    }

    static Image randomImage(Random rnd) {
        int w = 1 + rnd.nextInt(5), h = 1 + rnd.nextInt(5);
        int[] p = new int[w * h];
        for (int i = 0; i < p.length; i++) p[i] = rnd.nextInt(100);
        return new Image(w, h, p);
    }
}
