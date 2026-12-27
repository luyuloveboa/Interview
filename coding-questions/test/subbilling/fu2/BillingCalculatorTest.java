package subbilling.fu2;

import java.util.Random;
import testutil.Check;
import static subbilling.SubBillingSuite.*;

public final class BillingCalculatorTest {
    public static void main(String[] args) { run(); }

    static String bill(String[] subs, String[] changes, String[] pricing, String[] usage) {
        return show(new BillingCalculator().calculateMonthlyCharges(subs, changes, pricing, usage));
    }

    public static void run() {
        Check.section("Subscription billing FU2 (combined invoice)");
        Check.eq("fu2: everything from FU1 still holds", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,4000,15"), a("api,3,100", "api,-1,50"), a("u,api,7")), "u=4033");
        Check.eq("fu2: pure addition from day 16", () -> bill(a("u,s1,3000"), a("u,-,s2,600,16"), a(), a()),
                "u=3300");
        Check.eq("fu2: pure addition for a user with no subscription", () -> bill(a(), a("v,-,s1,3000,1"), a(), a()),
                "v=3000");
        Check.eq("fu2: added subscription can be replaced later", () -> bill(a(),
                a("u,-,s1,3000,6", "u,s1,s2,0,16"), a(), a()), "u=1000");
        Check.eq("fu2: independent chains may change on the same day", () -> bill(
                a("u,a1,1000", "u,b1,2000"), a("u,a1,a2,2000,11", "u,b1,b2,1200,11"), a(), a()), "u=3133");
        Check.eq("fu2: user whose subscription costs 0 is listed", () -> bill(a("z,s1,0", "a,s2,30"), a(), a(), a()),
                "a=30 z=0");
        Check.eq("fu2: user replaced down to 0 on day 1 is listed", () -> bill(a("z,s1,500"), a("z,s1,s2,0,1"), a(), a()),
                "z=0");
        Check.eq("fu2: same-day change along one chain rejected", () -> thrown(() -> bill(a("u,s1,10"),
                a("u,s1,s2,10,5", "u,s2,s3,10,5"), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: same-day replace of a pure addition rejected", () -> thrown(() -> bill(a(),
                a("u,-,s1,10,5", "u,s1,s2,10,5"), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: retired id may not come back", () -> thrown(() -> bill(a("u,s1,10"),
                a("u,s1,s2,10,5", "u,s2,s1,10,9"), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: change by a different user rejected", () -> thrown(() -> bill(a("u,s1,10"),
                a("v,s1,s2,10,5"), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: '-' as new id rejected", () -> thrown(() -> bill(a("u,s1,10"),
                a("u,s1,-,10,5"), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: same-day chain rejected in either input order", () -> thrown(() -> bill(a("u,s1,10"),
                a("u,s2,s3,10,5", "u,s1,s2,10,5"), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: '-' as an initial subscription id rejected", () -> thrown(() -> bill(a("u,-,3000"),
                a(), a(), a())), "IllegalArgumentException");
        Check.eq("fu2: change on day 1 of an initial subscription allowed", () -> bill(a("u,s1,10"),
                a("u,s1,s2,300,1"), a(), a()), "u=300");

        Random rnd = new Random(2512);
        boolean ok = true;
        String bad = "";
        for (int t = 0; t < 400 && ok; t++) {
            Object[] c = randomCase(rnd, true);
            String got = bill((String[]) c[0], (String[]) c[1], a(), a());
            if (!got.equals(c[2])) { ok = false; bad = got + " vs " + c[2]; }
        }
        Check.eq("fu2: 400 random cases with additions match a day-by-day simulation" + (bad.isEmpty() ? "" : " " + bad),
                ok, true);
    }
}
