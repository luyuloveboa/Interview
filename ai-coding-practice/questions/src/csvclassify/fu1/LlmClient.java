package csvclassify.fu1;

/** [FU1 NEW] The model behind an interface: one prompt in, the model's text out. Tests use a fake. */
public interface LlmClient {
    String complete(String prompt) throws LlmException;

    class LlmException extends Exception {
        public LlmException(String message) { super(message); }
    }
}
