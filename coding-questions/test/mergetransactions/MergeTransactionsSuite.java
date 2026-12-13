package mergetransactions;

/** Runs the base and follow-up test classes of Merge Duplicate Transactions. */
public class MergeTransactionsSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        mergetransactions.base.TransactionMergerTest.run();
        mergetransactions.fu1.StreamingMergerTest.run();
        mergetransactions.fu2.LateTolerantMergerTest.run();
    }
}
