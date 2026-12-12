package logattack.fu1;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * [FU1 NEW] Tolerant parser: never throws on a bad line, counts it by reason instead.
 *
 * Accepted:  "<time> <ip> [METHOD] <path> <status>", fields separated by any run of whitespace,
 * where time is epoch seconds or an ISO-8601 instant (2026-01-01T00:00:05Z), ip is IPv4 or anything
 * with ':' (IPv6), METHOD is optional upper-case letters, path starts with '/', status is 100..599.
 * Blank lines and lines starting with '#' are skipped without counting as malformed.
 */
public class LogParser {
    private final Map<String, Integer> rejected = new TreeMap<>();

    /** The event, or empty when the line is blank, a comment or malformed. */
    public Optional<Event> parse(String line) {
        if (line == null) return reject("null");
        String s = line.strip();
        if (s.isEmpty() || s.startsWith("#")) return Optional.empty();
        String[] f = s.split("\\s+");
        if (f.length == 5 && f[2].matches("[A-Z]+")) f = new String[]{f[0], f[1], f[3], f[4]};   // drop the method
        if (f.length != 4) return reject("field count");
        Long time = parseTime(f[0]);
        if (time == null) return reject("timestamp");
        if (!validIp(f[1])) return reject("ip");
        if (!f[2].startsWith("/")) return reject("path");
        int status;
        try {
            status = Integer.parseInt(f[3]);
        } catch (NumberFormatException e) {
            return reject("status");
        }
        if (status < 100 || status > 599) return reject("status");
        return Optional.of(new Event(time, f[1], f[2], status));
    }

    /** Malformed line counts by reason. */
    public Map<String, Integer> rejected() { return Collections.unmodifiableMap(rejected); }

    public int malformed() {
        int n = 0;
        for (int c : rejected.values()) n += c;
        return n;
    }

    private Optional<Event> reject(String reason) {
        rejected.merge(reason, 1, Integer::sum);
        return Optional.empty();
    }

    static Long parseTime(String s) {
        if (s.matches("\\d{1,15}")) return Long.parseLong(s);
        try {
            return Instant.parse(s).getEpochSecond();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static boolean validIp(String s) {
        if (s.contains(":")) return s.matches("[0-9a-fA-F:]+");     // loose IPv6 check
        String[] p = s.split("\\.", -1);
        if (p.length != 4) return false;
        for (String x : p) {
            if (!x.matches("\\d{1,3}") || Integer.parseInt(x) > 255) return false;
        }
        return true;
    }
}
