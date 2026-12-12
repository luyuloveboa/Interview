package csvclassify.fu2;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Labels each row with one of a fixed set of labels by asking an LLM, batchSize rows per call.
 *
 * Prompt: the allowed labels, the reply format, then "ROWS:" and a JSON array of {"id": i, "row": {...}}.
 * Reply: a JSON array of {"id": i, "label": "..."}; text around it is ignored by taking the outermost [...].
 * Validation per row: exactly one label, in the allowed set (trimmed, case-insensitive, returned in its
 * canonical spelling). Ids not in the batch are ignored.
 *
 * FU2:
 * - Cache: label by row content (its JSON with keys sorted, so column order does not matter). Rows that
 *   are already cached are not sent; identical rows in one input are sent once. Only successes are cached.
 *   The cache lives in this object, so it is tied to this label set.
 * - Retries: a transient LlmException or an unreadable reply is retried up to maxAttempts with exponential
 *   backoff (min(maxDelay, baseDelay * 2^(attempt-1))) through an injected Sleeper; anything else fails
 *   the batch at once. A readable reply with a bad label for one row fails only that row (not retried).
 * - Concurrency: batches run on a pool of maxConcurrent threads, so at most that many calls are in flight.
 * - Summary: counts, LLM calls, retries, and failures grouped by reason.
 */
public class Classifier {
    public interface Sleeper { void sleep(long ms) throws InterruptedException; }          // [FU2 NEW]

    public record Options(int batchSize, int maxConcurrent, int maxAttempts, long baseDelayMs, long maxDelayMs) {   // [FU2 NEW]
        public Options {
            if (batchSize < 1 || maxConcurrent < 1 || maxAttempts < 1 || baseDelayMs < 0 || maxDelayMs < 0)
                throw new IllegalArgumentException("bad options");
        }
        /** min(maxDelay, baseDelay * 2^(attempt-1)) without overflowing the shift. */
        long delayAfter(int attempt) {
            int shift = Math.min(attempt - 1, 62);
            return baseDelayMs > (maxDelayMs >> shift) ? maxDelayMs : Math.min(maxDelayMs, baseDelayMs << shift);
        }
    }

    /** label is null exactly when error is set. */
    public record Result(int row, String label, String error, boolean cached) {   // [FU2 CHANGED] cached
        @Override public String toString() {
            return row + ":" + (label != null ? label + (cached ? "(cached)" : "") : "ERR(" + error + ")");
        }
    }

    public record Summary(int total, int classified, int fromCache, int failed, int llmCalls, int retries,
                          Map<String, Integer> failuresByReason) {}   // [FU2 NEW]

    public record Report(List<Result> results, Summary summary) {}   // [FU2 NEW]

    private final LlmClient client;
    private final List<String> labels;
    private final Map<String, String> canonical = new HashMap<>();
    private final Options options;
    private final Sleeper sleeper;
    private final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();   // [FU2 NEW]

    public Classifier(LlmClient client, List<String> labels, Options options, Sleeper sleeper) {
        if (labels.isEmpty()) throw new IllegalArgumentException("no labels");
        this.client = client;
        this.labels = List.copyOf(labels);
        this.options = options;
        this.sleeper = sleeper;
        for (String l : labels) canonical.put(l.trim().toLowerCase(Locale.ROOT), l);
    }

    public Report classify(List<Map<String, String>> rows) {      // [FU2 CHANGED]
        Result[] out = new Result[rows.size()];
        // group rows by content; cached groups are answered at once
        Map<String, List<Integer>> pending = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            String key = key(rows.get(i));
            String hit = cache.get(key);
            if (hit != null) out[i] = new Result(i, hit, null, true);
            else pending.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
        }

