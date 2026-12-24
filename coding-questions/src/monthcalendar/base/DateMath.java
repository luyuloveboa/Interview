package monthcalendar.base;

/**
 * Day of week without any date library. Reference: 1900-01-01 was a Monday.
 * Valid years are 1900..9999 (the range the OA states).
 */
public final class DateMath {
    public static final String[] DAY_NAMES =
            {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};
    private static final int[] DAYS = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};

    private DateMath() {}

    /** Divisible by 4 and not by 100, or divisible by 400. */
    public static boolean isLeap(int year) {
        return (year % 4 == 0 && year % 100 != 0) || year % 400 == 0;
    }

    public static int daysInMonth(int year, int month) {
        checkYearMonth(year, month);
        return month == 2 && isLeap(year) ? 29 : DAYS[month - 1];
    }

    /** Days from 1900-01-01 to the given date (0 for 1900-01-01). O(1) in the year, O(12) in the month. */
    public static long daysSince1900(int year, int month, int day) {
        checkDate(year, month, day);
        long days = 365L * (year - 1900) + leapsUpTo(year - 1) - leapsUpTo(1899);
        for (int m = 1; m < month; m++) days += daysInMonth(year, m);
        return days + day - 1;
    }

    /** 0 = Monday ... 6 = Sunday. */
    public static int dayOfWeekIndex(int year, int month, int day) {
        return (int) (daysSince1900(year, month, day) % 7);
    }

    public static String dayOfWeek(int year, int month, int day) {
        return DAY_NAMES[dayOfWeekIndex(year, month, day)];
    }

    /** Number of leap years in [1, y]. */
    private static long leapsUpTo(int y) {
        return y / 4 - y / 100 + y / 400;
    }

    static void checkYearMonth(int year, int month) {
        if (year < 1900 || year > 9999) throw new IllegalArgumentException("year out of range: " + year);
        if (month < 1 || month > 12) throw new IllegalArgumentException("month out of range: " + month);
    }

    static void checkDate(int year, int month, int day) {
        checkYearMonth(year, month);
        if (day < 1 || day > daysInMonth(year, month)) throw new IllegalArgumentException("day out of range: " + day);
    }
}
