package kycverify.fu1;

import java.util.List;
import testutil.Check;
import static kycverify.KycVerifySuite.csv;
import static kycverify.KycVerifySuite.thrown;

public final class KycVerifierTest {
    public static void main(String[] args) { run(); }

    static List<String> v(String in) { return new KycVerifier().validateBusinesses(in); }
    static List<String> vp(String in, String... phrases) {
        return new KycVerifier(KycVerifier.DEFAULT_GENERIC, List.of(phrases)).validateBusinesses(in);
    }

    public static void run() {
        Check.section("KYC verify FU1");
        Check.eq("fu1: base rules still apply", () -> v(csv("Acme,Acme,ABCD,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | INVALID_DESCRIPTOR_LENGTH"));
        Check.eq("fu1: generic descriptor exact", () -> v(csv("Acme,Acme,retail,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | GENERIC_DESCRIPTOR"));
        Check.eq("fu1: generic ignores case", () -> v(csv("Acme,Acme,Online Store,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | GENERIC_DESCRIPTOR"));
        Check.eq("fu1: generic ignores repeated spaces", () -> v(csv("Acme,Acme,GENERAL   MERCHANDISE,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | GENERIC_DESCRIPTOR"));
        Check.eq("fu1: longer text with generic word is allowed", () -> v(csv("Acme,Acme,ACME RETAIL,A,a.com,k")),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("fu1: 'shop' is under 5 chars so length fails first", () -> v(csv("Acme,Acme,shop,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | INVALID_DESCRIPTOR_LENGTH"));
        Check.eq("fu1: forbidden word", () -> vp(csv("Acme,Acme,ACME LABS,A,a.com,Fast loan offers"), "loan"),
                List.of("NOT VERIFIED: Acme | FORBIDDEN_DESCRIPTION"));
        Check.eq("fu1: forbidden word ignores case and punctuation", () -> vp(csv("Acme,Acme,ACME LABS,A,a.com,Get a LOAN!"), "loan"),
                List.of("NOT VERIFIED: Acme | FORBIDDEN_DESCRIPTION"));
        Check.eq("fu1: no hit inside another word", () -> vp(csv("Acme,Acme,ACME LABS,A,a.com,Sloane studio loans"), "loan"),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("fu1: phrase must be contiguous", () -> vp(csv("Acme,Acme,ACME LABS,A,a.com,cash for an advance"), "cash advance"),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("fu1: phrase across extra spaces", () -> vp(csv("Acme,Acme,ACME LABS,A,a.com,quick  Cash   Advance"), "cash advance"),
                List.of("NOT VERIFIED: Acme | FORBIDDEN_DESCRIPTION"));
        Check.eq("fu1: phrase at the end", () -> vp(csv("Acme,Acme,ACME LABS,A,a.com,we offer cash advance"), "cash advance"),
                List.of("NOT VERIFIED: Acme | FORBIDDEN_DESCRIPTION"));
        Check.eq("fu1: generic checked before forbidden", () -> vp(csv("Acme,Acme,ecommerce,A,a.com,loan"), "loan"),
                List.of("NOT VERIFIED: Acme | GENERIC_DESCRIPTOR"));
        Check.eq("fu1: custom generic list", () -> new KycVerifier(List.of("Services"), List.of())
                .validateBusinesses(csv("Acme,Acme,services,A,a.com,k", "Beta,Beta,retail,B,b.com,k")),
                List.of("NOT VERIFIED: Acme | GENERIC_DESCRIPTOR", "VERIFIED: Beta | OK"));
        Check.eq("fu1: empty phrase rejected", () -> thrown(() -> new KycVerifier(List.of(), List.of(" ! "))),
                "IllegalArgumentException");
        Check.eq("fu1: mixed rows", () -> vp(csv(
                "Acme,Acme,ACME LABS,A,a.com,Lab kits", "Beta,Beta,,B,b.com,k", "Gamma,Gamma,shop now,G,g.com,crypto",
                "Delta,Delta,retail,D,d.com,k"), "crypto"),
                List.of("VERIFIED: Acme | OK", "NOT VERIFIED: Beta | MISSING_FIELD",
                        "NOT VERIFIED: Gamma | FORBIDDEN_DESCRIPTION", "NOT VERIFIED: Delta | GENERIC_DESCRIPTOR"));
    }
}
