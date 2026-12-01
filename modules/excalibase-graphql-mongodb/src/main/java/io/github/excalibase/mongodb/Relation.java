package io.github.excalibase.mongodb;

import java.util.Objects;

/**
 * A declared relation from one collection to another. Documents carry no foreign keys the database knows about, so
 * a relation exists only because the configuration says so.
 *
 * @param name the nested field it appears as
 * @param to the target collection
 * @param kind how the two collections are tied
 * @param field ONE: this collection's field holding the target's {@code _id}; MANY: this collection's array of target
 *              ids; BACK: the target's field holding this document's {@code _id}
 */
public record Relation(String name, String to, Kind kind, String field) {

    /** How the ids are held. */
    public enum Kind {
        /** A scalar field holds the id of one target document. */
        ONE,
        /** An array field holds the ids of many target documents. */
        MANY,
        /** The target's scalar field holds the id of this document: the other side of a ONE. */
        BACK
    }

    public Relation {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(field, "field");
    }

    /** Whether the nested field is a list. */
    public boolean list() {
        return kind != Kind.ONE;
    }

    /** Whether the ids are read off this collection's own document; a BACK relation reads the target's instead. */
    public boolean readsOwnColumn() {
        return kind != Kind.BACK;
    }
}
