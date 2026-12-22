package io.github.excalibase.admin;

import io.github.excalibase.metadata.AdminMetadataView;
import io.github.excalibase.metadata.DocumentHistory;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.metadata.SaveOutcome;
import io.github.excalibase.metadata.SchemaCheck;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The checks and answers of {@code PUT /_admin/v1/metadata}, in the order that keeps a bad request from reaching the
 * source: the source must be writable (405), the caller must say which version it started from (428), the document
 * must load with the engine's own rules (422), no rule may name a table the engine hides on purpose (400), and only then does the source write conditionally (409 on another
 * version, 502 when the write fails) and reload. An answer never carries a driver or store message.
 */
final class MetadataSave {

    static final String IF_MATCH = "If-Match";
    private static final String UNKNOWN_TABLE = "unknown_table";
    private static final String ERROR = "error";

    private MetadataSave() {
    }

    static HttpResponse<Map<String, Object>> respond(AdminMetadataView metadata, AdminConfig.ValidationSettings rules,
                                                     String ifMatch, byte[] document) {
        return respond(metadata, rules, ifMatch, document, null);
    }

    /**
     * @param schemaCheck the rules the live schema does not fit, or null when it is not known. It adds
     *                    {@code warnings} to a save that succeeded and never delays one; the one thing it refuses
     *                    is a rule on a table the engine hides on purpose (400).
     */
    static HttpResponse<Map<String, Object>> respond(AdminMetadataView metadata, AdminConfig.ValidationSettings rules,
                                                     String ifMatch, byte[] document,
                                                     SchemaCheck schemaCheck) {
        if (metadata.document().isEmpty()) {
            return failure(HttpStatus.NOT_FOUND, "no_metadata_source");
        }
        if (!metadata.writable()) {
            return failure(HttpStatus.METHOD_NOT_ALLOWED, "source_read_only");
        }
        if (ifMatch == null || ifMatch.isBlank()) {
            return failure(HttpStatus.PRECONDITION_REQUIRED, "if_match_required");
        }
        DocumentValidation.Result checked = DocumentValidation.validate(document, rules.reserved(), rules.projectId(),
                rules.engineAuth(), System::getenv, schemaCheck);
        if (!checked.valid()) {
            return HttpResponse.<Map<String, Object>>status(HttpStatus.UNPROCESSABLE_ENTITY).body(checked.toMap());
        }
        List<String> unexposed = schemaCheck != null ? unexposedTables(checked, schemaCheck) : List.of();
        if (!unexposed.isEmpty()) {
            return notExposed(unexposed);
        }
        return withWarnings(answer(metadata.save(new String(document, StandardCharsets.UTF_8), version(ifMatch))), checked);
    }

    /**
     * EXC-1158: the tables the document has rules for that the engine hides on purpose (an extension owns them). A
     * table that is merely not in the loaded schema (missing, or created since it was read) stays a warning: a
     * save must not fail for a table the engine has not read yet. What is hidden is told by the schema loader
     * that does the hiding, so there is no second list.
     */
    private static List<String> unexposedTables(DocumentValidation.Result checked, SchemaCheck schemaCheck) {
        List<String> unknown = checked.warnings().stream()
                .filter(warning -> UNKNOWN_TABLE.equals(warning.code()))
                .map(DocumentValidation.Warning::table)
                .distinct()
                .toList();
        if (unknown.isEmpty()) {
            return List.of();
        }
        try {
            Set<String> hidden = schemaCheck.hidden(unknown);
            return unknown.stream().filter(hidden::contains).toList();
        } catch (RuntimeException _) {
            // a database that cannot be asked says nothing: the save goes on with its warning
            return List.of();
        }
    }

    private static HttpResponse<Map<String, Object>> notExposed(List<String> tables) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(ERROR, "table_not_exposed");
        body.put("tables", tables);
        body.put("message", "The engine does not expose " + String.join(", ", tables)
                + ", so a rule for it can never apply. Remove the rule.");
        return HttpResponse.<Map<String, Object>>status(HttpStatus.BAD_REQUEST).body(body);
    }

    private static HttpResponse<Map<String, Object>> withWarnings(HttpResponse<Map<String, Object>> saved,
                                                                  DocumentValidation.Result checked) {
        if (saved.code() != HttpStatus.OK.getCode() || checked.warnings().isEmpty()) {
            return saved;
        }
        Map<String, Object> body = new LinkedHashMap<>(saved.body());
        body.put("warnings", checked.warnings());
        return HttpResponse.ok(body);
    }

    /**
     * Puts an earlier version back: an ordinary save of its text, so it is validated again, conditional on the version
     * the caller started from, and adds the text it replaces to the history, which makes a restore undoable too.
     */
    static HttpResponse<Map<String, Object>> restore(AdminMetadataView metadata, AdminConfig.ValidationSettings rules,
                                                     String ifMatch, String id) {
        return restore(metadata, rules, ifMatch, id, null);
    }

    static HttpResponse<Map<String, Object>> restore(AdminMetadataView metadata, AdminConfig.ValidationSettings rules,
                                                     String ifMatch, String id,
                                                     SchemaCheck schemaCheck) {
        Optional<DocumentHistory> history = metadata.history();
        if (history.isEmpty()) {
            return failure(HttpStatus.NOT_FOUND, "history_unavailable");
        }
        Optional<DocumentHistory.Entry> entry = HistoryAnswers.find(history.get(), id);
        if (entry.isEmpty()) {
            return failure(HttpStatus.NOT_FOUND, "history_entry_not_found");
        }
        return respond(metadata, rules, ifMatch, entry.get().text().getBytes(StandardCharsets.UTF_8), schemaCheck);
    }

    /** An ETag as a client quotes it: {@code "abc"} names the version {@code abc}. A weak tag names none (RFC 9110). */
    static String version(String ifMatch) {
        String value = ifMatch.strip();
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }

    static HttpResponse<Map<String, Object>> answer(SaveOutcome outcome) {
        return switch (outcome) {
            case SaveOutcome.Saved(long version, String sourceVersion, Boolean historyRecorded) -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("version", version);
                body.put("sourceVersion", sourceVersion);
                if (historyRecorded != null) {
                    body.put("historyRecorded", historyRecorded);
                }
                yield HttpResponse.ok(body);
            }
            case SaveOutcome.Conflict(String currentVersion) -> HttpResponse.<Map<String, Object>>status(HttpStatus.CONFLICT)
                    .body(Map.of(ERROR, "version_conflict", "currentVersion", currentVersion));
            case SaveOutcome.ReadOnly _ -> failure(HttpStatus.METHOD_NOT_ALLOWED, "source_read_only");
            case SaveOutcome.Invalid(List<String> errors) -> HttpResponse.<Map<String, Object>>status(HttpStatus.UNPROCESSABLE_ENTITY)
                    .body(Map.of("valid", false, "errors", errors));
            case SaveOutcome.Failed(String category) -> failure(HttpStatus.BAD_GATEWAY, category);
            case SaveOutcome.NotApplied(String category) -> failure(HttpStatus.INTERNAL_SERVER_ERROR, category);
        };
    }

    private static HttpResponse<Map<String, Object>> failure(HttpStatus status, String error) {
        return HttpResponse.<Map<String, Object>>status(status).body(Map.of(ERROR, error));
    }
}
