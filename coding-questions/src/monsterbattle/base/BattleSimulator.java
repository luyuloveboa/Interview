package monsterbattle.base;

import java.util.*;

public class BattleSimulator {
    public static class Monster {
        public final String name;
        public final int health, attack;
        public Monster(String name, int health, int attack) { this.name = name; this.health = health; this.attack = attack; }
    }

    public static class Team {
        public final String label;
        public final List<Monster> monsters;
        public Team(String label, List<Monster> monsters) { this.label = label; this.monsters = monsters; }
    }

    /** A team during the battle: HP is copied, so the input monsters are not modified. */
    static class Side {
        final Team team;
        final long[] hp;
        int active = 0;                                              // first monster with hp > 0
        Side(Team t) {
            team = t;
            hp = new long[t.monsters.size()];
            for (int i = 0; i < hp.length; i++) hp[i] = t.monsters.get(i).health;
            skipDead();
        }
        Monster current() { return team.monsters.get(active); }
        boolean defeated() { return active >= hp.length; }
        void skipDead() { while (active < hp.length && hp[active] <= 0) active++; }
        String nextLabel() { return defeated() ? "NONE" : team.label + ":" + current().name; }
    }

    public List<String> simulateBattle(Team teamA, Team teamB) {
        List<String> log = new ArrayList<>();
        Side a = new Side(teamA), b = new Side(teamB);
        if (a.defeated() || b.defeated()) {                          // nothing to fight with
            log.add("[RESULT] WINNER=" + (a.defeated() ? teamB.label : teamA.label));
            return log;
        }
        while (true) {
            if (damage(a, b) == 0 && damage(b, a) == 0) {            // not in the problem: would loop forever
                log.add("[RESULT] WINNER=NONE");
                return log;
            }
            if (hit(a, b, log)) {                                    // defender died
                if (b.defeated()) return log;
                continue;                                            // no counterattack; next round
            }
            if (hit(b, a, log) && a.defeated()) return log;          // counterattack
        }
    }

    /** One attack; logs it (and a death / the result). Returns true if the defender died. */
    private boolean hit(Side att, Side def, List<String> log) {
        long dmg = damage(att, def), before = def.hp[def.active], after = Math.max(0, before - dmg);
        log.add("[ATTACK] " + att.team.label + ":" + att.current().name + " -> " + def.team.label + ":" + def.current().name
                + " | DMG=" + dmg + " | HP:" + before + " -> " + after);
        def.hp[def.active] = after;
        if (after > 0) return false;
        String dead = def.team.label + ":" + def.current().name;
        def.skipDead();
        log.add("[DEATH] " + dead + " defeated | NEXT=" + def.nextLabel());
        if (def.defeated()) log.add("[RESULT] WINNER=" + att.team.label);
        return true;
    }

    /** Damage the attacker's active monster deals to the defender's active monster. */
    long damage(Side att, Side def) {
        return att.current().attack;
    }
}
