package splittender.fu1;

import splittender.Brute;
import testutil.Check;
import java.util.*;
import static splittender.SplitTenderSuite.thrown;

public final class SplitTenderTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Split tender FU1 (expiry, several cards)");
        Check.eq("fu1: prompt example", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,gc1,5000,10", "2,ADD_GIFTCARD,u,gc2,4000,5",
                "3,CHARGE,a,u,6000,10001", "11,CHARGE,b,u,1000,10001")),
            List.of("", "", "0,gc1:2000,gc2:4000", "1000"));
        Check.eq("fu1: expiring before non-expiring", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,a,300,", "1,ADD_GIFTCARD,u,b,300,100", "2,CHARGE,x,u,400,10001")),
            List.of("", "", "0,a:100,b:300"));
        Check.eq("fu1: same expiry -> card id order", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,z,300,50", "1,ADD_GIFTCARD,u,m,300,50", "2,CHARGE,x,u,400,10001")),
            List.of("", "", "0,m:300,z:100"));
        Check.eq("fu1: non-expiring by card id", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,q,300", "1,ADD_GIFTCARD,u,p,300", "2,CHARGE,x,u,400,10001")),
            List.of("", "", "0,p:300,q:100"));
        Check.eq("fu1: expires exactly at valid_before", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,300,5", "4,CHARGE,x,u,100,10001", "5,CHARGE,y,u,100,10001")),
            List.of("", "0,g:100", "100"));
        Check.eq("fu1: card added already expired is void", () -> SplitTender.process(List.of(
                "6,ADD_GIFTCARD,u,g,300,5", "6,CHARGE,x,u,100,10001")), List.of("", "100"));
        Check.eq("fu1: other customer's cards untouched", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,300", "2,CHARGE,x,v,100,10001", "3,CHARGE,y,u,100,10001")),
            List.of("", "100", "0,g:100"));
        Check.eq("fu1: output sorted by id, not spend order", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,b,100,5", "1,ADD_GIFTCARD,u,a,100,9", "2,CHARGE,x,u,150,10001")),
            List.of("", "", "0,a:50,b:100"));
        Check.eq("fu1: zero-balance card never listed", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,a,0", "1,ADD_GIFTCARD,u,b,100", "2,CHARGE,x,u,150,10001")),
            List.of("", "", "50,b:100"));
        Check.eq("fu1: card ids compare as strings (gc10 before gc2)", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,gc2,100", "1,ADD_GIFTCARD,u,gc10,100", "2,CHARGE,x,u,150,10001")),
            List.of("", "", "0,gc10:100,gc2:50"));
        Check.eq("fu1: bad valid_before rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,a,1,soon"))), "IllegalArgumentException");
        Check.eq("fu1: random against brute force", SplitTenderTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(41);
        for (int iter = 0; iter < 500; iter++) {
            List<String> ev = Brute.randomEvents(rnd, 1 + rnd.nextInt(30), false);
            List<String> want = Brute.run(ev, List.of()), got = SplitTender.process(ev);
            if (!want.equals(got)) return "mismatch on " + ev + "\nwant " + want + "\ngot  " + got;
        }
        return "ok";
    }
}
