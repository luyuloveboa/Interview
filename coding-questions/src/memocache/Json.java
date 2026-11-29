package memocache;

import java.util.*;

/**
 * Minimal JSON for String / Number / Boolean / null / List / Map.
 * stringify() sorts map keys at every level, so equal values always give the same text:
 * that is what makes it usable as a cache key. parse() throws IllegalArgumentException on
 * anything that isn't one complete JSON value (e.g. a truncated line).
 *
 * In an interview with a JSON library available (Jackson / Gson), use it instead: e.g. Jackson's
 * ObjectMapper with SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS gives the same canonical form.
 */
public final class Json {
    private Json() {}

    public static String stringify(Object v) {
        StringBuilder sb = new StringBuilder();
        write(v, sb);
        return sb.toString();
    }

    private static void write(Object v, StringBuilder sb) {
        if (v == null || v instanceof Boolean || v instanceof Number) {
            sb.append(v);
        } else if (v instanceof String) {
            quote((String) v, sb);
        } else if (v instanceof Map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) sorted.put(String.valueOf(e.getKey()), e.getValue());
            sb.append('{');
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (sb.charAt(sb.length() - 1) != '{') sb.append(',');
                quote(e.getKey(), sb);
                sb.append(':');
                write(e.getValue(), sb);
            }
            sb.append('}');
        } else if (v instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object x : (List<?>) v) {
                if (!first) sb.append(',');
                first = false;
                write(x, sb);
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("not JSON-serializable: " + v.getClass());
        }
    }

    private static void quote(String s, StringBuilder sb) {
        sb.append('"');
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        sb.append('"');
    }

    // ---------------- parse ----------------

    public static Object parse(String text) {
        int[] pos = {0};
        Object v = value(text, pos);
        skipWs(text, pos);
        if (pos[0] != text.length()) throw new IllegalArgumentException("trailing characters");
        return v;
    }

    private static Object value(String s, int[] p) {
        skipWs(s, p);
        if (p[0] >= s.length()) throw new IllegalArgumentException("unexpected end");
        char c = s.charAt(p[0]);
        if (c == '{') {
            Map<String, Object> m = new LinkedHashMap<>();
            p[0]++;
            skipWs(s, p);
            if (peek(s, p) == '}') { p[0]++; return m; }
            while (true) {
                skipWs(s, p);
                if (peek(s, p) != '"') throw new IllegalArgumentException("expected key");
                String k = string(s, p);
                skipWs(s, p);
                expect(s, p, ':');
                m.put(k, value(s, p));
                skipWs(s, p);
                if (peek(s, p) == ',') { p[0]++; continue; }
                expect(s, p, '}');
                return m;
            }
        }
        if (c == '[') {
            List<Object> l = new ArrayList<>();
            p[0]++;
            skipWs(s, p);
            if (peek(s, p) == ']') { p[0]++; return l; }
            while (true) {
                l.add(value(s, p));
                skipWs(s, p);
                if (peek(s, p) == ',') { p[0]++; continue; }
                expect(s, p, ']');
                return l;
            }
        }
        if (c == '"') return string(s, p);
        if (s.startsWith("true", p[0])) { p[0] += 4; return true; }
        if (s.startsWith("false", p[0])) { p[0] += 5; return false; }
        if (s.startsWith("null", p[0])) { p[0] += 4; return null; }
        return number(s, p);
    }

    private static String string(String s, int[] p) {
        p[0]++;                                                     // opening quote
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (p[0] >= s.length()) throw new IllegalArgumentException("unterminated string");
            char c = s.charAt(p[0]++);
            if (c == '"') return sb.toString();
            if (c != '\\') { sb.append(c); continue; }
            if (p[0] >= s.length()) throw new IllegalArgumentException("bad escape");
            char e = s.charAt(p[0]++);
            switch (e) {
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'u':
                    if (p[0] + 4 > s.length()) throw new IllegalArgumentException("bad \\u escape");
                    sb.append((char) Integer.parseInt(s.substring(p[0], p[0] + 4), 16));
                    p[0] += 4;
                    break;
                default: sb.append(e);                              // \" \\ \/
            }
        }
    }

    private static Number number(String s, int[] p) {
        int start = p[0];
        while (p[0] < s.length() && "+-0123456789.eE".indexOf(s.charAt(p[0])) >= 0) p[0]++;
        String t = s.substring(start, p[0]);
        if (t.isEmpty()) throw new IllegalArgumentException("unexpected character at " + start);
        try {
            if (t.contains(".") || t.contains("e") || t.contains("E")) return Double.parseDouble(t);
            long l = Long.parseLong(t);
            return l == (int) l ? (Number) (int) l : (Number) l;    // small numbers come back as Integer
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("bad number " + t);
        }
    }

    private static void skipWs(String s, int[] p) {
        while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++;
    }

    private static char peek(String s, int[] p) {
        if (p[0] >= s.length()) throw new IllegalArgumentException("unexpected end");
        return s.charAt(p[0]);
    }

    private static void expect(String s, int[] p, char c) {
        if (peek(s, p) != c) throw new IllegalArgumentException("expected '" + c + "'");
        p[0]++;
    }
}
