package io.github.excalibase.mongodb;

import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.UserContext;
import org.bson.Document;
import org.bson.types.ObjectId;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Insert, update and delete of one document by id. Every write is gated twice: the caller needs a grant for the
 * operation, and the document it chooses or leaves behind has to pass the permission's filter and check. Nothing a
 * request carries becomes a MongoDB operator: field names must be settable columns of the grant, and every value
 * passes through {@link ValueCodec}, so a value is only ever data.
 *
 * <p>A write is a single statement, because a standalone MongoDB has no transaction to roll back. An insert is
 * checked before it is stored. An update reads the document through the caller's filter, judges the document it
 * would become, and writes only if every declared field is still as it was read; a document changed in between is
 * refused, never overwritten on a stale check.
 */
final class MongoWrites {

    private final RowSecurity rows;
    private final WriteSecurity security;
    private final PipelineRunner runner;

    MongoWrites(RowSecurity rows, WriteSecurity security, PipelineRunner runner) {
        this.rows = rows;
        this.security = security;
        this.runner = runner;
    }

    /** @return the stored id of the new document */
    Object insert(CollectionDef def, UserContext caller, Map<String, Object> input) {
        WriteGrant grant = granted(def, caller, Operation.INSERT);
        Document document = newDocument(def, caller, grant, input, security.presets(def, grant, caller));
        runner.insertOne(def.name(), document);
        return document.get(CollectionDef.MONGO_ID);
    }

    /**
     * Stores every document: each is built and checked before the first is written, and ids named by the
     * request are refused when repeated or already taken.
     *
     * @return the stored ids, in the order sent
     */
    List<Object> insertMany(CollectionDef def, UserContext caller, List<Map<String, Object>> inputs) {
        WriteGrant grant = granted(def, caller, Operation.INSERT);
        Map<String, Object> presets = security.presets(def, grant, caller);
        List<Document> documents = new ArrayList<>();
        Set<Object> ids = new LinkedHashSet<>();
        List<Object> named = new ArrayList<>();
        for (Map<String, Object> input : inputs) {
            Document document = newDocument(def, caller, grant, input, presets);
            Object id = document.get(CollectionDef.MONGO_ID);
            if (!ids.add(id)) {
                throw new RequestException("The same id is sent twice");
            }
            if (input.containsKey(CollectionDef.ID_FIELD)) {
                named.add(id);
            }
            documents.add(document);
        }
        List<Document> taken = List.of(new Document("$match", new Document(CollectionDef.MONGO_ID,
                new Document("$in", named))), new Document("$limit", 1L));
        if (!named.isEmpty() && !AnswerBudget.uncounted(() -> runner.run(def.name(), taken)).isEmpty()) {
            throw new RequestException("The write was refused");
        }
        runner.insertMany(def.name(), documents);
        return List.copyOf(ids);
    }

    private Document newDocument(CollectionDef def, UserContext caller, WriteGrant grant, Map<String, Object> input,
                                 Map<String, Object> presets) {
        Map<String, Object> values = values(def, grant, input);
        values.putAll(presets);
        Object id = values.containsKey(CollectionDef.ID_FIELD) ? values.remove(CollectionDef.ID_FIELD) : generatedId(def);
        Document document = new Document(CollectionDef.MONGO_ID, id);
        values.forEach(document::put);
        if (!security.insertAllowed(def, caller, image(def, document))) {
            throw new PermissionCheckException();
        }
        return document;
    }

