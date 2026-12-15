package deploywindow;

/** Runs the base and follow-up test classes of Deployment Window Scheduler. */
public class DeployWindowSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        deploywindow.base.DeploymentWindowsTest.run();
        deploywindow.fu1.DeploymentWindowsTest.run();
        deploywindow.fu2.DeploymentSchedulerTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
