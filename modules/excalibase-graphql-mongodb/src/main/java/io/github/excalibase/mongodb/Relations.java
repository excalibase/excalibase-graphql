package io.github.excalibase.mongodb;

import graphql.schema.DataFetchingFieldSelectionSet;
import graphql.schema.SelectedField;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.UserContext;
import com.mongodb.MongoCommandException;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows declared relations for the nested fields a request asks for. Each relation field costs one query for the
 * whole level, not one per parent: the ids of every parent go to the target in a single {@code $in}. The query is the
 * target's own read pipeline, so its row filter is the first stage and its column rules shape the projection exactly as
 * if the caller had asked for that collection at the root.
 */
final class Relations {

    private static final Logger log = LoggerFactory.getLogger(Relations.class);

    /** A ceiling on the ids one level may send to the target, so a wide fan-out is refused instead of run. */
    static final int MAX_IDS = 10_000;

    /** What MongoDB and DocumentDB both answer for a pipeline stage they do not have; any other failure is not a missing stage. */
    private static final int UNRECOGNIZED_STAGE = 40324;

    private final Catalog catalog;
    private final RowSecurity rows;
    private final PipelineRunner runner;
    private final int maxRows;
    private volatile boolean windowed = true;

    Relations(Catalog catalog, RowSecurity rows, PipelineRunner runner, int maxRows) {
        this.catalog = catalog;
        this.rows = rows;
        this.runner = runner;
        this.maxRows = maxRows;
    }

    /** What the query reads of a collection: the fields asked for, and the columns the relations asked for hang on. */
    Projection projection(CollectionDef def, MaskView view, DataFetchingFieldSelectionSet selection) {
        Projection base = MongoQueryEngine.projection(def, view, selection);
        Set<String> select = new LinkedHashSet<>(base.select());
        Map<String, Integer> sliced = new LinkedHashMap<>();
        for (Ask ask : asked(def, view, selection).values()) {
            Relation relation = ask.relation();
            if (relation.kind() == Relation.Kind.MANY) {
                sliced.put(relation.field(), maxRows);
            } else {
                select.add(relation.readsOwnColumn() ? relation.field() : CollectionDef.ID_FIELD);
            }
        }
        return new Projection(select, base.nulled(), sliced);
    }

    /** The rows of the documents as the caller sees them, with every relation field they asked for filled in. */
    List<Map<String, Object>> rowsOf(CollectionDef def, List<Document> documents, DataFetchingFieldSelectionSet selection,
                                     UserContext caller, MaskView view) {
        List<Map<String, Object>> shaped = new ArrayList<>();
        for (Document document : documents) {
            shaped.add(MongoQueryEngine.row(def, document, selection));
        }
        asked(def, view, selection).forEach((key, ask) -> {
            Relation relation = ask.relation();
            CollectionDef target = catalog.collection(relation.to()).orElseThrow();
            Load load = new Load(relation, target, key, ask.field(), caller, view);
            switch (relation.kind()) {
                case ONE -> attachOne(load, documents, shaped);
                case MANY -> attachMany(load, documents, shaped);
                case BACK -> attachBack(load, documents, shaped);
            }
        });
        return shaped;
    }

    /** One relation field of the request: the same relation asked under two aliases is two asks, each with its own fields. */
    private record Ask(Relation relation, SelectedField field) {
    }

    /** What loading one relation field needs, and the key its value goes under in the parent's row. */
    private record Load(Relation relation, CollectionDef target, String key, SelectedField field, UserContext caller,
                        MaskView view) {
    }

    private Map<String, Ask> asked(CollectionDef def, MaskView view, DataFetchingFieldSelectionSet selection) {
        Map<String, Ask> asked = new LinkedHashMap<>();
        for (SelectedField field : selection.getImmediateFields()) {
            Relation relation = def.relations().get(field.getName());
            if (relation != null && view.follows(def, catalog.collection(relation.to()).orElseThrow(), relation)) {
                asked.put(field.getResultKey(), new Ask(relation, field));
            }
        }
        return asked;
    }

    private void attachOne(Load load, List<Document> documents, List<Map<String, Object>> shaped) {
        String column = load.relation().field();
        Set<Object> ids = new LinkedHashSet<>();
        documents.forEach(document -> addId(ids, document.get(column)));
        Map<Object, Map<String, Object>> found = fetch(load, ids);
        for (int i = 0; i < documents.size(); i++) {
            shaped.get(i).put(load.key(), found.get(documents.get(i).get(column)));
        }
    }

