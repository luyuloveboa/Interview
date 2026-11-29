package guessnumber.fu1;

import guessnumber.BatchGuessServer;
import guessnumber.GuessServer;
import java.util.*;

public class Solution {
    public int findNumber(int upperBound, GuessServer server) {
        Game g = new Game(upperBound);
        while (!g.solved()) {
            int guess = g.nextGuess();
            g.feedback(server.check(guess), guess);
        }
        return g.answer;
    }

    /** [FU1 NEW] Games are independent: run one Game per index in lockstep; -1 once a game is solved. */
    public int[] findNumbers(int[] upperBounds, BatchGuessServer server) {
        Game[] games = new Game[upperBounds.length];
        for (int i = 0; i < games.length; i++) games[i] = new Game(upperBounds[i]);
        while (Arrays.stream(games).anyMatch(g -> !g.solved())) {
            int[] guesses = new int[games.length];
            for (int i = 0; i < games.length; i++) guesses[i] = games[i].solved() ? -1 : games[i].nextGuess();
            String[] fb = server.checkBatch(guesses);
            for (int i = 0; i < games.length; i++) if (guesses[i] != -1) games[i].feedback(fb[i], guesses[i]);
        }
        int[] secrets = new int[games.length];
        for (int i = 0; i < games.length; i++) secrets[i] = games[i].answer;
        return secrets;
    }

    /**
     * One game. While a guess p is pending, the next guess must be sent before p's answer comes back, so it
     * can be useful on only ONE side of p. With A(k) = the largest interval solvable in k more calls while a
     * useful guess is pending: A(k) = A(k-1) + A(k-2) + 1 (side with the new guess + side without it + p).
     * nextGuess() keeps the side with the new guess <= A(k-1) and the other side <= A(k-2).
     */
    static class Game {
        long lo, hi;                                                 // the secret is in [lo, hi]
        Integer pending;                                             // last guess, answer not seen yet
        Integer answer;

        Game(int upperBound) {
            lo = 1;
            hi = upperBound;
            if (upperBound == 1) answer = 1;
        }

        boolean solved() { return answer != null; }

        int nextGuess() {
            if (pending != null && lo <= pending && pending <= hi) { // still useful: aim at its bigger side
                return hi - pending >= pending - lo ? split(pending + 1, hi) : split(lo, pending - 1);
            }
            return split(lo, hi);                                    // nothing useful pending
        }

        /** `fb` answers the previous pending guess; `guess` (just sent) becomes the new pending one. */
        void feedback(String fb, int guess) {
            if (pending != null) {
                if (fb.equals("CORRECT")) answer = pending;
                else if (fb.equals("TOO_LOW")) lo = Math.max(lo, pending + 1L);
                else if (fb.equals("TOO_HIGH")) hi = Math.min(hi, pending - 1L);
            }
            pending = guess;
            if (answer == null && lo == hi) answer = (int) lo;
        }

        /** Where to put a pending guess in [a, b]: at most A(j-2) values below it, at most A(j-1) above. */
        static int split(long a, long b) {
            long size = b - a + 1;
            if (size == 1) return (int) a;
            int i = 2;                                               // SIZES[i] = A(i - 1)
            while (SIZES.get(i) < size) i++;
            return (int) (a + Math.min(SIZES.get(i - 2), size - 1));
        }

        /** A(-1), A(0), A(1), ... = 1, 1, 3, 5, 9, 15, 25, ... (Fibonacci-like). */
        static final List<Long> SIZES = new ArrayList<>(List.of(1L, 1L));
        static {
            while (SIZES.get(SIZES.size() - 1) < 4_000_000_000L)
                SIZES.add(SIZES.get(SIZES.size() - 1) + SIZES.get(SIZES.size() - 2) + 1);
        }
    }
}
