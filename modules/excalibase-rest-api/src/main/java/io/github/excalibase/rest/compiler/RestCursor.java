package io.github.excalibase.rest.compiler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * A REST page's position: the {@code order} it was made for, as the request wrote it, and the last row's values of
 * that order's columns and then of the key columns that end it, each the database's own text of it (null for an
 * empty value). Written as {@code ck2.} and base64url of {@code {"o": order, "v": [texts]}}.
 */
public record RestCursor(String order, List<String> values) {

    public static final String OTHER_ORDER = "This cursor was made for another order; start again without after.";
    public static final String TYPE_REFUSED = "Rows cannot be paged by this column's type; page with limit and offset.";
    public static final String TOO_LONG = "This value is too long to page by; page with limit and offset.";
    public static final String NO_KEY = "This table has no key you can read; page with limit and offset.";

    /** A longer cursor would not fit in the request line that brings it back. */
    static final int MAX_LENGTH = 6000;

    private static final String PREFIX = "ck2.";
    /** A form that was never answered by a released engine, and is not a plain value either. */
    private static final String EARLIER_PREFIX = "ck1.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Whether {@code after} is meant as a cursor, well formed or not; every other text is a plain value. */
    public static boolean isCursor(String after) {
        return after.startsWith(PREFIX) || after.startsWith(EARLIER_PREFIX);
    }

    /**
     * The texts of row {@code index} of a page whose {@code pageKeys} the database answered: a JSON array holding,
     * for each row, the array of its order and key values. Empty when the page has no such row.
     */
    static Optional<List<String>> valuesOfRow(Object pageKeys, int index) {
        if (pageKeys == null || index < 0) return Optional.empty();
        try {
            JsonNode rows = MAPPER.readTree(pageKeys.toString());
            return index < rows.size() ? Optional.of(texts(rows.get(index))) : Optional.empty();
        } catch (JsonProcessingException unreadable) {
            throw new IllegalStateException("the database's answer is not JSON", unreadable);
        }
    }

    /** The cursor {@code text} is, or empty when it is no well-formed one. */
    public static Optional<RestCursor> decode(String text) {
        if (text == null || !text.startsWith(PREFIX)) return Optional.empty();
        try {
            JsonNode cursor = MAPPER.readTree(Base64.getUrlDecoder().decode(text.substring(PREFIX.length())));
            if (cursor == null || cursor.size() != 2 || !cursor.path("o").isTextual() || !cursor.path("v").isArray()) {
                return Optional.empty();
            }
            return Optional.of(new RestCursor(cursor.get("o").asText(), texts(cursor.get("v"))));
        } catch (IllegalArgumentException | IOException _) {
            return Optional.empty();
        }
    }

    /** Each element's text, or null; IllegalArgumentException for an element that is neither. */
    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        for (JsonNode element : array) {
            if (!element.isTextual() && !element.isNull()) {
                throw new IllegalArgumentException("A cursor holds texts only");
            }
            texts.add(element.isNull() ? null : element.asText());
        }
        return texts;
    }

    /** This cursor as text, the form {@link #decode} reads. */
    public String encode() {
        var cursor = MAPPER.createObjectNode().put("o", order);
        var array = cursor.putArray("v");
        values.forEach(array::add);
        try {
            return PREFIX + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(MAPPER.writeValueAsString(cursor).getBytes(StandardCharsets.UTF_8));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
