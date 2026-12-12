package jsonentities.fu2;

import java.util.*;

/**
 * Small recursive-descent JSON parser. Values map to Java as:
 * object -> LinkedHashMap (key order kept, a repeated key: last wins), array -> ArrayList, string -> String,
 * integer that fits in a long -> Long, any other number -> Double, true/false -> Boolean, null -> null.
 *
 * [FU2 CHANGED] Errors are JsonParseException with line / column and say what was expected and what was
 * found. Nesting is capped so hostile input cannot overflow the stack.
 */
public final class JsonParser {
    static final int MAX_DEPTH = 512;                              // [FU2 NEW]

    private final String s;
    private int pos = 0;
    private int depth = 0;                                         // [FU2 NEW]

    private JsonParser(String s) { this.s = s; }

    public static Object parse(String json) {
        JsonParser p = new JsonParser(Objects.requireNonNull(json));
        p.skipWs();
        Object v = p.value();
        p.end();
        return v;
    }

    /**
     * [FU2 NEW] Parses the top-level array of objects directly, so a wrong element type is reported at its
     * own position ("expected an object as element 3").
     */
    public static List<Entity> parseEntities(String json) {
        JsonParser p = new JsonParser(Objects.requireNonNull(json));
        p.skipWs();
        if (p.peek() != '[') throw p.error("expected '[' to start an array of objects, found " + p.found());
        p.pos++;
        List<Entity> out = new ArrayList<>();
        p.skipWs();
        if (p.peek() == ']') { p.pos++; p.end(); return out; }
        while (true) {
            p.skipWs();
            if (p.peek() != '{') throw p.error("expected an object as element " + out.size() + ", found " + p.found());
            out.add(new Entity(p.object()));
            p.skipWs();
            char c = p.peek();
            if (c == ']') { p.pos++; p.end(); return out; }
            if (c != ',') throw p.error("expected ',' or ']' after element " + (out.size() - 1) + ", found " + p.found());
            p.pos++;
        }
    }

    private void end() {
        skipWs();
        if (pos < s.length()) throw error("unexpected " + found() + " after the end of the JSON value");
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
                throw error("unexpected " + found() + ", expected a value");
        }
    }

    private Map<String, Object> object() {
        enter();
        Map<String, Object> m = new LinkedHashMap<>();
        pos++;                                                     // '{'
        skipWs();
        if (peek() == '}') { pos++; depth--; return m; }
        while (true) {
            skipWs();
            if (peek() != '"') throw error("expected a string key in object, found " + found());
            String key = string();
            skipWs();
            if (peek() != ':') throw error("expected ':' after key \"" + key + "\", found " + found());
            pos++;
            skipWs();
            m.put(key, value());
            skipWs();
            char c = peek();
            if (c == '}') { pos++; depth--; return m; }
            if (c != ',') throw error("expected ',' or '}' after value of \"" + key + "\", found " + found());
            pos++;
        }
    }

    private List<Object> array() {
        enter();
        List<Object> a = new ArrayList<>();
        pos++;                                                     // '['
        skipWs();
        if (peek() == ']') { pos++; depth--; return a; }
        while (true) {
            skipWs();
            a.add(value());
            skipWs();
            char c = peek();
            if (c == ']') { pos++; depth--; return a; }
            if (c != ',') throw error("expected ',' or ']' in array, found " + found());
            pos++;
        }
    }

    private String string() {
        int start = pos;
        StringBuilder sb = new StringBuilder();
        pos++;                                                     // opening quote
        while (true) {
            if (pos >= s.length()) throw errorAt(start, "unterminated string (opened here)");
            char c = s.charAt(pos);
            if (c == '"') { pos++; return sb.toString(); }
            if (c < 0x20) throw error("unescaped control character " + found() + " in string");
            pos++;
            if (c != '\\') { sb.append(c); continue; }
            if (pos >= s.length()) throw errorAt(start, "unterminated string (opened here)");
            char e = s.charAt(pos);
            switch (e) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u': {
                    int cp = 0;
                    for (int i = 1; i <= 4; i++) {
                        int d = pos + i < s.length() ? Character.digit(s.charAt(pos + i), 16) : -1;
                        if (d < 0) throw errorAt(pos - 1, "invalid \\u escape, expected 4 hex digits");
                        cp = cp * 16 + d;
                    }
                    pos += 4;
                    sb.append((char) cp);
                    break;
                }
                default: throw errorAt(pos - 1, "invalid escape '\\" + e + "' in string");
            }
            pos++;
        }
    }

    private Object number() {
        int start = pos;
        if (peek() == '-') pos++;
        if (peek() == '0') {
            pos++;
            if (isDigit(peek())) throw error("invalid number: leading zeros are not allowed");
        } else if (isDigit(peek())) {
            while (isDigit(peek())) pos++;
        } else {
            throw error("invalid number: expected a digit after '-', found " + found());
        }
        boolean integral = true;
        if (peek() == '.') {
            integral = false;
            pos++;
            if (!isDigit(peek())) throw error("invalid number: expected a digit after '.', found " + found());
            while (isDigit(peek())) pos++;
        }
        if (peek() == 'e' || peek() == 'E') {
            integral = false;
            pos++;
            if (peek() == '+' || peek() == '-') pos++;
            if (!isDigit(peek())) throw error("invalid number: expected a digit in the exponent, found " + found());
            while (isDigit(peek())) pos++;
        }
        String text = s.substring(start, pos);
        if (integral) {
            try { return Long.parseLong(text); } catch (NumberFormatException tooBig) { /* fall through */ }
        }
        return Double.parseDouble(text);
    }

    private void literal(String word) {
        if (!s.startsWith(word, pos)) {
            int end = pos;
            while (end < s.length() && Character.isLetter(s.charAt(end))) end++;
            throw error("invalid literal '" + s.substring(pos, Math.max(end, pos + 1)) + "', expected '" + word + "'");
        }
        pos += word.length();
    }

    private void enter() {                                         // [FU2 NEW]
        if (++depth > MAX_DEPTH) throw error("nesting deeper than " + MAX_DEPTH + " levels");
    }

    private char peek() { return pos < s.length() ? s.charAt(pos) : 0; }

    private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    private void skipWs() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
            pos++;
        }
    }

    /** [FU2 NEW] The character at pos, readable: 'x', U+000A for control characters, or end of input. */
    private String found() {
        if (pos >= s.length()) return "end of input";
        char c = s.charAt(pos);
        return c < 0x20 ? String.format("U+%04X", (int) c) : "'" + c + "'";
    }

    private JsonParseException error(String what) { return errorAt(pos, what); }

    /** [FU2 NEW] Turns an offset into line / column. */
    private JsonParseException errorAt(int at, String what) {
        int line = 1, col = 1;
        for (int i = 0; i < at && i < s.length(); i++) {
            if (s.charAt(i) == '\n') { line++; col = 1; } else col++;
        }
        return new JsonParseException(what, at, line, col);
    }
}
