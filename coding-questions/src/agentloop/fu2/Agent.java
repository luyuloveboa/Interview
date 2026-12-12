package agentloop.fu2;

import agentloop.Messages.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * [FU2 NEW] When the model asks for several tools in one turn, run them in parallel, each with a timeout.
 * Results stay in the order of the ToolUse blocks (not finish order), so the transcript is deterministic.
 * A call that runs past the timeout becomes an error result and is cancelled (interrupted).
 * Total time of a turn is about the slowest call (capped by the timeout), not the sum.
 * If the run thread is interrupted, every pending call is cancelled and run() throws instead of asking the model again.
 */
public class Agent implements AutoCloseable {
    private final Model model;
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<ToolSpec> specs = new ArrayList<>();
    private final int maxTurns;
    private final long toolTimeoutMs;                                           // [FU2 NEW]
    private final ExecutorService pool;                                         // [FU2 NEW]
    private final List<Message> messages = new ArrayList<>();

    public Agent(Model model, List<Tool> tools, int maxTurns, int parallelism, long toolTimeoutMs) {   // [FU2 CHANGED]
        this.model = model;
        this.maxTurns = maxTurns;
        this.toolTimeoutMs = toolTimeoutMs;
        this.pool = Executors.newFixedThreadPool(parallelism, r -> {
            Thread t = new Thread(r, "tool");
            t.setDaemon(true);
            return t;
        });
        for (Tool t : tools) {
            if (this.tools.put(t.spec().name(), t) != null) throw new IllegalArgumentException("duplicate tool " + t.spec().name());
            specs.add(t.spec());
        }
    }

    public String run(String prompt) {
        messages.add(Message.user(prompt));
        for (int turn = 0; turn < maxTurns; turn++) {
            ModelResponse r = model.next(List.copyOf(messages), specs);
            messages.add(new Message("assistant", r.content()));
            if (r.stopReason() != StopReason.TOOL_USE) return agentloop.Messages.text(r.content());
            messages.add(new Message("user", executeAll(r.content())));           // [FU2 CHANGED]
            if (Thread.currentThread().isInterrupted())                            // [FU2 NEW] caller wants us to stop
                throw new CancellationException("interrupted");
        }
        throw new IllegalStateException("no answer after " + maxTurns + " model calls");
    }

    /** [FU2 NEW] Submit every call first, then collect in order; each wait is bounded by the time left. */
    List<Block> executeAll(List<Block> content) {
        List<ToolUse> uses = new ArrayList<>();
        List<Future<ToolResult>> futures = new ArrayList<>();
        for (Block b : content) {
            if (!(b instanceof ToolUse use)) continue;
            uses.add(use);
            futures.add(pool.submit(() -> execute(use)));
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(toolTimeoutMs);   // all started together
        List<Block> results = new ArrayList<>();
        try {
            for (int i = 0; i < uses.size(); i++) {
                ToolUse use = uses.get(i);
                Future<ToolResult> f = futures.get(i);
                try {
                    results.add(f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                } catch (TimeoutException e) {
                    f.cancel(true);
                    results.add(new ToolResult(use.id(), "error: timed out after " + toolTimeoutMs + " ms", true));
                } catch (InterruptedException e) {                               // stop waiting; run() then stops too
                    Thread.currentThread().interrupt();
                    for (int j = i; j < uses.size(); j++)                         // still one result per ToolUse
                        results.add(new ToolResult(uses.get(j).id(), "error: interrupted", true));
                    break;
                } catch (ExecutionException e) {                                  // execute() rethrows only JVM errors
                    if (e.getCause() instanceof VirtualMachineError vme) throw vme;
                    results.add(new ToolResult(use.id(), "error: " + describe(e.getCause()), true));
                }
            }
        } finally {
            for (Future<ToolResult> f : futures) f.cancel(true);                  // no-op for finished calls
        }
        return results;
    }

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

    static String describe(Throwable e) {                                      // message, else class name (never "null")
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    public List<Message> transcript() { return List.copyOf(messages); }

    @Override public void close() { pool.shutdownNow(); }
}
