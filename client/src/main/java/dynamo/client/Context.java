package dynamo.client;

import java.util.regex.Pattern;

/**
 * Says which versions of a key the application has seen. Pass the context from the latest {@code get} or {@code put} to the
 * next {@code put}. It never expires. Writing with an old one creates a conflict instead of losing data.
 */
public final class Context {
    private static final Context EMPTY = new Context("");
    private static final Pattern TEXT = Pattern.compile("[A-Za-z0-9_-]+");

    private final String text;

    private Context(String text) {
        this.text = text;
    }

    /**
     * Returns the context for a key that does not exist yet. Do not use it to update a key.
     *
     * @return the empty context
     */
    public static Context empty() {
        return EMPTY;
    }

    /**
     * Returns the context as text, for storing it outside the program.
     *
     * @return text for {@link #decode}, which is empty for the empty context
     */
    public String encode() {
        return text;
    }

    /**
     * Reads a context from text.
     *
     * @param text the text from {@link #encode}
     * @return the context
     * @throws InvalidRequestException if the text cannot be a context
     */
    public static Context decode(String text) {
        if (text.isEmpty()) {
            return EMPTY;
        }
        if (!TEXT.matcher(text).matches()) {
            throw new InvalidRequestException("This text is not a context", null, null);
        }
        return new Context(text);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Context context && text.equals(context.text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }

    @Override
    public String toString() {
        return text.isEmpty() ? "empty context" : "context " + text;
    }
}
