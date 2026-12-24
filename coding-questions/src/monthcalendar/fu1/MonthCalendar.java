package monthcalendar.fu1;

import monthcalendar.base.DateMath;
import java.util.ArrayList;
import java.util.List;

/**
 * Prints a Sunday-first monthly calendar, no date library.
 * Line 1: "MonthName Year" centered in 27 columns exactly like Python's str.center(27), trailing spaces stripped.
 * Line 2: "Sun Mon Tue Wed Thu Fri Sat". Then one line per week: 3-wide right-aligned cells, one space apart,
 * blanks before day 1, trailing spaces stripped.
 */
public final class MonthCalendar {
    public static final int WIDTH = 27;
    public static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July",
            "August", "September", "October", "November", "December"};
    public static final String HEADER = "Sun Mon Tue Wed Thu Fri Sat";

    private MonthCalendar() {}

    public static List<String> lines(int year, int month) {
        int days = DateMath.daysInMonth(year, month);                 // also validates year and month
        int firstCol = (DateMath.dayOfWeekIndex(year, month, 1) + 1) % 7;   // Monday=0 -> Sunday-first column
        List<String> out = new ArrayList<>();
        out.add(rstrip(center(MONTHS[month - 1] + " " + year, WIDTH)));
        out.add(HEADER);
        StringBuilder week = new StringBuilder();
        int col = 0;
        for (; col < firstCol; col++) cell(week, col, "");
        for (int d = 1; d <= days; d++) {
            cell(week, col, Integer.toString(d));
            if (++col == 7) {
                out.add(rstrip(week.toString()));
                week.setLength(0);
                col = 0;
            }
        }
        if (col > 0) out.add(rstrip(week.toString()));
        return out;
    }

    public static String render(int year, int month) {
        return String.join("\n", lines(year, month));
    }

    private static void cell(StringBuilder week, int col, String text) {
        if (col > 0) week.append(' ');
        week.append(" ".repeat(3 - text.length())).append(text);
    }

    /** CPython's str.center: when the padding is odd, the extra space goes left only if width is odd. */
    static String center(String s, int width) {
        int marg = width - s.length();
        if (marg <= 0) return s;
        int left = marg / 2 + (marg & width & 1);
        return " ".repeat(left) + s + " ".repeat(marg - left);
    }

    static String rstrip(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == ' ') end--;
        return s.substring(0, end);
    }
}
