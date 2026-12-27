package taskprint;

/** Runs the base and follow-up test classes of the Rippling task manager. */
public class TaskPrintSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        taskprint.base.TaskManagerTest.run();
        taskprint.fu1.TaskManagerTest.run();
        taskprint.fu2.TaskManagerTest.run();
    }

    /** Returns the exception's message, or "no exception". */
    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (IllegalArgumentException e) { return "IAE: " + e.getMessage(); }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
