package io.github.excalibase.mongodb;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.Objects;

/**
 * A collection as declared in configuration.
 *
 * @param idKind the type of {@code _id}; the GraphQL field is {@code id}
 * @param fields every other readable field, in declaration order
 * @param relations the declared relations to other collections, by the nested field name
 */
public record CollectionDef(String name, FieldKind idKind, Map<String, FieldKind> fields, Map<String, Relation> relations) {

    public static final String ID_FIELD = "id";
    public static final String MONGO_ID = "_id";

    public CollectionDef {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(idKind, "idKind");
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        relations = Collections.unmodifiableMap(new LinkedHashMap<>(relations));
    }

    public CollectionDef(String name, FieldKind idKind, Map<String, FieldKind> fields) {
        this(name, idKind, fields, Map.of());
    }

    /** Every column a column rule may name: the declared fields and the arrays of ids that relations read. */
    public Set<String> columns() {
        Set<String> columns = new LinkedHashSet<>(fields.keySet());
        relations.values().stream().filter(relation -> relation.kind() == Relation.Kind.MANY)
                .forEach(relation -> columns.add(relation.field()));
        return columns;
    }

    /** Whether a column rule may name this field: a declared field, or the array a relation reads. */
    public boolean hasColumn(String column) {
        return columns().contains(column);
    }

    /** The kind of a GraphQL-side field name, {@code id} included. */
    public FieldKind kindOf(String field) {
        return ID_FIELD.equals(field) ? idKind : fields.get(field);
    }

    public boolean declares(String field) {
        return ID_FIELD.equals(field) || fields.containsKey(field);
    }

    /** The document key a GraphQL-side field is stored under. */
    public static String storedName(String field) {
        return ID_FIELD.equals(field) ? MONGO_ID : field;
    }
}
