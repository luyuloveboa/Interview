package toylang;

import java.util.*;
import testutil.Check;
import toylang.fu1.Node;
import toylang.fu1.Function;
import toylang.fu1.TypeInference;

public class ToyLangTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        randomVsReference();
    }

    static toylang.base.Node b(Object o) { return toylang.base.Node.of(o); }
    static Node n(Object o) { return Node.of(o); }

    static List<Node> ns(Object... os) {
        List<Node> l = new ArrayList<>();
        for (Object o : os) l.add(n(o));
        return l;
    }

    static void base() {
        Check.section("Toy language: base (toString)");
        Check.eq("ex1: primitive", () -> b("int").toString(), "int");
        Check.eq("ex2: tuple", () -> b(List.of("int", "T1", "char")).toString(), "[int,T1,char]");
        Check.eq("ex3: function", () -> new toylang.base.Function(List.of(b("int"), b("T1"), b(List.of("int", "T2"))), b("T1")).toString(), "[int,T1,[int,T2]] -> T1");
        Check.eq("generic", () -> b("T2").toString(), "T2");
        Check.eq("empty tuple", () -> b(List.of()).toString(), "[]");
        Check.eq("nested tuples", () -> b(List.of("int", "char", List.of("int", "T1"))).toString(), "[int,char,[int,T1]]");
        Check.eq("deep nesting", () -> b(List.of(List.of(List.of(List.of("float"))))).toString(), "[[[[float]]]]");
        Check.eq("function with no params", () -> new toylang.base.Function(List.of(), b("int")).toString(), "[] -> int");
        Check.eq("function returning a tuple", () -> new toylang.base.Function(List.of(b("T1")), b(List.of("T1", List.of()))).toString(), "[T1] -> [T1,[]]");
        Check.eq("tuple of tuples", () -> b(List.of(List.of("int", "char"), List.of("T1", "T2"), List.of("float", "T3"))).toString(), "[[int,char],[T1,T2],[float,T3]]");
        Check.eq("single-element tuple", () -> b(List.of("int")).toString(), "[int]");
        Check.eq("tuple holding a single-element tuple", () -> b(List.of(List.of("int"))).toString(), "[[int]]");
        Check.eq("function: nested params, tuple return", () -> new toylang.base.Function(List.of(b(List.of("int", "char")), b("T1"), b(List.of("float", List.of("T2", "T3")))), b(List.of("int", "T1"))).toString(), "[[int,char],T1,[float,[T2,T3]]] -> [int,T1]");
        Check.eq("function: one param", () -> new toylang.base.Function(List.of(b("int")), b("char")).toString(), "[int] -> char");
        Check.eq("function: empty-tuple param", () -> new toylang.base.Function(List.of(b("int"), b(List.of())), b("T1")).toString(), "[int,[]] -> T1");
        Check.eq("function: returns empty tuple", () -> new toylang.base.Function(List.of(b("int")), b(List.of())).toString(), "[int] -> []");
        Check.eq("1000-deep nesting doesn't break", () -> {
            Object o = "int";
            for (int i = 0; i < 1000; i++) o = List.of(o);
            return b(o).toString().length();
        }, 1003 + 1000 - 0);
    }

    static String infer(Object[] sigParams, Object ret, Object... args) {
        List<Node> ps = new ArrayList<>();
        for (Object o : sigParams) ps.add(n(o));
        Node r = TypeInference.inferReturnType(new Function(ps, n(ret)), ns(args));
        return r == null ? "null" : r.toString();
    }

    static void fu1() {
        Check.section("Toy language: FU1 (infer the return type)");
        Check.eq("ex1", () -> infer(new Object[]{"T1", "T2", "int", "T1"}, List.of("T1", "T2"), "int", "char", "int", "int"), "[int,char]");
        Check.eq("ex2: a generic can be a tuple", () -> infer(new Object[]{"int", "T1", List.of("T2", "int")}, "T1", "int", List.of("int", "str"), List.of("float", "int")), "[int,str]");
        Check.eq("ex3: T1 bound to int and char -> null", () -> infer(new Object[]{"T1", "T2", "int", "T1"}, List.of("T1", "T2"), "int", "int", "int", "char"), "null");
        Check.eq("wrong number of arguments", () -> infer(new Object[]{"int"}, "int", "int", "int"), "null");
        Check.eq("primitive mismatch", () -> infer(new Object[]{"int"}, "int", "char"), "null");
        Check.eq("tuple arity mismatch", () -> infer(new Object[]{List.of("T1", "T2")}, "T1", List.of("int")), "null");
        Check.eq("tuple vs primitive", () -> infer(new Object[]{List.of("T1")}, "T1", "int"), "null");
        Check.eq("primitive vs tuple", () -> infer(new Object[]{"int"}, "int", List.of("int")), "null");
        Check.eq("generic bound to two different tuple shapes -> null", () -> infer(new Object[]{"T1", "T1"}, "T1", List.of("int", "char"), List.of("int", List.of("char"))), "null");
        Check.eq("generic bound to the same tuple twice", () -> infer(new Object[]{"T1", "T1"}, "T1", List.of("int", List.of("char")), List.of("int", List.of("char"))), "[int,[char]]");
        Check.eq("generics deep inside tuples", () -> infer(new Object[]{List.of("T1", List.of("T2", List.of("T1")))}, List.of("T2", "T1"),
                List.of("float", List.of("int", List.of("float")))), "[int,float]");
        Check.eq("no params, concrete return", () -> infer(new Object[]{}, "char"), "char");
        Check.eq("return type substituted everywhere", () -> infer(new Object[]{"T1"}, List.of("T1", List.of("T1", "T1")), "int"), "[int,[int,int]]");
        Check.eq("generic in the return type only stays a generic", () -> infer(new Object[]{"int"}, List.of("T9", "int"), "int"), "[T9,int]");
        Check.eq("empty tuple matches an empty tuple", () -> infer(new Object[]{List.of(), "T1"}, "T1", List.of(), "int"), "int");
        Check.eq("the function and arguments are not modified", () -> {
            Function f = new Function(ns("T1"), n(List.of("T1")));
            TypeInference.inferReturnType(f, ns(List.of("int")));
            return f.toString();
        }, "[T1] -> [T1]");
    }

    // ---- reference: inference by substitution over the text form ----
    static Object randomType(Random r, int depth, boolean generics) {
        int k = r.nextInt(generics ? 6 : 4);
        if (depth == 0 || k < 3) return new String[]{"int", "char", "float"}[r.nextInt(3)];
        if (generics && k >= 4) return "T" + r.nextInt(3);
        List<Object> l = new ArrayList<>();
        for (int i = 0, m = r.nextInt(3); i < m; i++) l.add(randomType(r, depth - 1, generics));
        return l;
    }

    /** Replace generics using bindings (text); null if unbound/unknown. */
    static String subst(Object t, Map<String, String> bind) {
        if (t instanceof String) return ((String) t).startsWith("T") ? bind.getOrDefault(t, (String) t) : (String) t;
        StringJoiner sj = new StringJoiner(",", "[", "]");
        for (Object x : (List<?>) t) sj.add(subst(x, bind));
        return sj.toString();
    }

    static void randomVsReference() {
        Check.section("Toy language: random signatures vs reference");
        Random r = new Random(171);
        int bad = 0, matched = 0;
        String first = null;
        for (int it = 0; it < 5000; it++) {
            int nParams = r.nextInt(4);
            Object[] sig = new Object[nParams];
            for (int i = 0; i < nParams; i++) sig[i] = randomType(r, 3, true);
            Object ret = randomType(r, 2, true);
            // choose concrete bindings, build matching arguments, then sometimes corrupt one
            Map<String, String> bind = new HashMap<>();
            Map<String, Object> bindObj = new HashMap<>();
            for (int g = 0; g < 3; g++) { Object c = randomType(r, 2, false); bindObj.put("T" + g, c); bind.put("T" + g, n(c).toString()); }
            Object[] args = new Object[nParams];
            for (int i = 0; i < nParams; i++) args[i] = instantiate(sig[i], bindObj);
            boolean corrupt = nParams > 0 && r.nextBoolean();
            if (corrupt) args[r.nextInt(nParams)] = randomType(r, 3, false);
            // reference: valid iff every arg's text equals the substituted signature param, for SOME binding;
            // when not corrupted, the binding we chose works and the result is the substituted return type
            String got = infer(sig, ret, args);
            if (!corrupt) {
                Map<String, String> used = new HashMap<>();
                for (Object s : sig) collect(s, bind, used);
                String exp = subst(ret, used);
                matched++;
                if (!got.equals(exp) && bad++ == 0) first = Arrays.deepToString(sig) + " -> " + ret + " args " + Arrays.deepToString(args) + ": expected " + exp + " got " + got;
            } else if (!got.equals("null")) {
                // got a result: then it must be consistent (re-check by substituting the inferred bindings)
                String check = verify(sig, args);
                if (!check.isEmpty() && bad++ == 0) first = "accepted an invalid call: " + check;
            }
        }
        if (bad == 0) Check.eq("random signatures (" + matched + " valid calls)", 0, 0);
        else Check.fail("random signatures", bad + " wrong. First: " + first);
    }

    static Object instantiate(Object t, Map<String, Object> bind) {
        if (t instanceof String) return ((String) t).startsWith("T") ? bind.get(t) : t;
        List<Object> l = new ArrayList<>();
        for (Object x : (List<?>) t) l.add(instantiate(x, bind));
        return l;
    }

    static void collect(Object t, Map<String, String> bind, Map<String, String> used) {
        if (t instanceof String) { if (((String) t).startsWith("T")) used.put((String) t, bind.get(t)); return; }
        for (Object x : (List<?>) t) collect(x, bind, used);
    }

    /** A brute check that an accepted call really is consistent: "" if fine. */
    static String verify(Object[] sig, Object[] args) {
        Map<String, String> b = new HashMap<>();
        for (int i = 0; i < sig.length; i++) if (!walk(sig[i], args[i], b)) return Arrays.deepToString(sig) + " vs " + Arrays.deepToString(args);
        return "";
    }

    static boolean walk(Object s, Object a, Map<String, String> b) {
        if (s instanceof String) {
            if (((String) s).startsWith("T")) { String t = n(a).toString(); return b.putIfAbsent((String) s, t) == null || b.get(s).equals(t); }
            return s.equals(a);
        }
        if (!(a instanceof List) || ((List<?>) a).size() != ((List<?>) s).size()) return false;
        for (int i = 0; i < ((List<?>) s).size(); i++) if (!walk(((List<?>) s).get(i), ((List<?>) a).get(i), b)) return false;
        return true;
    }
}
