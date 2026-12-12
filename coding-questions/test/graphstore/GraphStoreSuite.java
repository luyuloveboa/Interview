package graphstore;

import testutil.Check;

/** Runs the base and follow-up test classes of Graph Store. */
public class GraphStoreSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.timeoutMs = 30_000;                                  // the concurrency tests can take a few seconds
        graphstore.base.GraphStoreTest.run();
        graphstore.fu1.GraphStoreTest.run();
        graphstore.fu2.GraphStoreTest.run();
    }
}