        // one representative row per distinct content, in batches
        List<String> keys = new ArrayList<>(pending.keySet());
        AtomicInteger calls = new AtomicInteger(), retries = new AtomicInteger();
        if (!keys.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(options.maxConcurrent(),
                    (keys.size() + options.batchSize() - 1) / options.batchSize()));
            try {
                List<Future<List<Result>>> futures = new ArrayList<>();
                for (int s = 0; s < keys.size(); s += options.batchSize()) {
                    List<Integer> ids = new ArrayList<>();
                    for (String k : keys.subList(s, Math.min(keys.size(), s + options.batchSize()))) ids.add(pending.get(k).get(0));
                    futures.add(pool.submit(() -> classifyBatch(ids, rows, calls, retries)));
                }
                for (Future<List<Result>> f : futures) {
                    for (Result r : get(f)) {
                        String key = key(rows.get(r.row()));
                        if (r.label() != null) cache.put(key, r.label());
                        for (int i : pending.get(key)) out[i] = new Result(i, r.label(), r.error(), false);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        int classified = 0, fromCache = 0, failed = 0;
        Map<String, Integer> reasons = new TreeMap<>();
        for (Result r : out) {
            if (r.error() != null) { failed++; reasons.merge(reason(r.error()), 1, Integer::sum); }
            else if (r.cached()) fromCache++;
            else classified++;
        }
        return new Report(Arrays.asList(out),
                new Summary(rows.size(), classified, fromCache, failed, calls.get(), retries.get(), reasons));
    }

    public int cacheSize() { return cache.size(); }

    /** Workers turn every client error into failed rows, so this only throws on a bug or an interrupt. */
    private static List<Result> get(Future<List<Result>> f) {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("batch crashed", e.getCause());
        }
    }

    List<Result> classifyBatch(List<Integer> ids, List<Map<String, String>> rows,
                               AtomicInteger calls, AtomicInteger retries) {
        String prompt = prompt(ids, rows);
        String lastError = null;
        for (int attempt = 1; attempt <= options.maxAttempts(); attempt++) {   // [FU2 NEW] retry loop
            if (attempt > 1) {
                retries.incrementAndGet();
                try {
                    sleeper.sleep(options.delayAfter(attempt - 1));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return failAll(ids, "llm error: interrupted");
                }
            }
            String reply;
            try {
                calls.incrementAndGet();
                reply = client.complete(prompt);
            } catch (LlmClient.LlmException e) {
                lastError = "llm error: " + e.getMessage();
                if (e.transientError) continue;
                return failAll(ids, lastError);
            } catch (RuntimeException e) {                         // a buggy client must not kill the run
                return failAll(ids, "llm error: " + e);
            }
            Map<Long, List<Object>> byId;
            try {
                byId = parseReply(reply);
            } catch (IllegalArgumentException | ClassCastException e) {
                lastError = "unparseable reply: " + e.getMessage();
                continue;                                          // the model may do better next time
            }
            List<Result> out = new ArrayList<>();
            for (int id : ids) out.add(validate(id, byId.get((long) id)));
            return out;
        }
        return failAll(ids, lastError + " (after " + options.maxAttempts() + " attempts)");
    }

    public String prompt(List<Integer> ids, List<Map<String, String>> rows) {
        List<Object> items = new ArrayList<>();
        for (int id : ids) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("row", rows.get(id));
            items.add(item);
        }
        return "Classify each row into exactly one of these labels: " + Json.write(labels) + ".\n"
                + "Reply with only a JSON array of {\"id\": <id>, \"label\": <label>}, one entry per row.\n"
                + "ROWS:\n" + Json.write(items);
    }

    /** [FU2 NEW] Cache key: the row as JSON with sorted keys. */
    static String key(Map<String, String> row) { return Json.write(new TreeMap<>(row)); }

    /** [FU2 NEW] "invalid label 'x'" -> "invalid label", for the summary. */
    static String reason(String error) {
        int cut = error.length();
        for (String sep : new String[]{":", " '", " ("}) {
            int k = error.indexOf(sep);
            if (k >= 0) cut = Math.min(cut, k);
        }
        return error.substring(0, cut);
    }

    /** id -> every label value the reply gave for it (more than one means a duplicate). */
    static Map<Long, List<Object>> parseReply(String reply) {
        int a = reply.indexOf('['), b = reply.lastIndexOf(']');
        if (a < 0 || b < a) throw new IllegalArgumentException("no JSON array in reply");
        Object parsed = Json.parse(reply.substring(a, b + 1));
        Map<Long, List<Object>> byId = new HashMap<>();
        for (Object item : (List<?>) parsed) {
            if (!(item instanceof Map<?, ?> m) || !(m.get("id") instanceof Long id))
                throw new IllegalArgumentException("entry without a numeric id: " + Json.write(item));
            byId.computeIfAbsent(id, k -> new ArrayList<>()).add(m.get("label"));
        }
        return byId;
    }

    private Result validate(int id, List<Object> given) {
        if (given == null) return new Result(id, null, "missing from reply", false);
        if (given.size() > 1) return new Result(id, null, "duplicate id in reply", false);
        if (!(given.get(0) instanceof String s)) return new Result(id, null, "label is not a string", false);
        String label = canonical.get(s.trim().toLowerCase(Locale.ROOT));
        if (label == null) return new Result(id, null, "invalid label '" + s + "'", false);
        return new Result(id, label, null, false);
    }

    private static List<Result> failAll(List<Integer> ids, String error) {
        List<Result> out = new ArrayList<>();
        for (int id : ids) out.add(new Result(id, null, error, false));
        return out;
    }
}
