package kycverify.base;

import java.util.List;
import testutil.Check;
import static kycverify.KycVerifySuite.csv;

public final class KycVerifierTest {
    public static void main(String[] args) { run(); }

    static List<String> v(String in) { return new KycVerifier().validateBusinesses(in); }

    public static void run() {
        Check.section("KYC verify base");
        Check.eq("base: all fields ok", () -> v(csv("Acme Labs,Acme Labs,ACME LABS,ACME,acme.com,Lab kits")),
                List.of("VERIFIED: Acme Labs | OK"));
        Check.eq("base: empty descriptor", () -> v(csv("Acme Labs,Acme Labs,,ACME,acme.com,Lab kits")),
                List.of("NOT VERIFIED: Acme Labs | MISSING_FIELD"));
        Check.eq("base: whitespace-only field is missing", () -> v(csv("Acme,Acme,ACME LABS,ACME,   ,Kits")),
                List.of("NOT VERIFIED: Acme | MISSING_FIELD"));
        Check.eq("base: fields are trimmed in output", () -> v(csv("  Acme Labs  , Acme , ACME LABS ,A,a.com,k")),
                List.of("VERIFIED: Acme Labs | OK"));
        Check.eq("base: too few columns", () -> v(csv("Acme,Acme,ACME LABS,A,a.com")),
                List.of("NOT VERIFIED: Acme | MISSING_FIELD"));
        Check.eq("base: too many columns", () -> v(csv("Acme,Acme,ACME LABS,A,a.com,k,extra")),
                List.of("NOT VERIFIED: Acme | MISSING_FIELD"));
        Check.eq("base: descriptor length 4 too short", () -> v(csv("Acme,Acme,ABCD,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | INVALID_DESCRIPTOR_LENGTH"));
        Check.eq("base: descriptor length 5 ok", () -> v(csv("Acme,Acme,ABCDE,A,a.com,k")),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("base: descriptor length 31 ok", () -> v(csv("Acme,Acme," + "x".repeat(31) + ",A,a.com,k")),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("base: descriptor length 32 too long", () -> v(csv("Acme,Acme," + "x".repeat(32) + ",A,a.com,k")),
                List.of("NOT VERIFIED: Acme | INVALID_DESCRIPTOR_LENGTH"));
        Check.eq("base: length counts after trim, inner spaces count", () -> v(csv("Acme,Acme,   A B C   ,A,a.com,k")),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("base: missing reported before length", () -> v(csv("Acme,,ABC,A,a.com,k")),
                List.of("NOT VERIFIED: Acme | MISSING_FIELD"));
        Check.eq("base: order kept, several rows", () -> v(csv(
                "B Co,B Co,BEE COMPANY,B,b.com,k", "A Co,A Co,AAA,A,a.com,k", "C Co,C Co,CEE COMPANY,C,c.com,")),
                List.of("VERIFIED: B Co | OK", "NOT VERIFIED: A Co | INVALID_DESCRIPTOR_LENGTH",
                        "NOT VERIFIED: C Co | MISSING_FIELD"));
        Check.eq("base: trailing blank lines ignored", () -> v(csv("Acme,Acme,ACME LABS,A,a.com,k") + "\n\n  \n"),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("base: blank line in the middle is a record", () -> v(csv(
                "Acme,Acme,ACME LABS,A,a.com,k", "", "Beta,Beta,BETA LABS,B,b.com,k")),
                List.of("VERIFIED: Acme | OK", "NOT VERIFIED:  | MISSING_FIELD", "VERIFIED: Beta | OK"));
        Check.eq("base: CRLF line ends", () -> v(csv("Acme,Acme,ACME LABS,A,a.com,k").replace("\n", "\r\n")),
                List.of("VERIFIED: Acme | OK"));
        Check.eq("base: header only", () -> v(kycverify.KycVerifySuite.HEADER), List.of());
        Check.eq("base: empty input", () -> v(""), List.of());
        Check.eq("base: null input", () -> v(null), List.of());
        Check.eq("base: missing name still reported", () -> v(csv(",Acme,ACME LABS,A,a.com,k")),
                List.of("NOT VERIFIED:  | MISSING_FIELD"));
    }
}
