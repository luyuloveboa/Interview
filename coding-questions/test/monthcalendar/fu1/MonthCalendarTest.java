package monthcalendar.fu1;

import monthcalendar.MonthCalendarSuite;
import testutil.Check;
import java.util.List;
import static monthcalendar.MonthCalendarSuite.thrown;

public final class MonthCalendarTest {
    public static void main(String[] args) { run(); }

    // Expected outputs below were produced by a Python reference (str.center(27).rstrip(), "%3d" cells).
    public static void run() {
        Check.section("Month calendar FU1 (print month)");
        Check.eq("fu1: February 2023 (prompt example)", () -> MonthCalendar.render(2023, 2),
                "       February 2023\nSun Mon Tue Wed Thu Fri Sat\n              1   2   3   4\n  5   6   7   8   9  10  11\n"
                + " 12  13  14  15  16  17  18\n 19  20  21  22  23  24  25\n 26  27  28");
        Check.eq("fu1: May 2023, odd padding goes left", () -> MonthCalendar.render(2023, 5),
                "          May 2023\nSun Mon Tue Wed Thu Fri Sat\n      1   2   3   4   5   6\n  7   8   9  10  11  12  13\n"
                + " 14  15  16  17  18  19  20\n 21  22  23  24  25  26  27\n 28  29  30  31");
        Check.eq("fu1: January 1900 starts Monday", () -> MonthCalendar.render(1900, 1),
                "        January 1900\nSun Mon Tue Wed Thu Fri Sat\n      1   2   3   4   5   6\n  7   8   9  10  11  12  13\n"
                + " 14  15  16  17  18  19  20\n 21  22  23  24  25  26  27\n 28  29  30  31");
        Check.eq("fu1: February 1900 not leap", () -> MonthCalendar.render(1900, 2),
                "       February 1900\nSun Mon Tue Wed Thu Fri Sat\n                  1   2   3\n  4   5   6   7   8   9  10\n"
                + " 11  12  13  14  15  16  17\n 18  19  20  21  22  23  24\n 25  26  27  28");
        Check.eq("fu1: February 2000 leap", () -> MonthCalendar.render(2000, 2),
                "       February 2000\nSun Mon Tue Wed Thu Fri Sat\n          1   2   3   4   5\n  6   7   8   9  10  11  12\n"
                + " 13  14  15  16  17  18  19\n 20  21  22  23  24  25  26\n 27  28  29");
        Check.eq("fu1: December 9999 (last month)", () -> MonthCalendar.render(9999, 12),
                "       December 9999\nSun Mon Tue Wed Thu Fri Sat\n              1   2   3   4\n  5   6   7   8   9  10  11\n"
                + " 12  13  14  15  16  17  18\n 19  20  21  22  23  24  25\n 26  27  28  29  30  31");
        Check.eq("fu1: February 2015 fits in exactly 4 weeks", () -> MonthCalendar.render(2015, 2),
                "       February 2015\nSun Mon Tue Wed Thu Fri Sat\n  1   2   3   4   5   6   7\n  8   9  10  11  12  13  14\n"
                + " 15  16  17  18  19  20  21\n 22  23  24  25  26  27  28");
        Check.eq("fu1: no line has trailing spaces", () -> {
            for (int y = 1900; y <= 2100; y++) for (int m = 1; m <= 12; m++)
                for (String l : MonthCalendar.lines(y, m)) if (l.endsWith(" ")) return y + "-" + m;
            return "ok";
        }, "ok");
        Check.eq("fu1: every month 1900-9999 week lines vs java.time", () -> {
            for (int y = 1900; y <= 9999; y++) for (int m = 1; m <= 12; m++) {
                List<String> got = MonthCalendar.lines(y, m);
                if (!got.subList(2, got.size()).equals(MonthCalendarSuite.referenceWeeks(y, m, 6))) return y + "-" + m;
            }
            return "ok";
        }, "ok");
        Check.eq("fu1: center like Python, even padding", () -> MonthCalendar.center("ab", 6), "  ab  ");
        Check.eq("fu1: center like Python, odd width odd padding", () -> MonthCalendar.center("ab", 5), "  ab ");
        Check.eq("fu1: center like Python, even width odd padding", () -> MonthCalendar.center("abc", 6), " abc  ");
        Check.eq("fu1: month 13 rejected", () -> thrown(() -> MonthCalendar.render(2020, 13)), "IllegalArgumentException");
        Check.eq("fu1: year 1899 rejected", () -> thrown(() -> MonthCalendar.render(1899, 1)), "IllegalArgumentException");
    }
}
