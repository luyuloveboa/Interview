package imagepipeline.fu1;

import imagepipeline.Image;
import imagepipeline.ImageCodec;
import imagepipeline.ImageStore;
import imagepipeline.base.Pipeline;
import java.io.IOException;
import java.util.*;

/**
 * [FU1 NEW] m input images x n pipelines -> m * n output files named img{i}_pipe{j}.png in outputDir,
 * returned in (image index, pipeline index) order. No repeated work:
 *   - every pipeline is parsed once (not once per image),
 *   - every distinct input path is read and decoded once, even if it appears several times.
 */
public class BatchRunner {
    /** One written output: where it went and its size. */
    public record Output(String path, int width, int height) {
        @Override public String toString() { return path + " " + width + "x" + height; }
    }

    public static List<Output> run(List<String> imagePaths, ImageStore store, List<List<String>> pipelines, String outputDir)
            throws IOException {
        List<Pipeline> compiled = new ArrayList<>();
        for (List<String> ops : pipelines) compiled.add(Pipeline.compile(ops));      // parse once

        Map<String, Image> decoded = new HashMap<>();                                 // decode once per path
        List<Output> out = new ArrayList<>();
        for (int i = 0; i < imagePaths.size(); i++) {
            Image src = decoded.get(imagePaths.get(i));
            if (src == null) {
                src = decode(store, imagePaths.get(i));
                decoded.put(imagePaths.get(i), src);
            }
            for (int j = 0; j < compiled.size(); j++) {
                Image result = compiled.get(j).apply(src);
                String path = outputPath(outputDir, i, j);
                store.write(path, ImageCodec.encode(result));
                out.add(new Output(path, result.width, result.height));
            }
        }
        return out;
    }

    static Image decode(ImageStore store, String path) throws IOException {
        try {
            return ImageCodec.decode(store.read(path));
        } catch (ImageCodec.BadImageException e) {
            throw new IOException(path + ": " + e.getMessage(), e);                  // base behaviour: one bad file stops the batch
        }
    }

    /** Trailing '/' are stripped from outputDir, but "/" (or "//") stays the root; an empty dir means no leading separator. */
    public static String outputPath(String outputDir, int i, int j) {
        String dir = outputDir.replaceAll("/+$", "");
        String name = "img" + i + "_pipe" + j + ".png";
        if (dir.isEmpty()) return outputDir.isEmpty() ? name : "/" + name;
        return dir + "/" + name;
    }
}
