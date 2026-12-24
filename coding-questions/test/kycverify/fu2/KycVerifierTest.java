package kycverify.fu2;

import java.util.List;
import testutil.Check;
import static kycverify.KycVerifySuite.csv;

public final class KycVerifierTest {
    public static void main(String[] args) { run(); }

    static List<String> v(String in) { return new KycVerifier().validateBusinesses(in); }
    static String row(String name, String profile) { return name + "," + profile + ",GOOD DESCRIPTOR,G,g.com,kits"; }

    public static void run() {
        Check.section("KYC verify FU2");
        Check.eq("fu2: earlier rules still apply", () -> v(csv("Acme,Acme,retail,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | GENERIC_DESCRIPTOR"));
        Check.eq("fu2: identical names", () -> v(csv(row("Acme Labs", "Acme Labs"))), List.of("VERIFIED: Acme Labs | OK"));
        Check.eq("fu2: exactly half after dropping LLC passes", () -> v(csv(row("Bright Oak LLC", "Bright Pine"))),
                List.of("VERIFIED: Bright Oak LLC | OK"));
        Check.eq("fu2: nothing shared", () -> v(csv(row("Red Pine Inc", "Blue Sky"))),
                List.of("NOT VERIFIED: Red Pine Inc | NAME_MISMATCH"));
        Check.eq("fu2: below half fails", () -> v(csv(row("Alpha Beta Gamma", "Alpha Delta Epsilon"))),
                List.of("NOT VERIFIED: Alpha Beta Gamma | NAME_MISMATCH"));
        Check.eq("fu2: half of the smaller set", () -> v(csv(row("Alpha Beta Gamma Delta", "Alpha Zeta"))),
                List.of("VERIFIED: Alpha Beta Gamma Delta | OK"));
        Check.eq("fu2: case and punctuation ignored", () -> v(csv(row("North Star Inc.", "north-star"))),
                List.of("VERIFIED: North Star Inc. | OK"));
        Check.eq("fu2: filler words dropped (The, Co, Corp)", () -> v(csv(row("The Widget Co", "Widget Corp"))),
                List.of("VERIFIED: The Widget Co | OK"));
        Check.eq("fu2: only filler words left -> mismatch", () -> v(csv(row("The Company", "The Co"))),
                List.of("NOT VERIFIED: The Company | NAME_MISMATCH"));
        Check.eq("fu2: duplicates counted once", () -> v(csv(row("Go Go Go Fast Cars", "Go Slow Trucks"))),
                List.of("NOT VERIFIED: Go Go Go Fast Cars | NAME_MISMATCH"));
        Check.eq("fu2: digits are tokens", () -> v(csv(row("7 Eleven", "7-Eleven Store"))),
                List.of("VERIFIED: 7 Eleven | OK"));
        Check.eq("fu2: token must match whole, not prefix", () -> v(csv(row("Acme", "AcmeCorp"))),
                List.of("NOT VERIFIED: Acme | NAME_MISMATCH"));
        Check.eq("fu2: earlier failure wins over name mismatch", () -> new KycVerifier(KycVerifier.DEFAULT_GENERIC, List.of("crypto"))
                .validateBusinesses(csv("Red Pine,Blue Sky,GOOD DESCRIPTOR,G,g.com,crypto coins")),
                List.of("NOT VERIFIED: Red Pine | FORBIDDEN_DESCRIPTION"));
        Check.eq("fu2: missing field wins over name mismatch", () -> v(csv("Red Pine,Blue Sky,GOOD DESCRIPTOR,G,,kits")),
                List.of("NOT VERIFIED: Red Pine | MISSING_FIELD"));
        Check.eq("fu2: prompt-style batch", () -> v(csv(
                "Acme Labs LLC,Acme Labs,ACME LABS,ACME,acme.com,Lab kits",
                "Beta LLC,Beta,,B,b.com,k",
                "Gamma Inc,Gamma,online store,G,g.com,k",
                "Delta Foods,Omega Drinks,DELTA FOODS,D,d.com,Snacks")),
                List.of("VERIFIED: Acme Labs LLC | OK", "NOT VERIFIED: Beta LLC | MISSING_FIELD",
                        "NOT VERIFIED: Gamma Inc | GENERIC_DESCRIPTOR", "NOT VERIFIED: Delta Foods | NAME_MISMATCH"));
        Check.eq("fu2: 10k rows", () -> {
            StringBuilder sb = new StringBuilder(kycverify.KycVerifySuite.HEADER);
            for (int i = 0; i < 10_000; i++) sb.append("\nBiz ").append(i).append(" LLC,Biz ").append(i).append(",BIZ DESCRIPTOR,B,b.com,kits");
            List<String> out = v(sb.toString());
            return out.size() + " " + out.get(9_999);
        }, "10000 VERIFIED: Biz 9999 LLC | OK");
    }
}
