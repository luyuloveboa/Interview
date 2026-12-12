package agentloop;

import java.util.*;

/**
 * The message format of a tool-calling chat API, kept to what the agent loop needs:
 * a conversation is a list of messages; each message has a role and content blocks.
 *   assistant blocks: Text, ToolUse (the model asks us to call a tool)
 *   user blocks:      Text (the prompt), ToolResult (our answer to one ToolUse, matched by id)
 */
public final class Messages {
    private Messages() {}

    public sealed interface Block permits Text, ToolUse, ToolResult {}

    public record Text(String text) implements Block {
        @Override public String toString() { return "text:" + text; }
    }

    public record ToolUse(String id, String name, Map<String, Object> input) implements Block {
        @Override public String toString() { return "tool_use(" + id + "," + name + "," + new TreeMap<>(input) + ")"; }
    }

    public record ToolResult(String toolUseId, String content, boolean isError) implements Block {
        @Override public String toString() { return "tool_result(" + toolUseId + "," + content + (isError ? ",error" : "") + ")"; }
    }

    public record Message(String role, List<Block> content) {
        public Message { content = List.copyOf(content); }
        public static Message user(String text) { return new Message("user", List.of(new Text(text))); }
        @Override public String toString() { return role + content; }
    }

    public enum StopReason { END_TURN, TOOL_USE, MAX_TOKENS }

    public record ModelResponse(List<Block> content, StopReason stopReason) {
        public ModelResponse { content = List.copyOf(content); }
        public static ModelResponse text(String t) { return new ModelResponse(List.of(new Text(t)), StopReason.END_TURN); }
        public static ModelResponse tools(ToolUse... calls) { return new ModelResponse(List.of(calls), StopReason.TOOL_USE); }
    }

    /** What the model is told about a tool. */
    public record ToolSpec(String name, String description, List<String> requiredArgs) {}

    /** The model: given the whole conversation so far and the tool list, returns the next assistant turn. */
    public interface Model {
        ModelResponse next(List<Message> messages, List<ToolSpec> tools);
    }

    /** A tool the agent can run. Returns text for the model; may throw. */
    public interface Tool {
        ToolSpec spec();
        String call(Map<String, Object> input) throws Exception;
    }

    /** Joins the Text blocks of a response: the agent's final answer. */
    public static String text(List<Block> blocks) {
        StringBuilder sb = new StringBuilder();
        for (Block b : blocks) if (b instanceof Text t) sb.append(t.text());
        return sb.toString();
    }
}
