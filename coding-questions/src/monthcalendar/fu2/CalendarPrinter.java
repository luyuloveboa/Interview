package monthcalendar.fu2;

import monthcalendar.base.DateMath;
import java.util.ArrayList;
import java.util.List;

/**
 * Common follow-ups (not in the original post): read the OA's input line "year month",
 * and let the week start on any day (Sunday-first by default, Monday-first as the usual variant).
 * Cell layout is the same as fu1; the title is centered over the 27-column grid.
 */
public final class CalendarPrinter {
    private static final String[] SHORT = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    private static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July",
            "August", "September", "October", "November", "December"};

    private CalendarPrinter() {}

    /** Parses "year month" (any whitespace around or between), prints Sunday-first. */
    public static String fromInputLine(String line) {
        if (line == null) throw new IllegalArgumentException("no input");
        String[] parts = line.trim().split("\\s+");
        if (parts.length != 2) throw new IllegalArgumentException("expected: year month");
        int year, month;
        try {
            year = Integer.parseInt(parts[0]);
            month = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + line.trim());
        }
        return String.join("\n", lines(year, month, 6));
    }

    /** firstDay: 0 = Monday ... 6 = Sunday. */
    public static List<String> lines(int year, int month, int firstDay) {
        if (firstDay < 0 || firstDay > 6) throw new IllegalArgumentException("firstDay must be 0..6");
        int days = DateMath.daysInMonth(year, month);
        int firstCol = Math.floorMod(DateMath.dayOfWeekIndex(year, month, 1) - firstDay, 7);
        List<String> out = new ArrayList<>();
        out.add(rstrip(center(MONTHS[month - 1] + " " + year, 27)));
        StringBuilder header = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if (i > 0) header.append(' ');
            header.append(SHORT[(firstDay + i) % 7]);
        }
        out.add(header.toString());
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

    private static void cell(StringBuilder week, int col, String text) {
        if (col > 0) week.append(' ');
        week.append(" ".repeat(3 - text.length())).append(text);
    }

    private static String center(String s, int width) {
        int marg = width - s.length();
        if (marg <= 0) return s;
        int left = marg / 2 + (marg & width & 1);
        return " ".repeat(left) + s + " ".repeat(marg - left);
    }

    private static String rstrip(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == ' ') end--;
        return s.substring(0, end);
    }
}
