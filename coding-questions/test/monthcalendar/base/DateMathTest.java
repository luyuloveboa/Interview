package monthcalendar.base;

import testutil.Check;
import java.time.LocalDate;
import java.util.Random;
import static monthcalendar.MonthCalendarSuite.thrown;

public final class DateMathTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Month calendar base (day of week)");
        Check.eq("base: reference date is Monday", () -> DateMath.dayOfWeek(1900, 1, 1), "Monday");
        Check.eq("base: next day Tuesday", () -> DateMath.dayOfWeek(1900, 1, 2), "Tuesday");
        Check.eq("base: 1900 is not leap (div by 100)", () -> DateMath.isLeap(1900), false);
        Check.eq("base: 2000 is leap (div by 400)", () -> DateMath.isLeap(2000), true);
        Check.eq("base: 2024 is leap", () -> DateMath.isLeap(2024), true);
        Check.eq("base: 2023 not leap", () -> DateMath.isLeap(2023), false);
        Check.eq("base: Feb 1900 has 28 days", () -> DateMath.daysInMonth(1900, 2), 28);
        Check.eq("base: Feb 2000 has 29 days", () -> DateMath.daysInMonth(2000, 2), 29);
        Check.eq("base: Mar 1 1900 (after non-leap Feb)", () -> DateMath.dayOfWeek(1900, 3, 1), "Thursday");
        Check.eq("base: Feb 29 2000", () -> DateMath.dayOfWeek(2000, 2, 29), "Tuesday");
        Check.eq("base: Christmas 2026", () -> DateMath.dayOfWeek(2026, 12, 25), "Friday");
        Check.eq("base: last valid day", () -> DateMath.dayOfWeek(9999, 12, 31), "Friday");
        Check.eq("base: days since 1900 of Jan 1 1901", () -> DateMath.daysSince1900(1901, 1, 1), 365L);
        Check.eq("base: Feb 29 1900 rejected", () -> thrown(() -> DateMath.dayOfWeek(1900, 2, 29)), "IllegalArgumentException");
        Check.eq("base: year 1899 rejected", () -> thrown(() -> DateMath.dayOfWeek(1899, 12, 31)), "IllegalArgumentException");
        Check.eq("base: year 10000 rejected", () -> thrown(() -> DateMath.dayOfWeek(10000, 1, 1)), "IllegalArgumentException");
        Check.eq("base: month 13 rejected", () -> thrown(() -> DateMath.daysInMonth(2020, 13)), "IllegalArgumentException");
        Check.eq("base: month 0 rejected", () -> thrown(() -> DateMath.daysInMonth(2020, 0)), "IllegalArgumentException");
        Check.eq("base: day 0 rejected", () -> thrown(() -> DateMath.dayOfWeek(2020, 1, 0)), "IllegalArgumentException");
        Check.eq("base: Apr 31 rejected", () -> thrown(() -> DateMath.dayOfWeek(2020, 4, 31)), "IllegalArgumentException");

        Check.eq("base: every day 1900-2100 vs java.time", () -> {
            for (LocalDate d = LocalDate.of(1900, 1, 1); d.getYear() <= 2100; d = d.plusDays(1)) {
                String want = DateMath.DAY_NAMES[d.getDayOfWeek().getValue() - 1];
                String got = DateMath.dayOfWeek(d.getYear(), d.getMonthValue(), d.getDayOfMonth());
                if (!want.equals(got)) return d + ": " + got;
            }
            return "ok";
        }, "ok");
        Check.eq("base: leap years and month lengths 1900-9999 vs java.time", () -> {
            for (int y = 1900; y <= 9999; y++) {
                if (DateMath.isLeap(y) != java.time.Year.isLeap(y)) return "leap " + y;
                for (int m = 1; m <= 12; m++)
                    if (DateMath.daysInMonth(y, m) != java.time.YearMonth.of(y, m).lengthOfMonth()) return y + "-" + m;
            }
            return "ok";
        }, "ok");
        Check.eq("base: 20000 random dates up to 9999 vs java.time", () -> {
            Random rnd = new Random(1222);
            long lo = LocalDate.of(1900, 1, 1).toEpochDay(), hi = LocalDate.of(9999, 12, 31).toEpochDay();
            for (int i = 0; i < 20000; i++) {
                LocalDate d = LocalDate.ofEpochDay(lo + (long) (rnd.nextDouble() * (hi - lo + 1)));
                if (DateMath.daysSince1900(d.getYear(), d.getMonthValue(), d.getDayOfMonth()) != d.toEpochDay() - lo)
                    return d.toString();
            }
            return "ok";
        }, "ok");
    }
}
