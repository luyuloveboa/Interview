package logattack.fu2;

/** One parsed access log line: epoch seconds, client ip, request path, HTTP status. */
public record Event(long time, String ip, String path, int status) {}