    private void attachMany(Load load, List<Document> documents, List<Map<String, Object>> shaped) {
        Set<Object> ids = new LinkedHashSet<>();
        List<List<Object>> perDocument = new ArrayList<>();
        for (Document document : documents) {
            List<Object> own = new ArrayList<>();
            if (document.get(load.relation().field()) instanceof List<?> stored) {
                stored.stream().limit(maxRows).forEach(id -> addId(own, id));
            }
            ids.addAll(own);
            perDocument.add(own);
        }
        Map<Object, Map<String, Object>> found = fetch(load, ids);
        for (int i = 0; i < documents.size(); i++) {
            List<Map<String, Object>> members = new ArrayList<>();
            perDocument.get(i).forEach(id -> {
                Map<String, Object> member = found.get(id);
                if (member != null) {
                    members.add(member);
                }
            });
            shaped.get(i).put(load.key(), members);
        }
    }

    private void attachBack(Load load, List<Document> documents, List<Map<String, Object>> shaped) {
        String column = load.relation().field();
        Set<Object> ids = new LinkedHashSet<>();
        documents.forEach(document -> addId(ids, document.get(CollectionDef.MONGO_ID)));
        Map<Object, List<Map<String, Object>>> byParent = new LinkedHashMap<>();
        if (!ids.isEmpty()) {
            requireWithinCeiling(ids.size() * (long) maxRows);
            DataFetchingFieldSelectionSet selection = load.field().getSelectionSet();
            Projection projection = withColumn(projection(load.target(), load.view(), selection), column);
            List<Document> children = children(load, ids, projection);
            List<Map<String, Object>> childRows = rowsOf(load.target(), children, selection, load.caller(), load.view());
            for (int i = 0; i < children.size(); i++) {
                List<Map<String, Object>> siblings = byParent.computeIfAbsent(children.get(i).get(column),
                        parent -> new ArrayList<>());
                if (siblings.size() < maxRows) {
                    siblings.add(childRows.get(i));
                }
            }
        }
        for (int i = 0; i < documents.size(); i++) {
            shaped.get(i).put(load.key(), byParent.getOrDefault(documents.get(i).get(CollectionDef.MONGO_ID), List.of()));
        }
    }

    /**
     * The documents that point at these parents, at most {@code maxRows} for each parent. One query numbers them inside
     * each parent; a database without that stage gets one capped query per parent instead, and is not asked again.
     */
    private List<Document> children(Load load, Set<Object> parents, Projection projection) {
        Cond security = rows.filter(load.target().name(), load.caller(), Operation.SELECT);
        String column = load.relation().field();
        if (windowed) {
            try {
                return runner.run(load.target().name(), PipelineCompiler.referencingPerParent(security, column, parents, maxRows,
                        parents.size() * (long) maxRows, projection));
            } catch (MongoCommandException e) {
                if (e.getErrorCode() != UNRECOGNIZED_STAGE) {
                    throw e;
                }
                windowed = false;
                log.warn("The database cannot number documents inside a group; reading each parent's related documents one by one");
            }
        }
        if (parents.size() > maxRows) {
            throw new RequestException("This database cannot number documents inside a group, so a relation can follow at most "
                    + maxRows + " parents at a time: ask for fewer rows");
        }
        List<Document> children = new ArrayList<>();
        for (Object parent : parents) {
            children.addAll(runner.run(load.target().name(),
                    PipelineCompiler.referencing(security, column, List.of(parent), maxRows, projection)));
        }
        return children;
    }

    /** The target documents with these ids that the caller may read, as rows by stored id. */
    private Map<Object, Map<String, Object>> fetch(Load load, Set<Object> ids) {
        Map<Object, Map<String, Object>> found = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return found;
        }
        requireWithinCeiling(ids.size());
        DataFetchingFieldSelectionSet selection = load.field().getSelectionSet();
        Projection projection = withColumn(projection(load.target(), load.view(), selection), CollectionDef.ID_FIELD);
        List<Document> documents = runner.run(load.target().name(), PipelineCompiler.byIds(
                rows.filter(load.target().name(), load.caller(), Operation.SELECT), ids, projection));
        List<Map<String, Object>> shaped = rowsOf(load.target(), documents, selection, load.caller(), load.view());
        for (int i = 0; i < documents.size(); i++) {
            found.put(documents.get(i).get(CollectionDef.MONGO_ID), shaped.get(i));
        }
        return found;
    }

    private static Projection withColumn(Projection projection, String column) {
        Set<String> select = new LinkedHashSet<>(projection.select());
        select.add(column);
        return new Projection(select, projection.nulled(), projection.sliced());
    }

    private static void addId(Collection<Object> ids, Object id) {
        if (id != null && !(id instanceof List) && !(id instanceof Document)) {
            ids.add(id);
        }
    }

    private static void requireWithinCeiling(long ids) {
        if (ids > MAX_IDS) {
            throw new RequestException("The relation reaches too many documents at once: ask for fewer rows or fewer nested levels");
        }
    }
}
