package monthcalendar.fu2;

import monthcalendar.MonthCalendarSuite;
import monthcalendar.fu1.MonthCalendar;
import testutil.Check;
import java.util.List;
import static monthcalendar.MonthCalendarSuite.thrown;

public final class CalendarPrinterTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Month calendar FU2 (input line, first day of week)");
        Check.eq("fu2: input line matches fu1", () -> CalendarPrinter.fromInputLine("2023 2"), MonthCalendar.render(2023, 2));
        Check.eq("fu2: extra whitespace allowed", () -> CalendarPrinter.fromInputLine("  2026\t 12 \n"), MonthCalendar.render(2026, 12));
        Check.eq("fu2: Monday-first December 2026", () -> String.join("\n", CalendarPrinter.lines(2026, 12, 0)),
                "       December 2026\nMon Tue Wed Thu Fri Sat Sun\n      1   2   3   4   5   6\n  7   8   9  10  11  12  13\n"
                + " 14  15  16  17  18  19  20\n 21  22  23  24  25  26  27\n 28  29  30  31");
        Check.eq("fu2: Monday-first month starting Sunday puts 1 in last column",
                () -> CalendarPrinter.lines(2015, 2, 0).get(2), "                          1");
        Check.eq("fu2: Sunday-first equals fu1 for all months 1900-2100", () -> {
            for (int y = 1900; y <= 2100; y++) for (int m = 1; m <= 12; m++)
                if (!CalendarPrinter.lines(y, m, 6).equals(MonthCalendar.lines(y, m))) return y + "-" + m;
            return "ok";
        }, "ok");
        Check.eq("fu2: every first day, months 1900-2400 vs java.time", () -> {
            for (int f = 0; f < 7; f++) for (int y = 1900; y <= 2400; y++) for (int m = 1; m <= 12; m++) {
                List<String> got = CalendarPrinter.lines(y, m, f);
                if (!got.subList(2, got.size()).equals(MonthCalendarSuite.referenceWeeks(y, m, f))) return f + ":" + y + "-" + m;
            }
            return "ok";
        }, "ok");
        Check.eq("fu2: header for Wednesday-first", () -> CalendarPrinter.lines(2020, 1, 2).get(1), "Wed Thu Fri Sat Sun Mon Tue");
        Check.eq("fu2: one number rejected", () -> thrown(() -> CalendarPrinter.fromInputLine("2023")), "IllegalArgumentException");
        Check.eq("fu2: three numbers rejected", () -> thrown(() -> CalendarPrinter.fromInputLine("2023 2 1")), "IllegalArgumentException");
        Check.eq("fu2: not a number rejected", () -> thrown(() -> CalendarPrinter.fromInputLine("2023 Feb")), "IllegalArgumentException");
        Check.eq("fu2: empty line rejected", () -> thrown(() -> CalendarPrinter.fromInputLine("   ")), "IllegalArgumentException");
        Check.eq("fu2: null rejected", () -> thrown(() -> CalendarPrinter.fromInputLine(null)), "IllegalArgumentException");
        Check.eq("fu2: year out of range rejected", () -> thrown(() -> CalendarPrinter.fromInputLine("10000 1")), "IllegalArgumentException");
        Check.eq("fu2: bad first day rejected", () -> thrown(() -> CalendarPrinter.lines(2020, 1, 7)), "IllegalArgumentException");
    }
}
