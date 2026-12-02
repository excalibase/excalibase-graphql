package io.github.excalibase.mongodb;

import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.access.ProbeRunner;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.UserContext;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Decides, for one subscription to one collection, which change images reach the subscriber and with which fields.
 * Each image is judged on its own by the select filter a read applies ({@link RowSecurity}), evaluated in memory by
 * {@link DocumentMatcher}: an insert by its new image, a delete by the removed document, an update by each of its two
 * images, so a document that leaves the caller's scope shows only the image the caller could read. The database is
 * never asked. Images arrive as canonical extended JSON; one that does not parse is not delivered.
 */
final class DocumentChangeFilter implements ChangeFilter {

    private static final Logger log = LoggerFactory.getLogger(DocumentChangeFilter.class);
    private static final String INSERT = "INSERT";
    private static final String UPDATE = "UPDATE";
    private static final String DELETE = "DELETE";
    private static final String OLD = "old";
    private static final String NEW = "new";

    /** The matcher of the last condition built; rebuilt only when the condition changes (a rule reading the clock). */
    private record Judge(Document condition, DocumentMatcher matcher) {
    }

    private final CollectionDef def;
    private final UserContext caller;
    private final RowSecurity rows;
    private final Set<String> selectable;
    private final Set<String> nulled;
    private final AtomicReference<Judge> judge = new AtomicReference<>();

    DocumentChangeFilter(CollectionDef def, UserContext caller, RowSecurity rows, Set<String> selectable, Set<String> nulled) {
        this.def = def;
        this.caller = caller;
        this.rows = rows;
        this.selectable = Set.copyOf(selectable);
        this.nulled = Set.copyOf(nulled);
    }

    @Override
    public Optional<Map<String, Object>> render(String eventType, Map<String, Object> data, ProbeRunner probes) {
        if (UPDATE.equalsIgnoreCase(eventType)) {
            return update(data);
        }
        if (INSERT.equalsIgnoreCase(eventType) || DELETE.equalsIgnoreCase(eventType)) {
            return judged(data);
        }
        return Optional.empty();
    }

    private Optional<Map<String, Object>> update(Map<String, Object> data) {
        Map<String, Object> kept = new LinkedHashMap<>();
        judged(data.get(OLD)).ifPresent(image -> kept.put(OLD, image));
        judged(data.get(NEW)).ifPresent(image -> kept.put(NEW, image));
        return kept.isEmpty() ? Optional.empty() : Optional.of(kept);
    }

    /** The image as a read shows it, when the caller's select filter keeps it. */
    private Optional<Map<String, Object>> judged(Object image) {
        Optional<BsonDocument> document = parsed(image);
        if (document.isEmpty()) {
            return Optional.empty();
        }
        Optional<DocumentMatcher> matcher = matcher();
        return matcher.isPresent() && matcher.get().matches(document.get()) ? Optional.of(shown(document.get())) : Optional.empty();
    }

    private Optional<DocumentMatcher> matcher() {
        Document condition;
        try {
            condition = rows.filter(def.name(), caller, Operation.SELECT).doc();
        } catch (RuntimeException e) {
            // a claim the rule needs is missing or of the wrong type: a read would be refused, so nothing is delivered
            log.warn("document_change_rule_unresolved collection={}: {}", def.name(), e.getMessage());
            return Optional.empty();
        }
        Judge held = judge.get();
        if (held != null && held.condition().equals(condition)) {
            return Optional.of(held.matcher());
        }
        Judge built = new Judge(condition, new DocumentMatcher(condition));
        judge.set(built);
        return Optional.of(built.matcher());
    }

    private Optional<BsonDocument> parsed(Object image) {
        if (!(image instanceof Map<?, ?> fields)) {
            return Optional.empty();
        }
        Document plain = new Document();
        fields.forEach((key, value) -> plain.put(String.valueOf(key), value));
        try {
            return Optional.of(BsonDocument.parse(plain.toJson()));
        } catch (RuntimeException e) {
            log.warn("document_change_image_unreadable collection={}: {}", def.name(), e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** The declared fields the caller may select, in declaration order, as a read writes them; masked ones are null. */
    private Map<String, Object> shown(BsonDocument document) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(CollectionDef.ID_FIELD, id(document.get(CollectionDef.MONGO_ID)));
        for (String field : def.fields().keySet()) {
            if (selectable.contains(field)) {
                row.put(field, nulled.contains(field) ? null : scalar(document.get(field)));
            }
        }
        return row;
    }

    private static String id(BsonValue stored) {
        if (stored == null) {
            return null;
        }
        return switch (stored.getBsonType()) {
            case OBJECT_ID -> stored.asObjectId().getValue().toHexString();
            case STRING -> stored.asString().getValue();
            case INT32 -> String.valueOf(stored.asInt32().getValue());
            case INT64 -> String.valueOf(stored.asInt64().getValue());
            default -> null;
        };
    }

    /** A scalar as the GraphQL read shows it; anything that is not a scalar of a declared kind is shown as null. */
    private static Object scalar(BsonValue stored) {
        if (stored == null) {
            return null;
        }
        return switch (stored.getBsonType()) {
            case STRING -> stored.asString().getValue();
            case INT32 -> stored.asInt32().getValue();
            case INT64 -> stored.asInt64().getValue();
            case DOUBLE -> stored.asDouble().getValue();
            case DECIMAL128 -> stored.asDecimal128().getValue().doubleValue();
            case BOOLEAN -> stored.asBoolean().getValue();
            case DATE_TIME -> Instant.ofEpochMilli(stored.asDateTime().getValue()).toString();
            case OBJECT_ID -> stored.asObjectId().getValue().toHexString();
            default -> null;
        };
    }
}
