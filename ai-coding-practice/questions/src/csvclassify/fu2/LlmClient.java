package csvclassify.fu2;

/** The model behind an interface: one prompt in, the model's text out. Tests use a fake. Must be thread-safe. */
public interface LlmClient {
    String complete(String prompt) throws LlmException;

    class LlmException extends Exception {
        public final boolean transientError;                       // [FU2 NEW] rate limit, timeout, 5xx

        public LlmException(String message) { this(message, false); }

        public LlmException(String message, boolean transientError) {   // [FU2 NEW]
            super(message);
            this.transientError = transientError;
        }
    }
}
