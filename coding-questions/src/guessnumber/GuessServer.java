package guessnumber;

import java.util.*;

/**
 * Provided by the problem. External API that holds the target number; feedback is about the PREVIOUS guess,
 * and the first call returns "PENDING". You should NOT access the target number directly.
 */
public class GuessServer {
    private final int secret;
    private final int upperBound;
    private final Set<Integer> submitted = new HashSet<>();
    private boolean hasPending;
    private int pendingGuess;
    private int callCount;

    public GuessServer(int secret, int upperBound) {
        if (secret < 1 || secret > upperBound) {
            throw new AssertionError("Secret is outside the allowed range");
        }
        this.secret = secret;
        this.upperBound = upperBound;
    }

    public String check(int guess) {
        if (guess < 1 || guess > upperBound || !submitted.add(guess)) {
            throw new AssertionError("Invalid or repeated guess: " + guess);
        }

        callCount++;
        String response = "PENDING";

        if (hasPending) {
            if (pendingGuess < secret) {
                response = "TOO_LOW";
            } else if (pendingGuess > secret) {
                response = "TOO_HIGH";
            } else {
                response = "CORRECT";
            }
        }

        pendingGuess = guess;
        hasPending = true;
        return response;
    }

    public int getCallCount() {
        return callCount;
    }
}
