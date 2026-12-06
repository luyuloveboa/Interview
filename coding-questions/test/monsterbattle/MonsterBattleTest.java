package monsterbattle;

import java.util.*;
import testutil.Check;
import monsterbattle.base.BattleSimulator.Monster;
import monsterbattle.base.BattleSimulator.Team;

public class MonsterBattleTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsReference();
    }

    // ---------------- base ----------------
    static Monster m(String n, int hp, int atk) { return new Monster(n, hp, atk); }
    static Team ta(Monster... ms) { return new Team("A", List.of(ms)); }
    static Team tb(Monster... ms) { return new Team("B", List.of(ms)); }
    static List<String> L(String... s) { return List.of(s); }

    static void b(String name, Team a, Team bb, List<String> expected) {
        Check.eq(name, () -> new monsterbattle.base.BattleSimulator().simulateBattle(a, bb), expected);
    }

    static void base() {
        Check.section("Monster battle: base");
        b("ex", ta(m("Dragon", 10, 5)), tb(m("Goblin", 12, 3)), L(
                "[ATTACK] A:Dragon -> B:Goblin | DMG=5 | HP:12 -> 7",
                "[ATTACK] B:Goblin -> A:Dragon | DMG=3 | HP:10 -> 7",
                "[ATTACK] A:Dragon -> B:Goblin | DMG=5 | HP:7 -> 2",
                "[ATTACK] B:Goblin -> A:Dragon | DMG=3 | HP:7 -> 4",
                "[ATTACK] A:Dragon -> B:Goblin | DMG=5 | HP:2 -> 0",
                "[DEATH] B:Goblin defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        b("counterattack kills the attacker; B wins", ta(m("Weak", 3, 1)), tb(m("Tank", 50, 5)), L(
                "[ATTACK] A:Weak -> B:Tank | DMG=1 | HP:50 -> 49",
                "[ATTACK] B:Tank -> A:Weak | DMG=5 | HP:3 -> 0",
                "[DEATH] A:Weak defeated | NEXT=NONE",
                "[RESULT] WINNER=B"));
        b("next monster steps in; no counterattack after a kill", ta(m("Hero", 100, 10)), tb(m("Rat", 5, 1), m("Wolf", 20, 4)), L(
                "[ATTACK] A:Hero -> B:Rat | DMG=10 | HP:5 -> 0",
                "[DEATH] B:Rat defeated | NEXT=B:Wolf",
                "[ATTACK] A:Hero -> B:Wolf | DMG=10 | HP:20 -> 10",
                "[ATTACK] B:Wolf -> A:Hero | DMG=4 | HP:100 -> 96",
                "[ATTACK] A:Hero -> B:Wolf | DMG=10 | HP:10 -> 0",
                "[DEATH] B:Wolf defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        b("A's next monster starts the next round", ta(m("A1", 1, 1), m("A2", 10, 10)), tb(m("B1", 15, 2)), L(
                "[ATTACK] A:A1 -> B:B1 | DMG=1 | HP:15 -> 14",
                "[ATTACK] B:B1 -> A:A1 | DMG=2 | HP:1 -> 0",
                "[DEATH] A:A1 defeated | NEXT=A:A2",
                "[ATTACK] A:A2 -> B:B1 | DMG=10 | HP:14 -> 4",
                "[ATTACK] B:B1 -> A:A2 | DMG=2 | HP:10 -> 8",
                "[ATTACK] A:A2 -> B:B1 | DMG=10 | HP:4 -> 0",
                "[DEATH] B:B1 defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        b("overkill: HP shown as 0, not negative", ta(m("Big", 1, 1_000_000_000)), tb(m("Tiny", 1, 1)), L(
                "[ATTACK] A:Big -> B:Tiny | DMG=1000000000 | HP:1 -> 0",
                "[DEATH] B:Tiny defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        b("exact kill (HP reaches exactly 0)", ta(m("X", 5, 5)), tb(m("Y", 5, 5)), L(
                "[ATTACK] A:X -> B:Y | DMG=5 | HP:5 -> 0",
                "[DEATH] B:Y defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        Check.eq("input monsters are not modified", () -> {
            Monster goblin = m("Goblin", 12, 3);
            new monsterbattle.base.BattleSimulator().simulateBattle(ta(m("Dragon", 10, 5)), tb(goblin));
            return goblin.health;
        }, 12);
        Check.eq("same input twice gives the same log", () -> {
            Team a = ta(m("P", 30, 4), m("Q", 9, 7)), bb = tb(m("R", 25, 6));
            return new monsterbattle.base.BattleSimulator().simulateBattle(a, bb)
                    .equals(new monsterbattle.base.BattleSimulator().simulateBattle(a, bb));
        }, true);
        Check.eq("long battle: 2 * 10^4 events end with the right result", () -> {
            List<String> log = new monsterbattle.base.BattleSimulator().simulateBattle(ta(m("A", 1_000_000, 1)), tb(m("B", 10_000, 1)));
            return log.size() + " " + log.get(log.size() - 1);
        }, (2 * 10_000 - 1 + 2) + " [RESULT] WINNER=A");
        Check.eq("10^4 monsters per team", () -> {
            List<Monster> as = new ArrayList<>(), bs = new ArrayList<>();
            for (int i = 0; i < 10_000; i++) { as.add(m("a" + i, 2, 1)); bs.add(m("b" + i, 1, 1)); }
            List<String> log = new monsterbattle.base.BattleSimulator().simulateBattle(new Team("A", as), new Team("B", bs));
            return log.get(log.size() - 1);
        }, "[RESULT] WINNER=A");
    }

    // ---------------- FU1 ----------------
    static monsterbattle.fu1.BattleSimulator.Monster m1(String n, int hp, int atk, String type, String... weak) {
        return new monsterbattle.fu1.BattleSimulator.Monster(n, hp, atk, type, List.of(weak));
    }

    @SafeVarargs
    static monsterbattle.fu1.BattleSimulator.Team t1(String label, monsterbattle.fu1.BattleSimulator.Monster... ms) {
        return new monsterbattle.fu1.BattleSimulator.Team(label, List.of(ms));
    }

    static void f1(String name, monsterbattle.fu1.BattleSimulator.Team a, monsterbattle.fu1.BattleSimulator.Team bb, List<String> expected) {
        Check.eq(name, () -> new monsterbattle.fu1.BattleSimulator().simulateBattle(a, bb), expected);
    }

    static void fu1() {
        Check.section("Monster battle: FU1 (types and weaknesses)");
        f1("ex", t1("A", m1("FireMon", 20, 10, "Fire", "Water")), t1("B", m1("GrassMon", 15, 5, "Grass", "Fire")), L(
                "[ATTACK] A:FireMon -> B:GrassMon | DMG=20 | HP:15 -> 0",
                "[DEATH] B:GrassMon defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        // one weakness list works both ways: Grass is weak to Fire, so its hit is halved AND Fire's hit on it doubles
        f1("attacker weak against defender: halved (floor)", t1("A", m1("Grass", 100, 7, "Grass", "Fire")), t1("B", m1("Fire", 4, 1, "Fire")), L(
                "[ATTACK] A:Grass -> B:Fire | DMG=3 | HP:4 -> 1",
                "[ATTACK] B:Fire -> A:Grass | DMG=2 | HP:100 -> 98",
                "[ATTACK] A:Grass -> B:Fire | DMG=3 | HP:1 -> 0",
                "[DEATH] B:Fire defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f1("counterattack doubled too", t1("A", m1("Fire", 10, 1, "Fire", "Water")), t1("B", m1("Water", 30, 6, "Water")), L(
                "[ATTACK] A:Fire -> B:Water | DMG=0 | HP:30 -> 30",            // 1 halved, rounded down
                "[ATTACK] B:Water -> A:Fire | DMG=12 | HP:10 -> 0",
                "[DEATH] A:Fire defeated | NEXT=NONE",
                "[RESULT] WINNER=B"));
        f1("both rules apply: x2 then /2", t1("A", m1("X", 50, 5, "Ice", "Rock")), t1("B", m1("Y", 6, 1, "Rock", "Ice")), L(
                "[ATTACK] A:X -> B:Y | DMG=5 | HP:6 -> 1",
                "[ATTACK] B:Y -> A:X | DMG=1 | HP:50 -> 49",
                "[ATTACK] A:X -> B:Y | DMG=5 | HP:1 -> 0",
                "[DEATH] B:Y defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f1("no type interaction: unchanged", t1("A", m1("N1", 5, 2, "Normal")), t1("B", m1("N2", 2, 9, "Normal")), L(
                "[ATTACK] A:N1 -> B:N2 | DMG=2 | HP:2 -> 0",
                "[DEATH] B:N2 defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f1("multipliers follow the new active monster", t1("A", m1("Spark", 100, 10, "Electric")),
                t1("B", m1("Fish", 5, 1, "Water", "Electric"), m1("Mole", 30, 1, "Ground")), L(
                "[ATTACK] A:Spark -> B:Fish | DMG=20 | HP:5 -> 0",
                "[DEATH] B:Fish defeated | NEXT=B:Mole",
                "[ATTACK] A:Spark -> B:Mole | DMG=10 | HP:30 -> 20",
                "[ATTACK] B:Mole -> A:Spark | DMG=1 | HP:100 -> 99",
                "[ATTACK] A:Spark -> B:Mole | DMG=10 | HP:20 -> 10",
                "[ATTACK] B:Mole -> A:Spark | DMG=1 | HP:99 -> 98",
                "[ATTACK] A:Spark -> B:Mole | DMG=10 | HP:10 -> 0",
                "[DEATH] B:Mole defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f1("doubling 10^9 doesn't overflow", t1("A", m1("Max", 1, 1_000_000_000, "Fire")), t1("B", m1("Tree", 1_000_000_000, 1, "Grass", "Fire")), L(
                "[ATTACK] A:Max -> B:Tree | DMG=2000000000 | HP:1000000000 -> 0",
                "[DEATH] B:Tree defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        // In FU1 both sides can't deal 0: if a's hit on b is halved, b's hit on a is doubled (stalemate only in FU2).
        f1("halved to 0 on one side means doubled on the other", t1("A", m1("a", 3, 1, "X", "Y")), t1("B", m1("b", 3, 1, "Y")), L(
                "[ATTACK] A:a -> B:b | DMG=0 | HP:3 -> 3",
                "[ATTACK] B:b -> A:a | DMG=2 | HP:3 -> 1",
                "[ATTACK] A:a -> B:b | DMG=0 | HP:3 -> 3",
                "[ATTACK] B:b -> A:a | DMG=2 | HP:1 -> 0",
                "[DEATH] A:a defeated | NEXT=NONE",
                "[RESULT] WINNER=B"));
        f1("defender weak to the counterattack's type", t1("A", m1("a", 5, 1, "X", "Y")), t1("B", m1("b", 5, 3, "Y")), L(
                "[ATTACK] A:a -> B:b | DMG=0 | HP:5 -> 5",
                "[ATTACK] B:b -> A:a | DMG=6 | HP:5 -> 0",
                "[DEATH] A:a defeated | NEXT=NONE",
                "[RESULT] WINNER=B"));
        f1("weakness list with several types", t1("A", m1("Rock", 9, 4, "Rock")), t1("B", m1("Bird", 8, 1, "Flying", "Ice", "Rock", "Electric")), L(
                "[ATTACK] A:Rock -> B:Bird | DMG=8 | HP:8 -> 0",
                "[DEATH] B:Bird defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
    }

    // ---------------- FU2 ----------------
    static monsterbattle.fu2.BattleSimulator.Attack at(int d, String type, String... weak) {
        return new monsterbattle.fu2.BattleSimulator.Attack(d, type, List.of(weak));
    }

    static monsterbattle.fu2.BattleSimulator.Monster m2(String n, int hp, String type, List<String> weak, monsterbattle.fu2.BattleSimulator.Attack... atks) {
        return new monsterbattle.fu2.BattleSimulator.Monster(n, hp, type, weak, List.of(atks));
    }

    static monsterbattle.fu2.BattleSimulator.Team t2(String label, monsterbattle.fu2.BattleSimulator.Monster... ms) {
        return new monsterbattle.fu2.BattleSimulator.Team(label, List.of(ms));
    }

    static void f2(String name, monsterbattle.fu2.BattleSimulator.Team a, monsterbattle.fu2.BattleSimulator.Team bb, List<String> expected) {
        Check.eq(name, () -> new monsterbattle.fu2.BattleSimulator().simulateBattle(a, bb), expected);
    }

    static void fu2() {
        Check.section("Monster battle: FU2 (multiple attacks, best one chosen)");
        Check.eq("same name on both teams, different attacks: each side uses its own damage", () ->
                new monsterbattle.fu2.BattleSimulator().simulateBattle(t2("A", m2("X", 100, "Normal", List.of(), at(5, "Normal"))),
                        t2("B", m2("X", 100, "Normal", List.of(), at(7, "Normal")))).subList(0, 2),
                L("[ATTACK] A:X -> B:X | DMG=5 | HP:100 -> 95", "[ATTACK] B:X -> A:X | DMG=7 | HP:100 -> 93"));
        f2("ex", t2("A", m2("Chimera", 20, "Normal", List.of(), at(8, "Water", "Electric"), at(40, "Grass", "Fire"))),
                t2("B", m2("Flare", 18, "Fire", List.of("Water"), at(5, "Fire", "Water"))), L(
                "[ATTACK] A:Chimera -> B:Flare | DMG=20 | HP:18 -> 0",
                "[DEATH] B:Flare defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f2("the doubled attack wins when it is bigger", t2("A", m2("C", 50, "Normal", List.of(), at(11, "Water"), at(20, "Grass", "Fire"))),
                t2("B", m2("F", 100, "Fire", List.of("Water"), at(1, "Fire"))), L(
                "[ATTACK] A:C -> B:F | DMG=22 | HP:100 -> 78",
                "[ATTACK] B:F -> A:C | DMG=1 | HP:50 -> 49",
                "[ATTACK] A:C -> B:F | DMG=22 | HP:78 -> 56",
                "[ATTACK] B:F -> A:C | DMG=1 | HP:49 -> 48",
                "[ATTACK] A:C -> B:F | DMG=22 | HP:56 -> 34",
                "[ATTACK] B:F -> A:C | DMG=1 | HP:48 -> 47",
                "[ATTACK] A:C -> B:F | DMG=22 | HP:34 -> 12",
                "[ATTACK] B:F -> A:C | DMG=1 | HP:47 -> 46",
                "[ATTACK] A:C -> B:F | DMG=22 | HP:12 -> 0",
                "[DEATH] B:F defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        Check.eq("choice changes with the defender (Fire vs Grass, then Water vs Fire)", () -> {
            var a = t2("A", m2("Mage", 100, "Normal", List.of(), at(10, "Fire"), at(10, "Water")));
            var bb = t2("B", m2("Leaf", 15, "Grass", List.of("Fire"), at(1, "Grass")), m2("Ember", 25, "Fire", List.of("Water"), at(1, "Fire")));
            return new monsterbattle.fu2.BattleSimulator().simulateBattle(a, bb);
        }, L("[ATTACK] A:Mage -> B:Leaf | DMG=20 | HP:15 -> 0",
                "[DEATH] B:Leaf defeated | NEXT=B:Ember",
                "[ATTACK] A:Mage -> B:Ember | DMG=20 | HP:25 -> 5",
                "[ATTACK] B:Ember -> A:Mage | DMG=1 | HP:100 -> 99",
                "[ATTACK] A:Mage -> B:Ember | DMG=20 | HP:5 -> 0",
                "[DEATH] B:Ember defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f2("counterattacks also pick their best attack", t2("A", m2("Fire", 30, "Fire", List.of("Water"), at(1, "Fire"))),
                t2("B", m2("Sea", 50, "Water", List.of(), at(3, "Normal"), at(9, "Water"), at(30, "Grass", "Fire"))), L(
                "[ATTACK] A:Fire -> B:Sea | DMG=1 | HP:50 -> 49",
                "[ATTACK] B:Sea -> A:Fire | DMG=18 | HP:30 -> 12",
                "[ATTACK] A:Fire -> B:Sea | DMG=1 | HP:49 -> 48",
                "[ATTACK] B:Sea -> A:Fire | DMG=18 | HP:12 -> 0",
                "[DEATH] A:Fire defeated | NEXT=NONE",
                "[RESULT] WINNER=B"));
        f2("the monster's own weakness doesn't shrink its attacks", t2("A", m2("Glass", 10, "Ice", List.of("Fire"), at(6, "Ice"))),
                t2("B", m2("Burn", 6, "Fire", List.of(), at(1, "Fire"))), L(
                "[ATTACK] A:Glass -> B:Burn | DMG=6 | HP:6 -> 0",
                "[DEATH] B:Burn defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        f2("all attacks resisted to 0: stalemate", t2("A", m2("a", 5, "X", List.of(), at(1, "P", "Y"))),
                t2("B", m2("b", 5, "Y", List.of(), at(1, "Q", "X"))), L("[RESULT] WINNER=NONE"));
        f2("doubling 10^9 doesn't overflow", t2("A", m2("Max", 1, "N", List.of(), at(1_000_000_000, "Fire"))),
                t2("B", m2("Tree", 1_000_000_000, "Grass", List.of("Fire"), at(1, "Grass"))), L(
                "[ATTACK] A:Max -> B:Tree | DMG=2000000000 | HP:1000000000 -> 0",
                "[DEATH] B:Tree defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
        Check.eq("10^4 attacks, long fight: best attack computed once per pair", () -> {
            List<monsterbattle.fu2.BattleSimulator.Attack> many = new ArrayList<>();
            for (int i = 1; i <= 10_000; i++) many.add(at(1 + i % 3, "T" + i));
            var a = new monsterbattle.fu2.BattleSimulator.Team("A", List.of(new monsterbattle.fu2.BattleSimulator.Monster("Hydra", 1_000_000, "N", List.of(), many)));
            var bb = t2("B", m2("Wall", 30_000, "N", List.of(), at(1, "N")));
            long start = System.nanoTime();
            List<String> log = new monsterbattle.fu2.BattleSimulator().simulateBattle(a, bb);
            long ms = (System.nanoTime() - start) / 1_000_000;
            return log.get(log.size() - 1) + (ms < 1500 ? "" : " (slow: " + ms + " ms)");
        }, "[RESULT] WINNER=A");
        f2("same log as FU1 when every monster has one attack of its own type", t2("A", m2("FireMon", 20, "Fire", List.of("Water"), at(10, "Fire", "Water"))),
                t2("B", m2("GrassMon", 15, "Grass", List.of("Fire"), at(5, "Grass", "Fire"))), L(
                "[ATTACK] A:FireMon -> B:GrassMon | DMG=20 | HP:15 -> 0",
                "[DEATH] B:GrassMon defeated | NEXT=NONE",
                "[RESULT] WINNER=A"));
    }

    // ---------------- random vs a naive reference ----------------
    /** Naive reference: lists of {name, hp, attacks...}; removes dead monsters; scans every attack every hit. */
    static List<String> reference(List<Object[]> a, List<Object[]> b, int version) {
        List<Object[]> A = new ArrayList<>(), B = new ArrayList<>();
        for (Object[] x : a) A.add(x.clone());
        for (Object[] x : b) B.add(x.clone());
        List<String> log = new ArrayList<>();
        // monster: {name, hp(Long), type, weak(Set), attacks(List<Object[]{dmg, type, weakSet}>)}
        while (true) {
            Object[] x = A.get(0), y = B.get(0);
            if (dmg(x, y, version) == 0 && dmg(y, x, version) == 0) { log.add("[RESULT] WINNER=NONE"); return log; }
            if (strike("A", A, "B", B, log, version)) { if (B.isEmpty()) return log; continue; }
            if (strike("B", B, "A", A, log, version) && A.isEmpty()) return log;
        }
    }

    @SuppressWarnings("unchecked")
    static long dmg(Object[] x, Object[] y, int version) {
        long best = 0;
        for (Object[] atk : (List<Object[]>) x[4]) {
            long d = (Integer) atk[0];
            if (version >= 1) {
                if (((Set<String>) y[3]).contains((String) atk[1])) d *= 2;
                if (((Set<String>) atk[2]).contains((String) y[2])) d /= 2;
            }
            best = Math.max(best, d);
        }
        return best;
    }

    static boolean strike(String al, List<Object[]> att, String dl, List<Object[]> def, List<String> log, int version) {
        Object[] x = att.get(0), y = def.get(0);
        long d = dmg(x, y, version), before = (Long) y[1], after = before - d < 0 ? 0 : before - d;
        log.add("[ATTACK] " + al + ":" + x[0] + " -> " + dl + ":" + y[0] + " | DMG=" + d + " | HP:" + before + " -> " + after);
        y[1] = after;
        if (after != 0) return false;
        def.remove(0);
        log.add("[DEATH] " + dl + ":" + y[0] + " defeated | NEXT=" + (def.isEmpty() ? "NONE" : dl + ":" + def.get(0)[0]));
        if (def.isEmpty()) log.add("[RESULT] WINNER=" + al);
        return true;
    }

    static void randomVsReference() {
        Check.section("Monster battle: random battles vs reference");
        Random r = new Random(111);
        String[] types = {"Fire", "Water", "Grass", "Rock"};
        int cases = 600;
        for (int v = 0; v < 3; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                List<List<Object[]>> teams = new ArrayList<>();
                int[] counter = {0};
                for (int t = 0; t < 2; t++) {
                    List<Object[]> team = new ArrayList<>();
                    for (int i = 0, n = 1 + r.nextInt(4); i < n; i++) {
                        String type = types[r.nextInt(4)];
                        Set<String> weak = new HashSet<>();
                        for (String ty : types) if (r.nextInt(4) == 0) weak.add(ty);
                        List<Object[]> atks = new ArrayList<>();
                        int na = v == 2 ? 1 + r.nextInt(3) : 1;
                        for (int k = 0; k < na; k++) {
                            Set<String> aw = new HashSet<>();
                            for (String ty : types) if (r.nextInt(4) == 0) aw.add(ty);
                            String atype = v == 2 ? types[r.nextInt(4)] : type;
                            atks.add(new Object[]{1 + r.nextInt(8), atype, v == 2 ? aw : weak});
                        }
                        team.add(new Object[]{"m" + (counter[0]++), (long) (1 + r.nextInt(25)), type, weak, atks});
                    }
                    teams.add(team);
                }
                final int version = v;
                List<String> exp = reference(teams.get(0), teams.get(1), version);
                Check.Outcome got = Check.attempt(() -> runVersion(version, teams.get(0), teams.get(1)));
                if (!got.matches(exp)) {
                    if (mismatches++ == 0) first = "expected " + exp + "\n  got " + got;
                }
            }
            String name = new String[]{"base", "FU1", "FU2"}[v] + ": random battles";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random battles wrong. First one:\n" + first);
        }
    }

    @SuppressWarnings("unchecked")
    static List<String> runVersion(int v, List<Object[]> a, List<Object[]> b) {
        if (v == 0) {
            List<Monster> as = new ArrayList<>(), bs = new ArrayList<>();
            for (Object[] x : a) as.add(new Monster((String) x[0], (int) (long) (Long) x[1], (Integer) ((List<Object[]>) x[4]).get(0)[0]));
            for (Object[] x : b) bs.add(new Monster((String) x[0], (int) (long) (Long) x[1], (Integer) ((List<Object[]>) x[4]).get(0)[0]));
            return new monsterbattle.base.BattleSimulator().simulateBattle(new Team("A", as), new Team("B", bs));
        }
        if (v == 1) {
            List<monsterbattle.fu1.BattleSimulator.Monster> as = new ArrayList<>(), bs = new ArrayList<>();
            for (Object[] x : a) as.add(new monsterbattle.fu1.BattleSimulator.Monster((String) x[0], (int) (long) (Long) x[1], (Integer) ((List<Object[]>) x[4]).get(0)[0], (String) x[2], new ArrayList<>((Set<String>) x[3])));
            for (Object[] x : b) bs.add(new monsterbattle.fu1.BattleSimulator.Monster((String) x[0], (int) (long) (Long) x[1], (Integer) ((List<Object[]>) x[4]).get(0)[0], (String) x[2], new ArrayList<>((Set<String>) x[3])));
            return new monsterbattle.fu1.BattleSimulator().simulateBattle(new monsterbattle.fu1.BattleSimulator.Team("A", as), new monsterbattle.fu1.BattleSimulator.Team("B", bs));
        }
        List<monsterbattle.fu2.BattleSimulator.Monster> as = new ArrayList<>(), bs = new ArrayList<>();
        for (int side = 0; side < 2; side++)
            for (Object[] x : side == 0 ? a : b) {
                List<monsterbattle.fu2.BattleSimulator.Attack> atks = new ArrayList<>();
                for (Object[] k : (List<Object[]>) x[4]) atks.add(new monsterbattle.fu2.BattleSimulator.Attack((Integer) k[0], (String) k[1], new ArrayList<>((Set<String>) k[2])));
                (side == 0 ? as : bs).add(new monsterbattle.fu2.BattleSimulator.Monster((String) x[0], (int) (long) (Long) x[1], (String) x[2], new ArrayList<>((Set<String>) x[3]), atks));
            }
        return new monsterbattle.fu2.BattleSimulator().simulateBattle(new monsterbattle.fu2.BattleSimulator.Team("A", as), new monsterbattle.fu2.BattleSimulator.Team("B", bs));
    }
}
