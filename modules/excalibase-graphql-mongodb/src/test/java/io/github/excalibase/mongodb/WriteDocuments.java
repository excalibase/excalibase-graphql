package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.InsertPermission;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PresetValue;
import io.github.excalibase.permissions.SelectPermission;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.permissions.UpdatePermission;
import io.github.excalibase.rls.UserContext;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Permission documents and callers for the write tests: the orders collection, one role per table entry. */
final class WriteDocuments {

    static final String USER_ID_VARIABLE = "x-excalibase-user-id";
    static final String OWNER = "owner";

    private WriteDocuments() {}

    static PermissionSet document(TablePermissions... tables) {
        return new PermissionSet("p1", 1, List.of(tables), List.of(), List.of());
    }

    static ColumnCompare ownedByCaller() {
        return new ColumnCompare(OWNER, ComparisonOperator.EQ, new SessionVariable(USER_ID_VARIABLE));
    }

    static SelectPermission select(BoolExp filter) {
        return new SelectPermission(filter, ColumnSet.ALL, null, false);
    }

    static InsertPermission insert(BoolExp check, ColumnSet columns, Map<String, PresetValue> set) {
        return new InsertPermission(check, columns, set);
    }

    static UpdatePermission update(BoolExp filter, BoolExp check, ColumnSet columns, Map<String, PresetValue> set) {
        return new UpdatePermission(filter, check, columns, set);
    }

    static TablePermissions table(String database, String role, SelectPermission select, InsertPermission insert,
                                  UpdatePermission update, DeletePermission delete) {
        return new TablePermissions(database + ".orders", role, Optional.ofNullable(select), Optional.ofNullable(insert),
                Optional.ofNullable(update), Optional.ofNullable(delete));
    }

    static UserContext caller(String role, String userId, boolean bypass) {
        return caller(Set.of(role), userId, bypass);
    }

    static UserContext caller(Set<String> roles, String userId, boolean bypass) {
        Map<String, String> variables = new HashMap<>();
        if (userId != null) {
            variables.put(USER_ID_VARIABLE, userId);
        }
        return new UserContext() {
            @Override public String userId() { return userId; }
            @Override public String tenantId() { return null; }
            @Override public Set<String> roles() { return roles; }
            @Override public Set<String> groupIds() { return Set.of(); }
            @Override public Object resolveVariable(String name) { return variables.get(name); }
            @Override public boolean bypassesPermissions() { return bypass; }
        };
    }

    static UserContext caller(String role, String userId) {
        return caller(role, userId, false);
    }
}
