package logattack.base;

/** One access log line: epoch seconds, client ip, request path, HTTP status. */
public record Event(long time, String ip, String path, int status) {

    /** Parses "<epochSeconds> <ip> <path> <status>"; the base version assumes well-formed input. */
    public static Event parse(String line) {
        String[] f = line.trim().split(" ");
        if (f.length != 4) throw new IllegalArgumentException("expected 4 fields: " + line);
        return new Event(Long.parseLong(f[0]), f[1], f[2], Integer.parseInt(f[3]));
    }
}
