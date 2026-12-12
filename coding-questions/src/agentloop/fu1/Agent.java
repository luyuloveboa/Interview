package agentloop.fu1;

import agentloop.Messages.*;
import java.util.*;

/**
 * [FU1 NEW] Tool failures go back to the model instead of crashing the run. The model sees an error
 * ToolResult (isError = true) and can retry with fixed arguments, try another tool or explain the failure.
 * Turned into error results: unknown tool, missing required argument, the tool throwing.
 * Every ToolUse still gets exactly one ToolResult (the API rejects a turn with a missing result).
 */
public class Agent {
    private final Model model;
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<ToolSpec> specs = new ArrayList<>();
    private final int maxTurns;
    private final List<Message> messages = new ArrayList<>();

    public Agent(Model model, List<Tool> tools, int maxTurns) {
        this.model = model;
        this.maxTurns = maxTurns;
        for (Tool t : tools) {
            if (this.tools.put(t.spec().name(), t) != null) throw new IllegalArgumentException("duplicate tool " + t.spec().name());
            specs.add(t.spec());
        }
    }

    public String run(String prompt) {                                       // [FU1 CHANGED] no checked exceptions leak
        messages.add(Message.user(prompt));
        for (int turn = 0; turn < maxTurns; turn++) {
            ModelResponse r = model.next(List.copyOf(messages), specs);
            messages.add(new Message("assistant", r.content()));
            if (r.stopReason() != StopReason.TOOL_USE) return agentloop.Messages.text(r.content());
            List<Block> results = new ArrayList<>();
            for (Block b : r.content())
                if (b instanceof ToolUse use) results.add(execute(use));       // [FU1 CHANGED]
            messages.add(new Message("user", results));
        }
        throw new IllegalStateException("no answer after " + maxTurns + " model calls");
    }

    /** [FU1 NEW] Never throws: any problem becomes an error result the model can read. */
    ToolResult execute(ToolUse use) {
        Tool tool = tools.get(use.name());
        if (tool == null) return new ToolResult(use.id(), "unknown tool: " + use.name(), true);
        for (String arg : tool.spec().requiredArgs())
            if (!use.input().containsKey(arg)) return new ToolResult(use.id(), "missing argument: " + arg, true);
        try {
            return new ToolResult(use.id(), tool.call(use.input()), false);
        } catch (VirtualMachineError e) {                                  // out of memory, stack overflow: JVM trouble, rethrow
            throw e;
        } catch (Throwable e) {                                             // also AssertionError etc.
            return new ToolResult(use.id(), "error: " + describe(e), true);
        }
    }

    /** [FU1 NEW] The message, or the class name when there is none (a bare NPE would read "error: null"). */
    static String describe(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    public List<Message> transcript() { return List.copyOf(messages); }
}