    /** @return the stored id when a document was updated, empty when the caller's filter reaches none */
    Optional<Object> update(CollectionDef def, UserContext caller, String id, Map<String, Object> input) {
        WriteGrant grant = granted(def, caller, Operation.UPDATE);
        Map<String, Object> changes = values(def, grant, input);
        changes.putAll(security.presets(def, grant, caller));
        if (changes.isEmpty()) {
            throw new RequestException("There is nothing to update: send at least one field the role may set");
        }
        Object stored = ValueCodec.parseId(def.idKind(), id);
        Cond filter = rows.filter(def.name(), caller, Operation.UPDATE);
        Projection all = new Projection(selectable(def), Set.of());
        List<Document> byId = PipelineCompiler.byId(def, filter, id, all);
        List<Document> found = AnswerBudget.uncounted(() -> runner.run(def.name(), byId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Document before = found.getFirst();
        Map<String, Object> after = image(def, before);
        after.putAll(changes);
        if (!security.updateAllowed(def, caller, after)) {
            throw new PermissionCheckException();
        }
        Cond unchanged = Cond.and(List.of(filter, Cond.of(new Document(CollectionDef.MONGO_ID, stored)), asRead(def, before)));
        if (runner.updateOne(def.name(), unchanged.doc(), new Document(changes)) == 0) {
            throw new RequestException("The document changed while it was being updated: try again");
        }
        return Optional.of(stored);
    }

    /** @return the removed document, empty when the caller's filter reaches none */
    Optional<Document> delete(CollectionDef def, UserContext caller, String id) {
        granted(def, caller, Operation.DELETE);
        Object stored = ValueCodec.parseId(def.idKind(), id);
        Cond filter = Cond.and(List.of(rows.filter(def.name(), caller, Operation.DELETE),
                Cond.of(new Document(CollectionDef.MONGO_ID, stored))));
        return runner.deleteOne(def.name(), filter.doc());
    }

    /**
     * Changes every document the caller's update filter and {@code user} both reach, or none: the document each would
     * become is judged before the first is written. A document changed by someone else in between stops the write
     * where it stands, so the documents before it keep their change.
     *
     * @param cap the most documents one call may reach
     * @return the stored ids of the documents changed
     */
    List<Object> updateWhere(CollectionDef def, UserContext caller, Cond user, Map<String, Object> input, int cap) {
        WriteGrant grant = granted(def, caller, Operation.UPDATE);
        Map<String, Object> changes = values(def, grant, input);
        changes.putAll(security.presets(def, grant, caller));
        if (changes.isEmpty()) {
            throw new RequestException("There is nothing to update: send at least one field the role may set");
        }
        Cond filter = rows.filter(def.name(), caller, Operation.UPDATE);
        List<Document> reached = reached(def, filter, user, new Projection(selectable(def), Set.of()), cap);
        for (Document before : reached) {
            Map<String, Object> after = image(def, before);
            after.putAll(changes);
            if (!security.updateAllowed(def, caller, after)) {
                throw new PermissionCheckException();
            }
        }
        List<Object> ids = new ArrayList<>();
        for (Document before : reached) {
            Object stored = before.get(CollectionDef.MONGO_ID);
            Cond unchanged = Cond.and(List.of(filter, Cond.of(new Document(CollectionDef.MONGO_ID, stored)), asRead(def, before)));
            long matched;
            try {
                matched = runner.updateOne(def.name(), unchanged.doc(), new Document(changes));
            } catch (RuntimeException e) {
                throw Outage.after(ids.size(), e);
            }
            if (matched == 0) {
                throw new RequestException("A document changed while it was being updated, and the documents before it were already changed: "
                        + "send the same request again, it is safe to repeat because it sets the same values");
            }
            ids.add(stored);
        }
        return ids;
    }

    /**
     * Removes every document the caller's delete filter and {@code user} both reach.
     *
     * @param cap the most documents one call may reach
     * @param returned whether the caller is answered the documents; then they are held to the answer limit before
     *                 the first is removed
     * @return the removed documents, only their ids when not {@code returned}; one that vanished in between is not
     * among them
     */
    List<Document> deleteWhere(CollectionDef def, UserContext caller, Cond user, int cap, boolean returned) {
        granted(def, caller, Operation.DELETE);
        Cond filter = rows.filter(def.name(), caller, Operation.DELETE);
        List<Document> removed = new ArrayList<>();
        Projection read = new Projection(returned ? selectable(def) : Set.of(), Set.of());
        for (Document found : reached(def, filter, user, read, cap)) {
            Cond one = Cond.and(List.of(filter, user, Cond.of(new Document(CollectionDef.MONGO_ID, found.get(CollectionDef.MONGO_ID)))));
            try {
                runner.deleteOne(def.name(), one.doc()).ifPresent(gone -> removed.add(returned ? gone
                        : new Document(CollectionDef.MONGO_ID, gone.get(CollectionDef.MONGO_ID))));
            } catch (RuntimeException e) {
                throw Outage.after(removed.size(), e);
            }
        }
        return removed;
    }

    /** The documents both filters reach, refused when there are more than {@code cap}. */
    private List<Document> reached(CollectionDef def, Cond security, Cond user, Projection read, int cap) {
        List<Document> matching = PipelineCompiler.matching(security, user, read, cap + 1);
        List<Document> found = AnswerBudget.apart(() -> runner.run(def.name(), matching));
        if (found.size() > cap) {
            throw new RequestException("The filter reaches more than " + cap + " documents: narrow it");
        }
        return found;
    }

    private WriteGrant granted(CollectionDef def, UserContext caller, Operation operation) {
        return security.grant(def, caller, operation).orElseThrow(() -> new RequestException(
                "This role may not " + operation.name().toLowerCase(Locale.ROOT) + " " + def.name()));
    }

    /** The request's fields, typed as stored; a name outside the grant's settable columns is refused. */
    private static Map<String, Object> values(CollectionDef def, WriteGrant grant, Map<String, Object> input) {
        Set<String> settable = grant.settable();
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String field = entry.getKey();
            if (!settable.contains(field)) {
                throw new RequestException("Unknown field \"" + field + "\" on " + def.name());
            }
            values.put(field, CollectionDef.ID_FIELD.equals(field) ? id(def, entry.getValue()) : ValueCodec.toBson(def.kindOf(field), entry.getValue(), field));
        }
        return values;
    }

    private static Object id(CollectionDef def, Object value) {
        if (value instanceof String text) {
            return ValueCodec.parseId(def.idKind(), text);
        }
        throw new RequestException("The id must be given as text");
    }

    private static Object generatedId(CollectionDef def) {
        if (def.idKind() == FieldKind.OBJECT_ID) {
            return new ObjectId();
        }
        throw new RequestException("The id is required: " + def.name() + " ids are " + def.idKind() + ", not generated");
    }

    private static Set<String> selectable(CollectionDef def) {
        Set<String> fields = new LinkedHashSet<>(def.fields().keySet());
        fields.add(CollectionDef.ID_FIELD);
        return fields;
    }

    /** A condition that holds only while every declared field still has the value it was read with. Each value is wrapped
     * in {@code $eq}, so a stored sub-document with {@code $} keys or an array is compared as a value, never read as operators. */
    private static Cond asRead(CollectionDef def, Document before) {
        return Cond.and(def.fields().keySet().stream()
                .map(field -> Cond.of(new Document(field, new Document("$eq", before.get(field))))).toList());
    }

    /**
     * The document as the checks judge it: every declared field, and null where the stored value is missing or
     * is not of the declared kind, so a document that drifted from its declaration can never satisfy a check.
     */
    static Map<String, Object> image(CollectionDef def, Document document) {
        Map<String, Object> image = new LinkedHashMap<>();
        Object id = document.get(CollectionDef.MONGO_ID);
        image.put(CollectionDef.ID_FIELD, id == null ? null : ValueCodec.formatId(id));
        def.fields().forEach((field, kind) -> image.put(field, conform(kind, document.get(field))));
        return image;
    }

    private static Object conform(FieldKind kind, Object value) {
        return switch (kind) {
            case STRING -> value instanceof String ? value : null;
            case OBJECT_ID -> value instanceof ObjectId id ? id.toHexString() : null;
            case INT -> value instanceof Integer ? value : null;
            case LONG -> value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : null;
            case DOUBLE -> value instanceof Double || value instanceof Integer || value instanceof Long
                    ? ((Number) value).doubleValue() : null;
            case BOOLEAN -> value instanceof Boolean ? value : null;
            case DATETIME -> value instanceof Instant ? value : null;
        };
    }
}
