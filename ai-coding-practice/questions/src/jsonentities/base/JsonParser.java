package jsonentities.base;

import java.util.*;

/**
 * Small recursive-descent JSON parser. Values map to Java as:
 * object -> LinkedHashMap (key order kept, a repeated key: last wins), array -> ArrayList, string -> String,
 * integer that fits in a long -> Long, any other number -> Double, true/false -> Boolean, null -> null.
 */
public final class JsonParser {
    private final String s;
    private int pos = 0;

    private JsonParser(String s) { this.s = s; }

    public static Object parse(String json) {
        JsonParser p = new JsonParser(Objects.requireNonNull(json));
        p.skipWs();
        Object v = p.value();
        p.skipWs();
        if (p.pos < p.s.length()) throw p.error("unexpected trailing content");
        return v;
    }

    private Object value() {
        if (pos >= s.length()) throw error("unexpected end of input, expected a value");
        char c = s.charAt(pos);
        switch (c) {
            case '{': return object();
            case '[': return array();
            case '"': return string();
            case 't': literal("true"); return Boolean.TRUE;
            case 'f': literal("false"); return Boolean.FALSE;
            case 'n': literal("null"); return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number();
                throw error("unexpected character '" + c + "'");
        }
    }

    private Map<String, Object> object() {
        Map<String, Object> m = new LinkedHashMap<>();
        pos++;                                                     // '{'
        skipWs();
        if (peek() == '}') { pos++; return m; }
        while (true) {
            skipWs();
            if (peek() != '"') throw error("expected a string key");
            String key = string();
            skipWs();
            expect(':');
            skipWs();
            m.put(key, value());
            skipWs();
            char c = peek();
            pos++;
            if (c == '}') return m;
            if (c != ',') { pos--; throw error("expected ',' or '}'"); }
        }
    }

    private List<Object> array() {
        List<Object> a = new ArrayList<>();
        pos++;                                                     // '['
        skipWs();
        if (peek() == ']') { pos++; return a; }
        while (true) {
            skipWs();
            a.add(value());
            skipWs();
            char c = peek();
            pos++;
            if (c == ']') return a;
            if (c != ',') { pos--; throw error("expected ',' or ']'"); }
        }
    }

    private String string() {
        StringBuilder sb = new StringBuilder();
        pos++;                                                     // opening quote
        while (true) {
            if (pos >= s.length()) throw error("unterminated string");
            char c = s.charAt(pos++);
            if (c == '"') return sb.toString();
            if (c < 0x20) { pos--; throw error("control character in string"); }
            if (c != '\\') { sb.append(c); continue; }
            if (pos >= s.length()) throw error("unterminated string");
            char e = s.charAt(pos++);
            switch (e) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u': {                                        // surrogate pairs come out right as two chars
                    if (pos + 4 > s.length()) throw error("invalid \\u escape");
                    int cp = 0;
                    for (int i = 0; i < 4; i++) {
                        int d = Character.digit(s.charAt(pos++), 16);
                        if (d < 0) { pos--; throw error("invalid \\u escape"); }
                        cp = cp * 16 + d;
                    }
                    sb.append((char) cp);
                    break;
                }
                default: pos--; throw error("invalid escape '\\" + e + "'");
            }
        }
    }

    /** JSON number grammar: -?(0|[1-9][0-9]*)(.[0-9]+)?([eE][+-]?[0-9]+)? */
    private Object number() {
        int start = pos;
        if (peek() == '-') pos++;
        if (peek() == '0') pos++;
        else if (isDigit(peek())) while (isDigit(peek())) pos++;
        else throw error("expected a digit");
        boolean integral = true;
        if (peek() == '.') {
            integral = false;
            pos++;
            if (!isDigit(peek())) throw error("expected a digit after '.'");
            while (isDigit(peek())) pos++;
        }
        if (peek() == 'e' || peek() == 'E') {
            integral = false;
            pos++;
            if (peek() == '+' || peek() == '-') pos++;
            if (!isDigit(peek())) throw error("expected a digit in exponent");
            while (isDigit(peek())) pos++;
        }
        String text = s.substring(start, pos);
        if (integral) {
            try { return Long.parseLong(text); } catch (NumberFormatException tooBig) { /* fall through */ }
        }
        return Double.parseDouble(text);
    }

    private void literal(String word) {
        if (!s.startsWith(word, pos)) throw error("invalid literal, expected '" + word + "'");
        pos += word.length();
    }

    private void expect(char c) {
        if (peek() != c) throw error("expected '" + c + "'");
        pos++;
    }

    /** The current char, or 0 at end of input (0 never matches anything we look for). */
    private char peek() { return pos < s.length() ? s.charAt(pos) : 0; }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    private void skipWs() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
            pos++;
        }
    }

    private JsonException error(String msg) { return new JsonException(msg + " at offset " + pos); }

    public static final class JsonException extends RuntimeException {
        public JsonException(String msg) { super(msg); }
    }
}
