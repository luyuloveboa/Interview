package splittender.base;

import testutil.Check;
import java.util.*;
import static splittender.SplitTenderSuite.thrown;

public final class SplitTenderTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Split tender base");
        Check.eq("base: prompt example", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,cust1,gc1,5000,", "2,ADD_GIFTCARD,cust2,gc2,2000,",
                "3,CHARGE,chg1,cust2,3000,94105", "4,CHARGE,chg2,cust1,3000,94105")),
            List.of("", "", "1000,gc2:2000", "0,gc1:3000"));
        Check.eq("base: no gift card -> all credit", () -> SplitTender.process(List.of(
                "1,CHARGE,c1,cust9,700,10001")), List.of("700"));
        Check.eq("base: card drained across charges", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,1000", "2,CHARGE,a,u,600,10001", "3,CHARGE,b,u,600,10001", "4,CHARGE,c,u,600,10001")),
            List.of("", "0,g:600", "200,g:400", "600"));
        Check.eq("base: exact balance", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,500", "2,CHARGE,a,u,500,10001")), List.of("", "0,g:500"));
        Check.eq("base: zero charge", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,500", "2,CHARGE,a,u,0,10001")), List.of("", "0"));
        Check.eq("base: new card after old one is empty", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g1,100", "2,CHARGE,a,u,100,10001", "3,ADD_GIFTCARD,u,g2,300", "4,CHARGE,b,u,500,10001")),
            List.of("", "0,g1:100", "", "200,g2:300"));
        Check.eq("base: equal timestamps keep input order", () -> SplitTender.process(List.of(
                "5,CHARGE,a,u,100,10001", "5,ADD_GIFTCARD,u,g,100", "5,CHARGE,b,u,100,10001")),
            List.of("100", "", "0,g:100"));
        Check.eq("base: spaces trimmed", () -> SplitTender.process(List.of(
                " 1 , ADD_GIFTCARD , u , g , 50 , ", "2,CHARGE,a,u,80,10001")), List.of("", "30,g:50"));
        Check.eq("base: empty input", () -> SplitTender.process(List.of()), List.of());
        Check.eq("base: second active card rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g1,100", "2,ADD_GIFTCARD,u,g2,100"))), "IllegalArgumentException");
        Check.eq("base: zero-balance card ignored", () -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g1,100", "2,ADD_GIFTCARD,u,g2,0", "3,CHARGE,a,u,150,10001")), List.of("", "", "50,g1:100"));
        Check.eq("base: bad valid_before rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,5,abc"))), "IllegalArgumentException");
        Check.eq("base: duplicate charge id rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,1,10001", "2,CHARGE,a,u,1,10001"))), "IllegalArgumentException");
        Check.eq("base: duplicate card id rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,ADD_GIFTCARD,u,g,0", "2,ADD_GIFTCARD,v,g,5"))), "IllegalArgumentException");
        Check.eq("base: time going back rejected", () -> thrown(() -> SplitTender.process(List.of(
                "2,CHARGE,a,u,1,10001", "1,CHARGE,b,u,1,10001"))), "IllegalArgumentException");
        Check.eq("base: negative amount rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,CHARGE,a,u,-1,10001"))), "IllegalArgumentException");
        Check.eq("base: unknown event rejected", () -> thrown(() -> SplitTender.process(List.of(
                "1,VOID,a"))), "IllegalArgumentException");
    }
}
