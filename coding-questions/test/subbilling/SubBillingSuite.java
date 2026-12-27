package subbilling;

import java.util.*;

/** Runs the base and follow-up tests of Subscription and Usage-Based Billing, plus shared helpers. */
public class SubBillingSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        subbilling.base.BillingCalculatorTest.run();
        subbilling.fu1.BillingCalculatorTest.run();
        subbilling.fu2.BillingCalculatorTest.run();
    }

    public static String[] a(String... rows) { return rows; }

    /** Rows as "u=total" strings, so a test compares plain text. */
    public static String show(String[][] rows) {
        StringJoiner j = new StringJoiner(" ");
        for (String[] r : rows) j.add(r[0] + "=" + r[1]);
        return j.toString();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    /**
     * Random valid input and the answer from a day-by-day simulation (independent of the
     * solution's start/end arithmetic). Each chain: an initial subscription or a pure addition
     * (when allowAdditions), then up to 3 replacements on strictly later days.
     * Returns {subscriptions, changes, expected "u=total" text}.
     */
    public static Object[] randomCase(Random rnd, boolean allowAdditions) {
        List<String> subs = new ArrayList<>(), changes = new ArrayList<>();
        int users = 1 + rnd.nextInt(4), chains = 1 + rnd.nextInt(5), nextId = 0;
        // day -> list of {user, oldId, newId, cost}; simulation state id -> {user, cost}
        Map<Integer, List<String[]>> byDay = new TreeMap<>();
        Map<String, String[]> active = new HashMap<>();
        Set<String> seenUsers = new TreeSet<>();
        for (int c = 0; c < chains; c++) {
            String user = "u" + rnd.nextInt(users);
            seenUsers.add(user);
            String id = "s" + (nextId++);
            int day;
            if (allowAdditions && rnd.nextBoolean()) {
                day = 1 + rnd.nextInt(30);
                String cost = Integer.toString(rnd.nextInt(5000));
                changes.add(user + ",-," + id + "," + cost + "," + day);
                byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(new String[] {user, "-", id, cost});
            } else {
                day = 1;
                String cost = Integer.toString(rnd.nextInt(5000));
                subs.add(user + "," + id + "," + cost);
                active.put(id, new String[] {user, cost});
            }
            int steps = rnd.nextInt(4);
            boolean initial = active.containsKey(id);           // an initial one may be replaced on day 1
            for (int s = 0; s < steps && day < 30; s++) {
                int next = initial ? 1 + rnd.nextInt(30) : day + 1 + rnd.nextInt(30 - day);
                initial = false;
                String nid = "s" + (nextId++), cost = Integer.toString(rnd.nextInt(5000));
                changes.add(user + "," + id + "," + nid + "," + cost + "," + next);
                byDay.computeIfAbsent(next, k -> new ArrayList<>()).add(new String[] {user, id, nid, cost});
                id = nid;
                day = next;
            }
        }
        Collections.shuffle(changes, rnd);
        Map<String, Long> scaled = new TreeMap<>();
        for (String u : seenUsers) scaled.put(u, 0L);
        for (int d = 1; d <= 30; d++) {
            for (String[] ch : byDay.getOrDefault(d, List.of())) {
                if (!ch[1].equals("-")) active.remove(ch[1]);
                active.put(ch[2], new String[] {ch[0], ch[3]});
            }
            for (String[] s : active.values()) scaled.merge(s[0], Long.parseLong(s[1]), Long::sum);
        }
        StringJoiner j = new StringJoiner(" ");
        for (Map.Entry<String, Long> e : scaled.entrySet()) j.add(e.getKey() + "=" + (e.getValue() / 30));
        return new Object[] {subs.toArray(new String[0]), changes.toArray(new String[0]), j.toString()};
    }
}
