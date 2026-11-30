package io.github.excalibase.mongodb;

import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.UserContext;

import java.util.Optional;
import java.util.TreeSet;

/**
 * What one caller may do with one collection, and so which of its names the caller's schema may carry. A collection
 * the caller can neither read nor write is not in the schema at all. Update and delete choose their documents through
 * the select filter, so a role that cannot read has neither.
 */
record Access(boolean read, Optional<WriteGrant> insert, Optional<WriteGrant> update, Optional<WriteGrant> delete) {

    static Access of(CollectionDef def, UserContext caller, RowSecurity rows, WriteSecurity writes) {
        boolean read = rows.permits(def.name(), caller, Operation.SELECT);
        return new Access(read, writes.grant(def, caller, Operation.INSERT),
                read ? writes.grant(def, caller, Operation.UPDATE) : Optional.empty(),
                read ? writes.grant(def, caller, Operation.DELETE) : Optional.empty());
    }

    /** Whether the collection has any name in the caller's schema. */
    boolean visible() {
        return read || insert.isPresent();
    }

    /** What makes this schema differ from another caller's. */
    String signature() {
        return (read ? "r" : "-") + columns(insert, "i") + columns(update, "u") + (delete.isPresent() ? "d" : "-");
    }

    private static String columns(Optional<WriteGrant> grant, String mark) {
        return grant.map(g -> mark + new TreeSet<>(g.settable())).orElse("-");
    }
}
