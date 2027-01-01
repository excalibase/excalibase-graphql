package io.github.excalibase.rls;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static java.util.Map.entry;

/**
 * The words that mean true or false, as Postgres reads a boolean: true, t, yes, y, on, 1 and false, f, no, n, off,
 * 0, in any case, with surrounding spaces ignored. Any other text is not a boolean.
 */
public final class BooleanWords {

    private static final Map<String, Boolean> WORDS = Map.ofEntries(
            entry("true", true), entry("t", true), entry("yes", true), entry("y", true), entry("on", true),
            entry("1", true), entry("false", false), entry("f", false), entry("no", false), entry("n", false),
            entry("off", false), entry("0", false));

    private BooleanWords() {
    }

    /** The value {@code text} names, or empty when it is null or not one of the words. */
    public static Optional<Boolean> read(String text) {
        return text == null ? Optional.empty() : Optional.ofNullable(WORDS.get(text.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * The value {@code text} names.
     *
     * @throws IllegalArgumentException when it is not one of the words
     */
    public static boolean parse(String text) {
        return read(text).orElseThrow(() -> new IllegalArgumentException("Not a boolean"));
    }
}
