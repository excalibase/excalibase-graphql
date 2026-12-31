package io.github.excalibase.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * A request's {@code Prefer} header (RFC 7240): every line of it, names in any case, values as written, quoted or not.
 * The first of a repeated preference counts, except where a later one holds a write back: {@code tx=rollback} wherever
 * it stands, and the lowest {@code max-affected}. Unknown preferences are ignored. One that was meant to hold a write
 * back and cannot be read is reported, so the write is refused instead of saved.
 */
public final class Preferences {

    private static final String TX = "tx";
    private static final String MAX_AFFECTED = "max-affected";
    private static final String RESOLUTION = "resolution";

    private record Preference(String name, String value) {
    }

    private final List<Preference> all = new ArrayList<>();
    private String problem;

    private Preferences() {
    }

    /** {@code lines}: the header's lines, in the order they were sent. */
    public static Preferences read(List<String> lines) {
        Preferences preferences = new Preferences();
        lines.forEach(preferences::readLine);
        preferences.checkHoldingValues();
        return preferences;
    }

    /** Why a write must be refused; empty when every preference that holds one back can be read. */
    public Optional<String> problem() {
        return Optional.ofNullable(problem);
    }

    /** Refuses the request when {@link #problem()} names a reason. */
    public Preferences requireReadable() {
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        return this;
    }

    /**
     * What asks to hold a write back: a trial, a cap, or a preference that may be either and cannot be read. Empty when
     * nothing does. A place that cannot keep it refuses the write before anything runs.
     */
    public Optional<String> holdsBack() {
        if (rollback()) {
            return Optional.of(TX + "=rollback");
        }
        if (problem != null) {
            return Optional.of("tx or max-affected written so that it cannot be read");
        }
        return capped() ? Optional.of(MAX_AFFECTED) : Optional.empty();
    }

    public boolean rollback() {
        return all.stream().anyMatch(preference -> preference.equals(new Preference(TX, "rollback")));
    }

    public boolean representation() {
        return first("return").equals("representation");
    }

    public boolean countExact() {
        return first("count").equals("exact");
    }

    public boolean mergeDuplicates() {
        return all.contains(new Preference(RESOLUTION, "merge-duplicates"));
    }

    public boolean ignoreDuplicates() {
        return all.contains(new Preference(RESOLUTION, "ignore-duplicates"));
    }

    /** Whether any cap is asked for, readable or not. */
    public boolean capped() {
        return all.stream().anyMatch(preference -> preference.name().equals(MAX_AFFECTED) && !preference.value().isEmpty());
    }

    /** The lowest cap asked for; a cap that is not a non-negative 32-bit integer refuses the request. */
    public OptionalInt maxAffected() {
        return all.stream()
                .filter(preference -> preference.name().equals(MAX_AFFECTED) && !preference.value().isEmpty())
                .mapToInt(preference -> cap(preference.value()))
                .min();
    }

    private static int cap(String value) {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= 0) {
                return parsed;
            }
        } catch (NumberFormatException _) {
            // refused below with the preference named, never the parser's message
        }
        throw new IllegalArgumentException("Invalid Prefer: max-affected must be a non-negative integer");
    }

    private String first(String name) {
        return all.stream().filter(preference -> preference.name().equals(name))
                .map(Preference::value).findFirst().orElse("");
    }

    private void checkHoldingValues() {
        if (all.stream().anyMatch(p -> p.name().equals(TX) && !p.value().equals("rollback") && !p.value().equals("commit"))) {
            refuse("Invalid Prefer: tx must be commit or rollback");
        }
        // An empty variable in a script must not turn a capped write into one without a cap.
        if (all.contains(new Preference(MAX_AFFECTED, ""))) {
            refuse("Invalid Prefer: max-affected needs a number");
        }
    }

    private void refuse(String reason) {
        if (problem == null) {
            problem = reason;
        }
    }

    /**
     * Splits one line at its commas and each preference at its semicolons. A quote that opens a value keeps both
     * inside it.
     */
    private void readLine(String line) {
        // A byte that is no visible ASCII counts as a space, so none beside a name can hide what it asks.
        String text = line.replaceAll("[^\\x20-\\x7e\\t]", " ");
        StringBuilder part = new StringBuilder();
        boolean quoted = false;
        boolean valueStarts = false;
        boolean inValue = false;
        boolean parameter = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                part.append(c);
                if (c == '\\' && i + 1 < text.length()) {
                    part.append(text.charAt(++i));
                } else if (c == '"') {
                    quoted = false;
                }
            } else if (c == ',' || c == ';') {
                add(part.toString(), parameter);
                part.setLength(0);
                parameter = c == ';';
                valueStarts = false;
                inValue = false;
            } else {
                part.append(c);
                quoted = valueStarts && c == '"';
                valueStarts = isBeforeValue(c, valueStarts, inValue);
                inValue |= c == '=';
            }
        }
        add(part.toString(), parameter);
        if (quoted) {
            refuse("Invalid Prefer: a quoted value is not closed");
        }
    }

    /** Whether the value is still to come after {@code c}: the first equals sign, or white space behind it. */
    private static boolean isBeforeValue(char c, boolean valueStarts, boolean inValue) {
        return (c == '=' && !inValue) || (valueStarts && Character.isWhitespace(c));
    }

    /** {@code parameter}: the part follows a semicolon, so it qualifies a preference and is not one itself. */
    private void add(String part, boolean parameter) {
        int equals = part.indexOf('=');
        String name = (equals < 0 ? part : part.substring(0, equals)).strip().toLowerCase(Locale.ROOT);
        String raw = equals < 0 ? "" : part.substring(equals + 1).strip();
        String value = unquoted(raw);
        String bare = name.replace("\"", "").replace("'", "").strip();
        String buried = holdingWord(bare);
        if (buried == null) {
            buried = holdingWord(behindTheValue(raw).toLowerCase(Locale.ROOT));
        }
        if (buried != null && (parameter || !buried.equals(name))) {
            refuse("Invalid Prefer: send " + buried
                    + " as a preference of its own, separated by a comma, without quotes around it");
        } else if (!parameter && !name.isEmpty()) {
            all.add(new Preference(name, value));
        }
    }

    /** What stands behind a value where only a comma may follow: a forgotten comma leaves the next preference there. */
    private static String behindTheValue(String raw) {
        if (raw.startsWith("\"")) {
            return raw.replaceFirst("^\"(?:[^\"\\\\]|\\\\.)*+\"", "");
        }
        if (raw.indexOf('=') >= 0) {
            return raw;
        }
        int space = raw.indexOf(' ') < 0 ? raw.indexOf('\t') : raw.indexOf(' ');
        return space < 0 ? "" : raw.substring(space);
    }

    /** {@code tx} or {@code max-affected} when one of them is a word of {@code text}, up to its {@code =}; else null. */
    private static String holdingWord(String text) {
        for (String word : text.strip().split("\\s+")) {
            int equals = word.indexOf('=');
            String name = equals < 0 ? word : word.substring(0, equals);
            if (name.equals(TX) || name.equals(MAX_AFFECTED)) {
                return name;
            }
        }
        return null;
    }

    private static String unquoted(String value) {
        if (value.length() < 2 || value.charAt(0) != '"' || value.charAt(value.length() - 1) != '"') {
            return value;
        }
        return value.substring(1, value.length() - 1).replaceAll("\\\\(.)", "$1");
    }
}
