package io.github.excalibase.mongodb;

import io.github.excalibase.rls.MaskMode;
import io.github.excalibase.rls.MaskingPlan;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import io.github.excalibase.rls.UserContext;

/** What one caller may see of every collection: the part of the schema that depends on column rules. */
record MaskView(Map<String, MaskingPlan> plans, Map<String, Access> access) {

    MaskView {
        plans = Map.copyOf(plans);
        access = Map.copyOf(access);
    }

    /** The service role sees every declared field: no column rule applies to it. */
    static MaskView of(Catalog catalog, ColumnSecurity columns, RowSecurity rows, WriteSecurity writes, UserContext caller) {
        Map<String, MaskingPlan> plans = new LinkedHashMap<>();
        Map<String, Access> access = new LinkedHashMap<>();
        catalog.all().forEach(def -> {
            plans.put(def.name(), caller.bypassesPermissions() ? new MaskingPlan(Set.of(), Map.of(), Map.of())
                    : columns.plan(def.name(), caller));
            access.put(def.name(), Access.of(def, caller, rows, writes));
        });
        return new MaskView(plans, access);
    }

    Access access(CollectionDef def) {
        return access.get(def.name());
    }

    /** Fields that may be selected: everything but what is hidden. */
    Set<String> selectable(CollectionDef def) {
        Set<String> fields = new TreeSet<>(def.fields().keySet());
        fields.removeAll(plan(def).hidden());
        fields.add(CollectionDef.ID_FIELD);
        return fields;
    }

    /** Fields a request may filter or order by. A masked field is excluded too: filtering by it would reveal it. */
    Set<String> filterable(CollectionDef def) {
        Set<String> fields = selectable(def);
        fields.removeAll(plan(def).masked().keySet());
        return fields;
    }

    /**
     * Whether the caller's schema carries the relation: the target is readable, and the column that ties the two is
     * one the caller sees as it is. A hidden or masked tie would let a caller learn through the relation what the
     * column rule keeps from them.
     */
    boolean follows(CollectionDef def, CollectionDef target, Relation relation) {
        if (!access(target).read()) {
            return false;
        }
        if (relation.readsOwnColumn()) {
            return !plan(def).hidden().contains(relation.field()) && !plan(def).masked().containsKey(relation.field());
        }
        return filterable(target).contains(relation.field());
    }

    Set<String> nulled(CollectionDef def) {
        Set<String> fields = new TreeSet<>();
        plan(def).masked().forEach((field, mode) -> {
            if (mode == MaskMode.NULL && !plan(def).hidden().contains(field)) {
                fields.add(field);
            }
        });
        return fields;
    }

    /** Identifies the schema this view needs; callers with the same rules share one. */
    String key() {
        StringBuilder key = new StringBuilder();
        new TreeSet<>(plans.keySet()).forEach(name -> key.append(name).append(':')
                .append(new TreeSet<>(plans.get(name).hidden())).append(new TreeSet<>(plans.get(name).masked().keySet()))
                .append(access.get(name).signature()).append(';'));
        return key.toString();
    }

    private MaskingPlan plan(CollectionDef def) {
        return plans.get(def.name());
    }
}
