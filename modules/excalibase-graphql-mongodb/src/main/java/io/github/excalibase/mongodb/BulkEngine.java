package io.github.excalibase.mongodb;

import io.github.excalibase.rls.UserContext;
import org.bson.Document;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes of many documents for REST: a bulk insert and a change or removal by filter. It adds nothing of its own to
 * what a caller may do: the grant, the row filter, the checks and the presets are {@link MongoWrites}', and the
 * request's filter is compiled by the same {@link WhereCompiler} over the fields the caller may filter by.
 */
final class BulkEngine implements MongoRest.BulkWrites {

    private final MongoWrites mutations;
    private final WhereCompiler where;

    BulkEngine(MongoWrites mutations, WhereCompiler where) {
        this.mutations = mutations;
        this.where = where;
    }

    @Override
    public List<String> insertMany(CollectionDef def, UserContext caller, List<Map<String, Object>> inputs) {
        return mutations.insertMany(def, caller, inputs).stream().map(ValueCodec::formatId).toList();
    }

    @Override
    public List<String> updateWhere(CollectionDef def, MaskView view, UserContext caller, Map<String, Object> filter,
                                    Map<String, Object> input, int cap) {
        Cond user = where.compile(def, view.filterable(def), filter);
        return mutations.updateWhere(def, caller, user, input, cap).stream().map(ValueCodec::formatId).toList();
    }

    @Override
    public List<Map<String, Object>> deleteWhere(CollectionDef def, MaskView view, UserContext caller,
                                                 Map<String, Object> filter, int cap, boolean returned) {
        Cond user = where.compile(def, view.filterable(def), filter);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Document removed : mutations.deleteWhere(def, caller, user, cap, returned)) {
            rows.add(row(def, view, removed));
        }
        return rows;
    }

    /** A removed document as the caller's column rules show it: hidden fields left out, masked ones null. */
    private static Map<String, Object> row(CollectionDef def, MaskView view, Document removed) {
        Set<String> selectable = view.selectable(def);
        Set<String> nulled = view.nulled(def);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(CollectionDef.ID_FIELD, ValueCodec.formatId(removed.get(CollectionDef.MONGO_ID)));
        for (String field : def.fields().keySet()) {
            if (selectable.contains(field)) {
                row.put(field, nulled.contains(field) ? null : MongoQueryEngine.shown(removed.get(field)));
            }
        }
        return row;
    }
}
