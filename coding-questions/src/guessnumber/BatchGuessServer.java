package guessnumber;

/** Provided by the follow-up: one guess (or -1) per game; feedback[i] is about game i's previous guess. */
public interface BatchGuessServer {
    String[] checkBatch(int[] guesses);
}
