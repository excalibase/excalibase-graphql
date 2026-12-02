package io.github.excalibase.spi;

import java.util.List;

/**
 * A collection a document database serves, as the console's schema page shows it.
 *
 * @param fields every declared field, the key first
 */
public record DocumentCollection(String name, List<Field> fields) {

    /**
     * @param type a column type name the console already knows from SQL ({@code int4}, {@code text}, {@code bool}, ...)
     * @param key whether this is the document's own id
     * @param ruleOperators the comparisons a row rule may make on it ({@code _eq}, ...), in rule grammar
     * @param ruleInput the kind of value a rule compares it with: {@code number}, {@code boolean} or {@code text}
     */
    public record Field(String name, String type, boolean key, List<String> ruleOperators, String ruleInput) {
        public Field {
            ruleOperators = List.copyOf(ruleOperators);
        }
    }

    public DocumentCollection {
        fields = List.copyOf(fields);
    }
}
