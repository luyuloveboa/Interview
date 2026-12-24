package monthcalendar;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/** Runs the base and follow-up tests of Monthly Calendar Without Date Libraries. Tests may use java.time as the oracle. */
public class MonthCalendarSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        monthcalendar.base.DateMathTest.run();
        monthcalendar.fu1.MonthCalendarTest.run();
        monthcalendar.fu2.CalendarPrinterTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    /** Independent reference built on java.time; firstDay 0 = Monday ... 6 = Sunday. Title not included. */
    public static List<String> referenceWeeks(int year, int month, int firstDay) {
        YearMonth ym = YearMonth.of(year, month);
        int col = Math.floorMod(LocalDate.of(year, month, 1).getDayOfWeek().getValue() - 1 - firstDay, 7);
        List<String> out = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        for (int i = 0; i < col; i++) cells.add("   ");
        for (int d = 1; d <= ym.lengthOfMonth(); d++) {
            cells.add(String.format("%3d", d));
            if (cells.size() == 7) { out.add(String.join(" ", cells).stripTrailing()); cells.clear(); }
        }
        if (!cells.isEmpty()) out.add(String.join(" ", cells).stripTrailing());
        return out;
    }
}
