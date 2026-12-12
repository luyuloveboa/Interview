package imagepipeline.fu2;

import imagepipeline.Image;
import imagepipeline.ImageCodec;
import imagepipeline.ImageStore;
import imagepipeline.base.Pipeline;
import imagepipeline.fu1.BatchRunner;
import imagepipeline.fu1.BatchRunner.Output;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.*;

/**
 * [FU2 NEW] Same contract as FU1's BatchRunner, run on a fixed pool of {@code threads} workers.
 *
 * Two stages, chained with CompletableFuture so no worker ever blocks waiting on another task:
 *   1. one decode task per DISTINCT path (read + decode, I/O-heavy),
 *   2. one transform task per (image, pipeline) pair, started as soon as its image is decoded
 *      (apply + encode + write, CPU-heavy).
 * The result list is still in (i, j) order because futures are collected in that order,
 * whatever order they finish in.
 *
 * Java threads run CPU work truly in parallel (no GIL), so one pool is enough. In Python the
 * transform stage would go to a ProcessPoolExecutor and the decode stage could stay on threads.
 */
public class ParallelBatchRunner {
    public static List<Output> run(List<String> imagePaths, ImageStore store, List<List<String>> pipelines,
                                   String outputDir, int threads) throws IOException {
        List<Pipeline> compiled = new ArrayList<>();
        for (List<String> ops : pipelines) compiled.add(Pipeline.compile(ops));

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            Map<String, CompletableFuture<Image>> decoded = new HashMap<>();          // only touched by this thread
            List<CompletableFuture<Output>> futures = new ArrayList<>();
            for (int i = 0; i < imagePaths.size(); i++) {
                String src = imagePaths.get(i);
                CompletableFuture<Image> image = decoded.computeIfAbsent(src,
                        p -> CompletableFuture.supplyAsync(() -> decode(store, p), pool));
                for (int j = 0; j < compiled.size(); j++) {
                    Pipeline pipeline = compiled.get(j);
                    String path = BatchRunner.outputPath(outputDir, i, j);
                    futures.add(image.thenApplyAsync(img -> transformAndWrite(store, pipeline, img, path), pool));
                }
            }
            List<Output> out = new ArrayList<>();
            for (CompletableFuture<Output> f : futures) out.add(join(f));
            return out;
        } finally {
            pool.shutdownNow();                                                          // also cancels the rest after a failure
        }
    }

    static Image decode(ImageStore store, String path) {
        try {
            return ImageCodec.decode(store.read(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (ImageCodec.BadImageException e) {
            throw new UncheckedIOException(new IOException(path + ": " + e.getMessage(), e));
        }
    }

    static Output transformAndWrite(ImageStore store, Pipeline pipeline, Image img, String path) {
        Image result = pipeline.apply(img);
        try {
            store.write(path, ImageCodec.encode(result));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Output(path, result.width, result.height);
    }

    /** Unwraps the CompletionException so callers see the same exceptions as the sequential version. */
    static <T> T join(CompletableFuture<T> f) throws IOException {
        try {
            return f.join();
        } catch (CompletionException e) {
            Throwable c = e.getCause();
            if (c instanceof UncheckedIOException u) throw u.getCause();
            if (c instanceof RuntimeException r) throw r;
            throw e;
        }
    }
}
