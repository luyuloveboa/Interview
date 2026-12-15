package splittender.fu2;

import splittender.Brute;
import testutil.Check;
import java.util.*;
import static splittender.SplitTenderSuite.thrown;

public final class SplitTenderTest {
    public static void main(String[] args) { run(); }

    static final List<String> RATES = List.of("94000-94999:0.05", "10000-10099:0.1");

    public static void run() {
        Check.section("Split tender FU2 (surcharge, refunds)");
        Check.eq("fu2: prompt surcharge example", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,gc1,5000", "2,CHARGE,chg1,u,15000,94105"), RATES),
            List.of("", "10500,gc1:5000"));
        Check.eq("fu2: prompt refund example", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,gc1,5000", "2,CHARGE,chg1,u,15000,94105", "3,REFUND,chg1,12000",
                "4,CHARGE,chg2,u,2000,00001"), RATES),
            List.of("", "10500,gc1:5000", "10500,1500", "500,REFUND_chg1:1500"));
        Check.eq("fu2: unmatched zip pays no surcharge", () -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,99999"), RATES), List.of("1000"));
        Check.eq("fu2: range ends inclusive", () -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,94000", "1,CHARGE,b,u,1000,94999", "1,CHARGE,c,u,1000,95000"), RATES),
            List.of("1050", "1050", "1000"));
        Check.eq("fu2: surcharge only on credit part", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,1000", "2,CHARGE,a,u,1000,10050"), RATES), List.of("", "0,g:1000"));
        Check.eq("fu2: small refund all to credit", () -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,10050", "2,REFUND,a,300"), RATES), List.of("1100", "300,0"));
        Check.eq("fu2: full refund of a gift-card-only charge", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,1000,5", "2,CHARGE,a,u,800,10050", "9,REFUND,a,800", "10,CHARGE,b,u,900,99999"), RATES),
            List.of("", "0,g:800", "0,800", "100,REFUND_a:800"));
        Check.eq("fu2: refund card goes to the charge's customer", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,1000", "2,CHARGE,a,u,1000,99999", "3,REFUND,a,1000", "4,CHARGE,b,v,500,99999"), List.of()),
            List.of("", "0,g:1000", "0,1000", "500"));
        Check.eq("fu2: zero refund", () -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,99999", "2,REFUND,a,0"), List.of()), List.of("1000", "0,0"));
        Check.eq("fu2: refund over total rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,94100", "2,REFUND,a,1051"), RATES)), "IllegalArgumentException");
        Check.eq("fu2: refund with surcharge accepted up to total", () -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,94100", "2,REFUND,a,1050"), RATES), List.of("1050", "1050,0"));
        Check.eq("fu2: second refund rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1000,94100", "2,REFUND,a,1", "3,REFUND,a,1"), RATES)), "IllegalArgumentException");
        Check.eq("fu2: unknown charge rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,REFUND,a,1"), RATES)), "IllegalArgumentException");
        Check.eq("fu2: zero gift-card part creates no card (no id clash)", () -> thrown(() -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,REFUND_a,0", "2,CHARGE,a,u,0,94100", "3,REFUND,a,0", "4,CHARGE,b,u,10,99999"), RATES)), "no exception");
        Check.eq("fu2: refund card id collision with positive amount rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,100", "1,ADD_GIFTCARD,u,REFUND_a,0", "2,CHARGE,a,u,100,94100", "3,REFUND,a,100"), RATES)), "IllegalArgumentException");
        Check.eq("fu2: refund card spent after expiring cards, by id among non-expiring", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,100", "2,CHARGE,a,u,100,99999", "3,REFUND,a,100",
                "4,ADD_GIFTCARD,u,e,100,50", "4,ADD_GIFTCARD,u,z,100", "5,CHARGE,b,u,250,99999"), List.of()),
            List.of("", "0,g:100", "0,100", "", "", "0,REFUND_a:100,e:100,z:50"));
        Check.eq("fu2: duplicate charge id rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,100,99999", "2,CHARGE,a,u,100,99999"), List.of())), "IllegalArgumentException");
        Check.eq("fu2: fractional surcharge rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1,94100"), RATES)), "IllegalArgumentException");
        Check.eq("fu2: overlapping ranges rejected", () -> thrown(() -> SplitTender.process(List.of(),
                List.of("10000-20000:0.1", "15000-25000:0.1"))), "IllegalArgumentException");
        Check.eq("fu2: bad zip rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1,9410"), RATES)), "IllegalArgumentException");
        Check.eq("fu2: random against brute force", SplitTenderTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(7);
        List<String> rates = List.of("00000-04999:0.05", "05000-09999:0.25", "20000-24999:0.1");
        for (int iter = 0; iter < 500; iter++) {
            List<String> ev = Brute.randomEvents(rnd, 1 + rnd.nextInt(30), true);
            // fill refund amounts: anything from 0 to the charge's total, using the brute force to know totals
            List<String> filled = new ArrayList<>();
            for (String e : ev) {
                if (e.endsWith(",#")) {
                    List<String> so = Brute.run(filled, rates);
                    String id = e.split(",")[2];
                    long credit = 0, gift = 0;
                    for (int i = 0; i < filled.size(); i++) {
                        String[] f = filled.get(i).split(",", -1);
                        if (f[1].equals("CHARGE") && f[2].equals(id)) {
                            String[] parts = so.get(i).split(",");
                            credit = Long.parseLong(parts[0]);
                            for (int p = 1; p < parts.length; p++) gift += Long.parseLong(parts[p].split(":")[1]);
                        }
                    }
                    // gift-card balances stay whole hundreds, so later surcharges stay whole cents
                    long amount = rnd.nextBoolean() || gift == 0 ? (long) (rnd.nextDouble() * (credit + 1))
                                                                  : credit + 100L * rnd.nextInt((int) (gift / 100) + 1);
                    e = e.substring(0, e.length() - 1) + amount;
                }
                filled.add(e);
            }
            List<String> want = Brute.run(filled, rates), got = SplitTender.process(filled, rates);
            if (!want.equals(got)) return "mismatch on " + filled + "\nwant " + want + "\ngot  " + got;
        }
        return "ok";
    }
}
