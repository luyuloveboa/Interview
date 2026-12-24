package kycverify;

/** Runs the base and follow-up test classes of KYC Business Verification. */
public class KycVerifySuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        kycverify.base.KycVerifierTest.run();
        kycverify.fu1.KycVerifierTest.run();
        kycverify.fu2.KycVerifierTest.run();
    }

    public static final String HEADER =
            "business_name,business_profile_name,full_statement_descriptor,short_statement_descriptor,url,product_description";

    public static String csv(String... rows) { return HEADER + "\n" + String.join("\n", rows); }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
