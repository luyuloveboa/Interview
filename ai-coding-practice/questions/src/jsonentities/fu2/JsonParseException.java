package jsonentities.fu2;

/** [FU2 NEW] Malformed JSON, with where it happened (line and column count from 1; offset from 0). */
public final class JsonParseException extends RuntimeException {
    public final int offset, line, column;

    JsonParseException(String what, int offset, int line, int column) {
        super(what + " at line " + line + ", column " + column + " (offset " + offset + ")");
        this.offset = offset;
        this.line = line;
        this.column = column;
    }
}
