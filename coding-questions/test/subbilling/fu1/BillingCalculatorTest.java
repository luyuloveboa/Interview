package subbilling.fu1;

import testutil.Check;
import static subbilling.SubBillingSuite.*;

public final class BillingCalculatorTest {
    public static void main(String[] args) { run(); }

    static String bill(String[] subs, String[] changes, String[] pricing, String[] usage) {
        return show(new BillingCalculator().calculateMonthlyCharges(subs, changes, pricing, usage));
    }

    public static void run() {
        Check.section("Subscription billing FU1 (usage)");
        Check.eq("fu1: no usage behaves like base", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,6000,11"), a(), a()), "u=5000");
        Check.eq("fu1: flat price", () -> bill(a(), a(), a("api,-1,3"), a("u,api,10")), "u=30");
        Check.eq("fu1: usage summed per user and product", () -> bill(a(), a(), a("api,-1,3"),
                a("u,api,10", "u,api,5")), "u=45");
        Check.eq("fu1: user with only usage gets a row", () -> bill(a("a,s1,100"), a(), a("api,-1,1"),
                a("b,api,7")), "a=100 b=7");
        Check.eq("fu1: users do not share tiers", () -> bill(a(), a(), a("api,3,100", "api,-1,50"),
                a("a,api,2", "b,api,2")), "a=200 b=200");
        Check.eq("fu1: tiers are marginal (3 @100, rest @50)", () -> bill(a(), a(),
                a("api,3,100", "api,-1,50"), a("u,api,7")), "u=500");
        Check.eq("fu1: tier rows in any order", () -> bill(a(), a(),
                a("api,-1,10", "api,10,30", "api,5,50"), a("u,api,12")), "u=420");
        Check.eq("fu1: exactly on a bound", () -> bill(a(), a(), a("api,5,50", "api,-1,10"), a("u,api,5")), "u=250");
        Check.eq("fu1: tiers apply to the summed quantity, not per row", () -> bill(a(), a(),
                a("api,3,100", "api,-1,50"), a("u,api,2", "u,api,2")), "u=350");
        Check.eq("fu1: zero quantity", () -> bill(a(), a(), a("api,-1,9"), a("u,api,0")), "u=0");
        Check.eq("fu1: two products", () -> bill(a(), a(), a("api,-1,2", "gb,-1,5"),
                a("u,api,10", "u,gb,3")), "u=35");
        Check.eq("fu1: subscription fraction plus usage, floored once", () -> bill(
                a("u,s1,3000"), a("u,s1,s2,4000,15"), a("api,3,100", "api,-1,50"), a("u,api,7")), "u=4033");
        Check.eq("fu1: huge quantity in unlimited tier", () -> bill(a(), a(), a("api,-1,1000000"),
                a("u,api,1000000")), "u=1000000000000");
        Check.eq("fu1: no unlimited tier", () -> thrown(() -> bill(a(), a(), a("api,5,1"), a("u,api,1"))),
                "IllegalArgumentException");
        Check.eq("fu1: two unlimited tiers", () -> thrown(() -> bill(a(), a(), a("api,-1,1", "api,-1,2"), a())),
                "IllegalArgumentException");
        Check.eq("fu1: repeated finite bound", () -> thrown(() -> bill(a(), a(),
                a("api,5,1", "api,5,2", "api,-1,1"), a())), "IllegalArgumentException");
        Check.eq("fu1: usage of unpriced product", () -> thrown(() -> bill(a(), a(), a("api,-1,1"),
                a("u,gb,1"))), "IllegalArgumentException");
        Check.eq("fu1: bound 0 rejected", () -> thrown(() -> bill(a(), a(), a("api,0,1", "api,-1,1"), a())),
                "IllegalArgumentException");
    }
}
