package subbilling.base;

import java.util.Random;
import testutil.Check;
import static subbilling.SubBillingSuite.*;

public final class BillingCalculatorTest {
    public static void main(String[] args) { run(); }

    static String bill(String[] subs, String[] changes) {
        return show(new BillingCalculator().calculateMonthlyCharges(subs, changes));
    }

    public static void run() {
        Check.section("Subscription billing base");
        Check.eq("base: plain sums, sorted by user", () -> bill(
                a("user_2,s3,5000", "user_1,s1,1500", "user_3,s4,2000", "user_1,s2,2000"), a()),
                "user_1=3500 user_2=5000 user_3=2000");
        Check.eq("base: no rows", () -> bill(a(), a()), "");
        Check.eq("base: zero-cost subscription still listed", () -> bill(a("u,s,0"), a()), "u=0");
        Check.eq("base: upgrade on day 11 -> 10 old days + 20 new days", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,6000,11")), "u=5000");
        Check.eq("base: change on day 1 -> old never active", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,6000,1")), "u=6000");
        Check.eq("base: change on day 30 -> new active 1 day", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,6000,30")), "u=3100");
        Check.eq("base: floor once per user, not per subscription", () -> bill(
                a("u,a1,1000", "u,b1,2000"), a("u,a1,a2,2000,11", "u,b1,b2,1200,11")), "u=3133");
        Check.eq("base: fraction floored down", () -> bill(a("u,s1,100"), a("u,s1,s2,0,2")), "u=3");
        Check.eq("base: chained changes", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,6000,11", "u,s2,s3,1500,21")), "u=3500");
        Check.eq("base: chain given out of order", () -> bill(
                a("u,s1,3000"), a("u,s2,s3,1500,21", "u,s1,s2,6000,11")), "u=3500");
        Check.eq("base: same-day chain, either input order", () -> bill(a("u,s1,3000"),
                a("u,s1,s2,6000,5", "u,s2,s3,900,5")) + " / " + bill(a("u,s1,3000"),
                a("u,s2,s3,900,5", "u,s1,s2,6000,5")), "u=1180 / u=1180");
        Check.eq("base: day written with a leading zero", () -> bill(a("u,s1,3000"),
                a("u,s2,s3,900,05", "u,s1,s2,6000,5")), "u=1180");
        Check.eq("base: several users, change only touches one", () -> bill(
                a("a,s1,3000", "b,s2,900"), a("a,s1,s3,0,16")), "a=1500 b=900");
        Check.eq("base: large costs do not overflow", () -> bill(
                a("u,s1,1000000000", "u,s2,1000000000"), a()), "u=2000000000");
        Check.eq("base: whitespace around fields", () -> bill(a(" u , s1 , 300 "), a(" u ,s1, s2 ,600, 11 ")), "u=500");
        Check.eq("base: unknown old id", () -> thrown(() -> bill(a("u,s1,10"), a("u,zz,s2,10,5"))),
                "IllegalArgumentException");
        Check.eq("base: old id replaced twice", () -> thrown(() -> bill(a("u,s1,10"),
                a("u,s1,s2,10,5", "u,s1,s3,10,9"))), "IllegalArgumentException");
        Check.eq("base: duplicate subscription id", () -> thrown(() -> bill(a("u,s1,10", "v,s1,20"), a())),
                "IllegalArgumentException");
        Check.eq("base: new id reuses an existing id", () -> thrown(() -> bill(a("u,s1,10", "u,s2,10"),
                a("u,s1,s2,10,5"))), "IllegalArgumentException");
        Check.eq("base: day 0 rejected", () -> thrown(() -> bill(a("u,s1,10"), a("u,s1,s2,10,0"))),
                "IllegalArgumentException");
        Check.eq("base: day 31 rejected", () -> thrown(() -> bill(a("u,s1,10"), a("u,s1,s2,10,31"))),
                "IllegalArgumentException");
        Check.eq("base: wrong field count", () -> thrown(() -> bill(a("u,s1"), a())), "IllegalArgumentException");
        Check.eq("base: empty field", () -> thrown(() -> bill(a("u,,10"), a())), "IllegalArgumentException");
        Check.eq("base: total past long range", () -> thrown(() -> bill(a("u,s1,9223372036854775807"), a())),
                "ArithmeticException");
        Check.eq("base: negative cost", () -> thrown(() -> bill(a("u,s1,-5"), a())), "IllegalArgumentException");

        Random rnd = new Random(1225);
        boolean ok = true;
        String bad = "";
        for (int t = 0; t < 400 && ok; t++) {
            Object[] c = randomCase(rnd, false);
            String got = bill((String[]) c[0], (String[]) c[1]);
            if (!got.equals(c[2])) { ok = false; bad = got + " vs " + c[2]; }
        }
        Check.eq("base: 400 random cases match a day-by-day simulation" + (bad.isEmpty() ? "" : " " + bad),
                ok, true);
    }
}
