package csvclassify.fu1;

import java.util.*;

/**
 * [FU1 NEW] Labels each row with one of a fixed set of labels by asking an LLM, batchSize rows per call.
 *
 * Prompt: the allowed labels, the reply format, then "ROWS:" and a JSON array of {"id": i, "row": {...}}
 * where i is the row's index in the input. Reply: a JSON array of {"id": i, "label": "..."}; text around it
 * (a ```json fence, a sentence) is ignored by taking the outermost [...].
 * Validation per row: the reply must give it exactly one label, and the label must be in the allowed set
 * (compared after trimming, case-insensitively, and returned in its canonical spelling). Ids not in the
 * batch are ignored. A failed call or an unreadable reply fails every row of that batch; other batches
 * still run.
 */
public class Classifier {
    /** label is null exactly when error is set. */
    public record Result(int row, String label, String error) {
        @Override public String toString() { return row + ":" + (label != null ? label : "ERR(" + error + ")"); }
    }

    private final LlmClient client;
    private final List<String> labels;
    private final Map<String, String> canonical = new HashMap<>();
    private final int batchSize;

    public Classifier(LlmClient client, List<String> labels, int batchSize) {
        if (labels.isEmpty()) throw new IllegalArgumentException("no labels");
        if (batchSize < 1) throw new IllegalArgumentException("batchSize must be >= 1");
        this.client = client;
        this.labels = List.copyOf(labels);
        this.batchSize = batchSize;
        for (String l : labels) canonical.put(l.trim().toLowerCase(Locale.ROOT), l);
    }

    public List<Result> classify(List<Map<String, String>> rows) {
        Result[] out = new Result[rows.size()];
        for (int start = 0; start < rows.size(); start += batchSize) {
            List<Integer> ids = new ArrayList<>();
            for (int k = start; k < Math.min(rows.size(), start + batchSize); k++) ids.add(k);
            for (Result r : classifyBatch(ids, rows)) out[r.row()] = r;
        }
        return Arrays.asList(out);
    }

    List<Result> classifyBatch(List<Integer> ids, List<Map<String, String>> rows) {
        String reply;
        try {
            reply = client.complete(prompt(ids, rows));
        } catch (LlmClient.LlmException e) {
            return failAll(ids, "llm error: " + e.getMessage());
        }
        Map<Long, List<Object>> byId;
        try {
            byId = parseReply(reply);
        } catch (IllegalArgumentException e) {
            return failAll(ids, "unparseable reply: " + e.getMessage());
        }
        List<Result> out = new ArrayList<>();
        for (int id : ids) out.add(validate(id, byId.get((long) id)));
        return out;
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
        if (given == null) return new Result(id, null, "missing from reply");
        if (given.size() > 1) return new Result(id, null, "duplicate id in reply");
        if (!(given.get(0) instanceof String s)) return new Result(id, null, "label is not a string");
        String label = canonical.get(s.trim().toLowerCase(Locale.ROOT));
        if (label == null) return new Result(id, null, "invalid label '" + s + "'");
        return new Result(id, label, null);
    }

    private static List<Result> failAll(List<Integer> ids, String error) {
        List<Result> out = new ArrayList<>();
        for (int id : ids) out.add(new Result(id, null, error));
        return out;
    }
}
