package guessnumber;

/** Provided by the problem. Feedback is about the PREVIOUS guess; the first call returns "PENDING". */
public interface GuessServer {
    String check(int guess);
}
