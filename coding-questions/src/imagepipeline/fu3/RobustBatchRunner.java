package imagepipeline.fu3;

import imagepipeline.Image;
import imagepipeline.ImageCodec;
import imagepipeline.ImageStore;
import imagepipeline.base.Pipeline;
import imagepipeline.fu1.BatchRunner;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/**
 * [FU3 NEW] Bad inputs must not stop the batch. Every (i, j) pair gets a Result, ok or failed with a reason:
 *   - missing file          -> "not found"
 *   - unknown format        -> "unsupported format"
 *   - unparsable contents   -> "corrupt: ..."
 *   - more than maxPixels   -> "too large: WxH" (checked from the header, before the pixels are read)
 *   - bad pipeline          -> "bad pipeline: ..." (only that pipeline's outputs fail)
 *   - op fails on an image  -> e.g. a crop outside a small image (only that pair fails)
 *   - output over maxPixels -> "output too large: WxH" (predicted from sizes, before any pixel is allocated)
 *   - write fails           -> "write failed: ..."
 * A bad input file is still read and decoded only once, and all n of its results share the reason.
 */
public class RobustBatchRunner {
    public record Result(String path, boolean ok, int width, int height, String error) {
        static Result ok(String path, Image img) { return new Result(path, true, img.width, img.height, null); }
        static Result failed(String path, String error) { return new Result(path, false, 0, 0, error); }
        @Override public String toString() { return ok ? path + " " + width + "x" + height : path + " FAILED " + error; }
    }

    /** [FU3 CHANGED] Returns a Result per pair instead of throwing; never throws for a bad input. */
    public static List<Result> run(List<String> imagePaths, ImageStore store, List<List<String>> pipelines,
                                   String outputDir, int threads, long maxPixels) {
        // [FU3 CHANGED] A pipeline that does not parse fails its own outputs only.
        List<Pipeline> compiled = new ArrayList<>();
        List<String> pipelineErrors = new ArrayList<>();
        for (List<String> ops : pipelines) {
            try {
                compiled.add(Pipeline.compile(ops));
                pipelineErrors.add(null);
            } catch (RuntimeException e) {
                compiled.add(null);
                pipelineErrors.add("bad pipeline: " + e.getMessage());
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            Map<String, CompletableFuture<Decoded>> decoded = new HashMap<>();
            List<CompletableFuture<Result>> futures = new ArrayList<>();
            for (int i = 0; i < imagePaths.size(); i++) {
                String src = imagePaths.get(i);
                CompletableFuture<Decoded> image = decoded.computeIfAbsent(src,
                        p -> CompletableFuture.supplyAsync(() -> decode(store, p, maxPixels), pool));
                for (int j = 0; j < compiled.size(); j++) {
                    String path = BatchRunner.outputPath(outputDir, i, j);
                    Pipeline pipeline = compiled.get(j);
                    String pipelineError = pipelineErrors.get(j);
                    futures.add(image.thenApplyAsync(d -> {
                        if (d.error != null) return Result.failed(path, d.error);
                        if (pipelineError != null) return Result.failed(path, pipelineError);
                        return transformAndWrite(store, pipeline, d.image, path, maxPixels);
                    }, pool));
                }
            }
            List<Result> out = new ArrayList<>();
            for (CompletableFuture<Result> f : futures) out.add(f.join());               // tasks never complete exceptionally
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /** [FU3 NEW] Either an image or the reason it could not be decoded. */
    record Decoded(Image image, String error) {}

    static Decoded decode(ImageStore store, String path, long maxPixels) {
        try {
            return new Decoded(ImageCodec.decode(store.read(path), maxPixels), null);
        } catch (FileNotFoundException e) {
            return new Decoded(null, "not found");
        } catch (ImageCodec.BadImageException e) {
            return new Decoded(null, e.getMessage());
        } catch (IOException | RuntimeException e) {
            return new Decoded(null, "read failed: " + e.getMessage());
        }
    }

    static Result transformAndWrite(ImageStore store, Pipeline pipeline, Image img, String path, long maxPixels) {
        Image result;
        try {
            // [FU3 NEW] An OutOfMemoryError would kill the whole batch, so refuse a huge image (final or
            // intermediate) from the predicted sizes first: O(steps), no pixels touched.
            int[] wh = pipeline.largestSize(img.width, img.height);
            if ((long) wh[0] * wh[1] > maxPixels) return Result.failed(path, "output too large: " + wh[0] + "x" + wh[1]);
            result = pipeline.apply(img);
        } catch (RuntimeException e) {                                                   // e.g. crop outside this image
            return Result.failed(path, e.getMessage());
        }
        try {
            store.write(path, ImageCodec.encode(result));
        } catch (IOException | RuntimeException e) {
            return Result.failed(path, "write failed: " + e.getMessage());
        }
        return Result.ok(path, result);
    }
}
