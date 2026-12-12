package csvclassify.base;

import java.util.*;

/**
 * RFC 4180-style CSV reader and CSV -> JSON objects.
 *
 * - Fields are separated by ','; records end at "\n" or "\r\n". A final line break does not add a record.
 * - A field that starts with '"' is quoted: it may hold commas, line breaks and "" (one quote); after the
 *   closing quote only ',' or a line break may follow.
 * - A '"' inside an unquoted field, or a quote that is never closed, is an error naming the line.
 * - Blank lines are skipped; a UTF-8 byte-order mark at the start is ignored.
 * - Values stay strings (no number guessing), so the JSON is lossless.
 */
public final class Csv {
    public static class CsvException extends RuntimeException {
        public final int line;
        public CsvException(int line, String message) { super("line " + line + ": " + message); this.line = line; }
    }

    /** One record and the line it starts on (1-based), for error messages. */
    public record Record(int line, List<String> fields) {}

    private Csv() {}

    public static List<Record> parse(String text) {
        List<Record> out = new ArrayList<>();
        int i = text.startsWith("﻿") ? 1 : 0, n = text.length(), line = 1;
        while (i < n) {
            int recordLine = line;
            List<String> fields = new ArrayList<>();
            boolean anyQuoted = false;
            while (true) {                                         // one field per pass
                StringBuilder sb = new StringBuilder();
                if (i < n && text.charAt(i) == '"') {
                    anyQuoted = true;
                    int quoteLine = line;
                    i++;
                    while (true) {
                        if (i >= n) throw new CsvException(quoteLine, "unterminated quoted field");
                        char c = text.charAt(i++);
                        if (c == '"') {
                            if (i < n && text.charAt(i) == '"') { sb.append('"'); i++; }
                            else break;
                        } else {
                            if (c == '\n') line++;
                            sb.append(c);
                        }
                    }
                    if (i < n && text.charAt(i) != ',' && !atLineBreak(text, i))
                        throw new CsvException(line, "unexpected '" + text.charAt(i) + "' after closing quote");
                } else {
                    while (i < n && text.charAt(i) != ',' && !atLineBreak(text, i)) {
                        char c = text.charAt(i++);
                        if (c == '"') throw new CsvException(line, "'\"' inside an unquoted field");
                        sb.append(c);
                    }
                }
                fields.add(sb.toString());
                if (i < n && text.charAt(i) == ',') { i++; continue; }
                break;                                             // line break or end of input
            }
            if (i < n) { i += text.charAt(i) == '\r' ? 2 : 1; line++; }
            boolean blank = fields.size() == 1 && fields.get(0).isEmpty() && !anyQuoted;
            if (!blank) out.add(new Record(recordLine, fields));
        }
        return out;
    }

    private static boolean atLineBreak(String s, int i) {
        char c = s.charAt(i);
        return c == '\n' || (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n');
    }

    /** The first record is the header; every other record becomes an object keyed by it, in column order. */
    public static List<Map<String, String>> toObjects(String text) {
        List<Record> records = parse(text);
        if (records.isEmpty()) return new ArrayList<>();
        Record header = records.get(0);
        Set<String> seen = new HashSet<>();
        for (String h : header.fields()) {
            if (h.isEmpty()) throw new CsvException(header.line(), "empty column name");
            if (!seen.add(h)) throw new CsvException(header.line(), "duplicate column '" + h + "'");
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (Record r : records.subList(1, records.size())) {
            if (r.fields().size() != header.fields().size())
                throw new CsvException(r.line(), "expected " + header.fields().size() + " fields, got " + r.fields().size());
            Map<String, String> row = new LinkedHashMap<>();
            for (int k = 0; k < r.fields().size(); k++) row.put(header.fields().get(k), r.fields().get(k));
            rows.add(row);
        }
        return rows;
    }

    /** CSV text -> a JSON array of objects. */
    public static String toJson(String text) { return Json.write(toObjects(text)); }
}
