package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.InsertPermission;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.PresetValue;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.permissions.UpdatePermission;
import io.github.excalibase.rls.Assignment;
import io.github.excalibase.rls.FieldType;
import io.github.excalibase.rls.LogicOperator;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.Rule;
import io.github.excalibase.rls.RuleOperator;
import io.github.excalibase.rls.VariableResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.github.excalibase.mongodb.PermissionTranslator.CLAIM_CLOSE;
import static io.github.excalibase.mongodb.PermissionTranslator.CLAIM_OPEN;
import static io.github.excalibase.mongodb.PermissionTranslator.PERMISSION_ON;
import static io.github.excalibase.mongodb.PermissionTranslator.refuse;

/**
 * The insert, update and delete permissions of a document, as grants and policies. Row filters of an update or
 * delete go into the shared policy list that {@link RowSecurity} compiles to a match stage; checks stay apart,
 * because they are judged in memory on the document a write would leave behind. A rule that cannot be enforced
 * exactly is refused, as it is for reads.
 */
final class WriteTranslation {

    private final List<WriteGrant> grants = new ArrayList<>();
    private final List<Policy> insertChecks = new ArrayList<>();
    private final List<Policy> updateChecks = new ArrayList<>();

    WriteRules rules() {
        return new WriteRules(grants, insertChecks, updateChecks);
    }

    /** @param filters the policy list the row filters of updates and deletes are added to */
    void add(CollectionDef def, TablePermissions table, List<Policy> filters) {
        String where = PERMISSION_ON + table.table() + "\" for role " + table.role() + ": ";
        Assignment role = Assignment.role(table.role());
        table.insert().ifPresent(insert -> insert(def, table, insert, role, where));
        table.update().ifPresent(update -> update(def, table, update, filters, role, where));
        table.delete().ifPresent(delete -> delete(def, table, delete, filters, role, where));
    }

    private void insert(CollectionDef def, TablePermissions table, InsertPermission insert, Assignment role, String where) {
        grants.add(new WriteGrant(def.name(), table.role(), Operation.INSERT, columns(def, insert.columns(), true, where),
                presets(def, insert.set(), where)));
        insertChecks.add(policy(def, table, Operation.INSERT, insert.check(), role, where));
    }

    private void update(CollectionDef def, TablePermissions table, UpdatePermission update, List<Policy> filters,
                        Assignment role, String where) {
        grants.add(new WriteGrant(def.name(), table.role(), Operation.UPDATE, columns(def, update.columns(), false, where),
                presets(def, update.set(), where)));
        filters.add(policy(def, table, Operation.UPDATE, update.filter(), role, where));
        updateChecks.add(policy(def, table, Operation.UPDATE, update.check(), role, where));
    }

    private void delete(CollectionDef def, TablePermissions table, DeletePermission delete, List<Policy> filters,
                        Assignment role, String where) {
        grants.add(new WriteGrant(def.name(), table.role(), Operation.DELETE, Set.of(), Map.of()));
        filters.add(policy(def, table, Operation.DELETE, delete.filter(), role, where));
    }

    /**
     * One ALLOW policy for the operation. An expression no document can satisfy ({@code _or: []}) becomes a policy
     * that matches nothing, never a missing one: with no policy at all the operation would not be governed.
     */
    private static Policy policy(CollectionDef def, TablePermissions table, Operation operation, BoolExp expression,
                                 Assignment role, String where) {
        PermissionTranslator.Shape shape = PermissionTranslator.shape(expression, where);
        List<Rule> rules;
        LogicOperator logic = LogicOperator.AND;
        if (shape == null) {
            rules = List.of(new Rule(CollectionDef.ID_FIELD, FieldType.STRING, RuleOperator.IS_NULL, null),
                    PermissionTranslator.isNotNull(CollectionDef.ID_FIELD));
        } else {
            logic = shape.logic();
            rules = shape.compares().isEmpty() ? List.of(PermissionTranslator.isNotNull(CollectionDef.ID_FIELD))
                    : shape.compares().stream().map(compare -> PermissionTranslator.rule(def, compare, where)).toList();
        }
        String name = "perm-" + table.table() + "-" + table.role() + "-" + operation.name().toLowerCase(Locale.ROOT);
        return new Policy(name, name, def.name(), PolicyEffect.ALLOW, Set.of(operation), logic, 0, true, rules, List.of(role));
    }

    /** The fields a role may name; the id only on insert, because a stored id never changes. */
    private static Set<String> columns(CollectionDef def, ColumnSet columns, boolean idAllowed, String where) {
        Set<String> names = new LinkedHashSet<>();
        if (columns.all()) {
            names.addAll(def.fields().keySet());
            if (idAllowed) {
                names.add(CollectionDef.ID_FIELD);
            }
            return names;
        }
        for (String name : columns.names()) {
            String field = CollectionDef.MONGO_ID.equals(name) ? CollectionDef.ID_FIELD : name;
            if (!def.declares(field)) {
                throw refuse(where, "column \"" + name + "\" is not declared on " + def.name());
            }
            if (CollectionDef.ID_FIELD.equals(field) && !idAllowed) {
                throw refuse(where, "the id of a stored document cannot be updated: remove \"" + name + "\" from the columns");
            }
            names.add(field);
        }
        return names;
    }

    private static Map<String, String> presets(CollectionDef def, Map<String, PresetValue> set, String where) {
        Map<String, String> presets = new LinkedHashMap<>();
        set.forEach((field, value) -> {
            if (!def.fields().containsKey(field)) {
                throw refuse(where, "a preset on \"" + field + "\", which " + def.name() + " does not declare as a field "
                        + "(the id cannot be preset)");
            }
            presets.put(field, presetText(def.kindOf(field), field, value, where));
        });
        return presets;
    }

    private static String presetText(FieldKind kind, String field, PresetValue value, String where) {
        if (value instanceof SessionVariable variable) {
            return CLAIM_OPEN + variable.name() + CLAIM_CLOSE;
        }
        String text = PermissionTranslator.scalar(kind, field, ((Literal) value).value(), where);
        try {
            ValueCodec.toBson(kind, new VariableResolver(null).resolve(text, kind.ruleType()), field);
        } catch (RuntimeException _) {
            throw refuse(where, "the preset on \"" + field + "\" is not a valid " + kind);
        }
        return text;
    }
}
