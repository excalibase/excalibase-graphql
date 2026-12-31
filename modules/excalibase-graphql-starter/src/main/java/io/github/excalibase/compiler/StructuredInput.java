package io.github.excalibase.compiler;

import io.github.excalibase.ArrayColumns;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.schema.SchemaInfo;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A JSON object or list sent for a column. Bound as it is, it would be stored as Java's own notation ({@code {a=1}}) or
 * its bytes, so every column takes it only when it is listed here; a type added later refuses it.
 */
public final class StructuredInput {

    private static final Set<String> JSON = Set.of("json", "jsonb");
    /** The types Postgres reads {@code [1, 2]} as; every range type does too. */
    private static final Set<String> READ_FROM_A_LIST = Set.of("vector", "halfvec");
    private static final String KEYS_AND_VALUES = "hstore";

    private StructuredInput() {
    }

    /** {@code value}, or a refusal naming {@code column} when its {@code type} holds no object or list. */
    public static Object require(SchemaInfo schema, String column, String type, Object value) {
        boolean object = value instanceof Map<?, ?>;
        if (type == null || !(object || value instanceof List<?>)) return value;
        String name = type.toLowerCase(Locale.ROOT);
        boolean fits = JSON.contains(name) || (object ? KEYS_AND_VALUES.equals(name)
                : ArrayColumns.isArray(name) || name.endsWith("range") || schema.getRangeTypes().contains(type) || READ_FROM_A_LIST.contains(name));
        if (fits) return value;
        throw new DataErrorException(DataError.invalidValue(column, "Invalid value for column '" + column + "': a column of type "
                + name + " cannot hold " + (object ? "an object" : "a list")));
    }
}
