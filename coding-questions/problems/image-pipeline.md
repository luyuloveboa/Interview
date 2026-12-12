# Image Processing Pipeline

**Company tags:** `Anthropic`

> The statement is reconstructed from candidate reports (the original uses Python and Pillow); details such as the
> rounding rule and the operation list may differ from what your interviewer gives you. Confirm them first.

Images are grayscale `width x height` grids (`Image`). A file holds a tiny text format, `IMG w h p1 p2 ...`
(`ImageCodec`), standing in for PNG / JPEG. `ImageStore` stands in for the disk and counts reads.
A pipeline is a list of operation strings applied left to right:

| Operation | Effect | Output size |
|---|---|---|
| `resize W H` | nearest-neighbour to exactly W x H | W x H |
| `scale F` | both sides times F > 0 | each side `max(1, round_half_up(side * F))` |
| `rotate D` | D a multiple of 90, clockwise; negative = counter-clockwise | 90 / 270 swap width and height |
| `crop X Y W H` | window with top-left (X, Y); must lie inside the image | W x H |
| `flip h` / `flip v` | mirror left-right / top-bottom | unchanged |

| Version | Requirement |
|---|---|
| base | `Pipeline.apply(image, ops)` and `Pipeline.outputSize(w, h, ops)`: predict the exact output size without touching pixels |
| FU1 | m images x n pipelines -> m * n files `img{i}_pipe{j}.png` in `outputDir`, in (i, j) order; no repeated work |
| FU2 | Same output, processed in parallel on a fixed thread pool |
| FU3 | Corrupt, unsupported, oversized or missing files (and bad pipelines) must not stop the batch: one result per pair, ok or failed with a reason |

## base: operations and exact sizes

### Thought process
1. Parse each operation string once into a `Step` with two methods: `size(w, h)` (pure arithmetic) and
   `apply(image)`. `outputSize` folds `size` over the steps: O(steps), no pixels. This is the part interviewers
   probe with "what size will this print?": rotation by 90 / 270 swaps the sides, scale rounds each side.
2. Rotation by index mapping, never by repeated 90° turns: for 90° clockwise the new image is `h x w` and
   `dst(x, y) = src(y, h - 1 - x)` (the top-left pixel lands in the top-right corner). 270° is
   `src(w - 1 - y, x)`, 180° is `src(w - 1 - x, h - 1 - y)`. Normalise the angle with `((d % 360) + 360) % 360`.
3. Resize: nearest neighbour, `src(x * W / w, y * H / h)` with integer division (use `long` to avoid overflow).
4. Validate at parse time what can be checked without the image (unknown op, angle not a multiple of 90,
   non-positive sizes). A crop window can only be checked against the actual size, so that check runs at apply
   (and in `size`, so a bad crop is caught before any pixel work).
5. Do size math in `long`: `scale 1e10` or `resize 65536 65536` would wrap an `int`. More than
   `Integer.MAX_VALUE` pixels throws `IllegalArgumentException("output too large: WxH")`, also in `Image`'s constructor.

### Complexity
Per operation O(output pixels); `outputSize` O(number of operations).

## FU1: m x n batch without repeated work

### Thought process
1. Compile each pipeline once (n parses, not m * n).
2. Decode each distinct path once (`Map<path, Image>`); a path listed twice still gets outputs at both indexes.
3. Output name: strip trailing `/` from the directory; empty directory -> no leading separator.
4. Talking point: pipelines that share a prefix (`[rotate 90, flip h]` and `[rotate 90, scale 2]`) could share
   the intermediate image through a prefix tree of operations. Worth mentioning, only worth building if many
   pipelines share long prefixes.

### Complexity
Time O(m * n * pixels per op * ops) for the transforms, plus one decode per distinct path. Memory: all decoded
inputs stay cached; with many large images, process one image at a time (all n pipelines) and drop it.

## FU2: parallel

### Thought process
1. Two stages chained with `CompletableFuture` on one fixed pool: one decode task per distinct path
   (`computeIfAbsent` on a map of futures, so a repeated path is not decoded twice), then one transform task
   per pair, started by `thenApplyAsync` as soon as its image is ready. No worker blocks waiting for another task.
2. Collect the futures in (i, j) order, so the result order does not depend on finish order.
3. Shut the pool down in `finally` (`shutdownNow` also cancels pending work after a failure). Unwrap
   `CompletionException` so callers see the same `IOException` as the sequential version.
4. Threads vs processes: Java threads run CPU work in parallel. In Python (the original language) the GIL makes
   CPU-bound Pillow work a job for `ProcessPoolExecutor` (send paths, not pixel arrays, to avoid pickling large
   data), while reading / writing files can stay on threads.
5. Bounding memory: with thousands of large images, cap the number of decoded images alive at once
   (a `Semaphore` acquired before decode and released after the image's last pipeline).

### Complexity
Same total work; wall time roughly total / threads when CPU-bound.

## FU3: bad inputs

### Thought process
1. A decode result is either an image or a reason (`Decoded`). Reasons: `not found`, `unsupported format`
   (first token is not `IMG`), `corrupt: ...` (bad numbers, wrong pixel count), `too large: WxH`
   (checked right after the header, before allocating pixels: a decompression-bomb guard).
2. A pipeline that does not parse fails only its own column (`bad pipeline: ...`); an operation that fails on
   one image (a crop larger than a small image) fails only that pair; a failed write fails only that pair.
   Before applying, predict the largest image the pipeline creates (O(steps), no pixels); over `maxPixels` ->
   `output too large: WxH` for that pair, because an `OutOfMemoryError` from `resize 40000 40000` would kill the batch.
3. If both the input and the pipeline are bad, report the input reason.
4. Tasks never complete exceptionally (every failure becomes a `Result`), so `join()` never throws and the
   batch always returns m * n results. A bad file is still read only once.
5. More to discuss: retry transient I/O errors with backoff; a per-image timeout; write outputs to a temp name
   and rename, so a crash never leaves half-written files; a summary (ok / failed counts by reason).
