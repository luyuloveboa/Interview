package agentloop.base;

import agentloop.Messages.*;
import java.util.*;

/**
 * The agent loop:
 *   1. send the conversation + tool specs to the model
 *   2. append the assistant turn to the conversation
 *   3. if the model stopped to use tools: run each ToolUse, append ONE user message holding all the
 *      ToolResults (same order, matched by id), go to 1
 *   4. otherwise the turn's text is the answer
 * A hard cap on model calls (maxTurns) stops a model that never finishes.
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

    /** Runs one user request to completion. The conversation is kept, so a second run() is a follow-up question. */
    public String run(String prompt) throws Exception {
        messages.add(Message.user(prompt));
        for (int turn = 0; turn < maxTurns; turn++) {
            ModelResponse r = model.next(List.copyOf(messages), specs);
            messages.add(new Message("assistant", r.content()));
            if (r.stopReason() != StopReason.TOOL_USE) return agentloop.Messages.text(r.content());
            List<Block> results = new ArrayList<>();
            for (Block b : r.content()) {
                if (!(b instanceof ToolUse use)) continue;                     // text next to tool calls is just narration
                Tool tool = tools.get(use.name());
                if (tool == null) throw new IllegalStateException("unknown tool " + use.name());   // base: crash
                results.add(new ToolResult(use.id(), tool.call(use.input()), false));           // base: exceptions propagate
            }
            messages.add(new Message("user", results));
        }
        throw new IllegalStateException("no answer after " + maxTurns + " model calls");
    }

    public List<Message> transcript() { return List.copyOf(messages); }
}
