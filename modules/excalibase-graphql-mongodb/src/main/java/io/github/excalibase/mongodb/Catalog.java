package io.github.excalibase.mongodb;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** The collections the engine serves: exactly the ones declared, nothing is discovered. */
public final class Catalog {

    private static final String RELATION = "Relation ";
    private static final Pattern GRAPHQL_NAME = Pattern.compile("[A-Za-z]\\w{0,62}");

    private static final Set<FieldKind> ID_KINDS =
            EnumSet.of(FieldKind.OBJECT_ID, FieldKind.STRING, FieldKind.INT, FieldKind.LONG);

    private final Map<String, CollectionDef> collections;

    private Catalog(Map<String, CollectionDef> collections) {
        this.collections = Collections.unmodifiableMap(new LinkedHashMap<>(collections));
        collections.values().forEach(def -> def.relations().values().forEach(relation -> checkRelation(def, relation)));
    }

    /** A relation that could not be followed correctly is refused when the engine starts, never at the first request. */
    private void checkRelation(CollectionDef def, Relation relation) {
        String where = def.name() + "." + relation.name();
        CollectionDef target = collections.get(relation.to());
        if (target == null) {
            throw new IllegalStateException(RELATION + where + " points at \"" + relation.to()
                    + "\", which is not a declared collection");
        }
        switch (relation.kind()) {
            case ONE -> requireIdColumn(where, def.fields().get(relation.field()), relation.field(), target);
            case MANY -> requireUndeclared(where, def, relation.field());
            case BACK -> requireIdColumn(where, target.fields().get(relation.field()), relation.field(), def);
        }
    }

    /** An array of ids is read off the document, so it cannot also be a declared scalar field. */
    private static void requireUndeclared(String where, CollectionDef def, String column) {
        if (def.fields().containsKey(column)) {
            throw new IllegalStateException(RELATION + where + ": \"" + column
                    + "\" is a declared field, and an array of ids is not one");
        }
    }

    /** The column must exist and hold the very kind of id the collection it points at is stored under. */
    private static void requireIdColumn(String where, FieldKind kind, String column, CollectionDef idOwner) {
        if (kind == null) {
            throw new IllegalStateException(RELATION + where + ": \"" + column + "\" is not a declared field");
        }
        if (kind != idOwner.idKind()) {
            throw new IllegalStateException(RELATION + where + ": \"" + column + "\" is " + kind + " but the ids of "
                    + idOwner.name() + " are " + idOwner.idKind());
        }
    }

    public static Catalog of(CollectionDef... defs) {
        Map<String, CollectionDef> byName = new LinkedHashMap<>();
        for (CollectionDef def : defs) {
            byName.put(def.name(), def);
        }
        return new Catalog(byName);
    }

    @SuppressWarnings("unchecked")
    public static Catalog fromSettings(Map<String, Object> settings) {
        if (!(settings.get("collections") instanceof List<?> declared) || declared.isEmpty()) {
            throw new IllegalStateException("No collections declared: set \"collections\" with each collection's fields");
        }
        Map<String, CollectionDef> byName = new LinkedHashMap<>();
        for (Object entry : declared) {
            if (!(entry instanceof Map<?, ?> raw)) {
                throw new IllegalStateException("A collection must be an object with name, id and fields");
            }
            CollectionDef def = parse((Map<String, Object>) raw);
            if (byName.put(def.name(), def) != null) {
                throw new IllegalStateException("Collection \"" + def.name() + "\" is declared twice");
            }
        }
        return new Catalog(byName);
    }

    private static CollectionDef parse(Map<String, Object> raw) {
        String name = String.valueOf(raw.get("name"));
        requireName("collection", name);
        FieldKind idKind = raw.get("id") == null ? FieldKind.OBJECT_ID : kind(name, "id", raw.get("id"));
        if (!ID_KINDS.contains(idKind)) {
            throw new IllegalStateException(name + ".id: an id is an objectId, string, int or long, not " + idKind);
        }
        Map<String, FieldKind> fields = new LinkedHashMap<>();
        if (raw.get("fields") instanceof Map<?, ?> declared) {
            declared.forEach((field, type) -> {
                String fieldName = String.valueOf(field);
                requireName("field of " + name, fieldName);
                if (CollectionDef.ID_FIELD.equals(fieldName)) {
                    throw new IllegalStateException("Collection " + name + " declares a field \"id\", which is the id: "
                            + "declare the id type with \"id\" instead");
                }
                fields.put(fieldName, kind(name, fieldName, type));
            });
        }
        return new CollectionDef(name, idKind, fields, relations(name, fields, raw.get("relations")));
    }

    private static Map<String, Relation> relations(String collection, Map<String, FieldKind> fields, Object declared) {
        Map<String, Relation> relations = new LinkedHashMap<>();
        if (declared == null) {
            return relations;
        }
        if (!(declared instanceof Map<?, ?> byName)) {
            throw new IllegalStateException(collection + ".relations must be an object of relation name to its declaration");
        }
        byName.forEach((key, value) -> {
            String name = String.valueOf(key);
            requireName("relation of " + collection, name);
            if (CollectionDef.ID_FIELD.equals(name) || fields.containsKey(name)) {
                throw new IllegalStateException(RELATION + collection + "." + name + " has the name of a field");
            }
            if (!(value instanceof Map<?, ?> raw)) {
                throw new IllegalStateException(RELATION + collection + "." + name + " must be an object with to and "
                        + "field or mappedBy");
            }
            relations.put(name, relation(collection, name, raw));
        });
        return relations;
    }

    private static Relation relation(String collection, String name, Map<?, ?> raw) {
        String where = collection + "." + name;
        Object to = raw.get("to");
        Object field = raw.get("field");
        Object mappedBy = raw.get("mappedBy");
        if (to == null || (field == null) == (mappedBy == null)) {
            throw new IllegalStateException(RELATION + where + " needs \"to\" and exactly one of \"field\" "
                    + "(this collection holds the ids) or \"mappedBy\" (the other collection holds this one's id)");
        }
        boolean array = Boolean.TRUE.equals(raw.get("array"));
        if (array && field == null) {
            throw new IllegalStateException(RELATION + where + ": \"array\" goes with \"field\", not \"mappedBy\"");
        }
        if (mappedBy != null) {
            return new Relation(name, String.valueOf(to), Relation.Kind.BACK, String.valueOf(mappedBy));
        }
        requireName("reference field of " + where, String.valueOf(field));
        return new Relation(name, String.valueOf(to), array ? Relation.Kind.MANY : Relation.Kind.ONE, String.valueOf(field));
    }

    private static FieldKind kind(String collection, String field, Object declared) {
        try {
            return FieldKind.parse(String.valueOf(declared));
        } catch (IllegalStateException e) {
            throw new IllegalStateException(collection + "." + field + ": " + e.getMessage(), e);
        }
    }

    private static void requireName(String what, String name) {
        if (!GRAPHQL_NAME.matcher(name).matches()) {
            throw new IllegalStateException("The " + what + " name \"" + name
                    + "\" is not usable: letters, digits and underscore only, starting with a letter");
        }
    }

    public Optional<CollectionDef> collection(String name) {
        return Optional.ofNullable(collections.get(name));
    }

    public Collection<CollectionDef> all() {
        return collections.values();
    }
}
