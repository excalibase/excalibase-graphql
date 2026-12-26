package io.github.excalibase.errors;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * A request the database or the engine refused for a reason the client can act on: a status, a stable
 * code, a message that names no SQL, file or line, and the constraint or column it is about when known.
 * The REST and GraphQL surfaces render it with {@link #restBody()} and {@link #graphqlError()}.
 */
public record DataError(int status, String code, String message, String constraint, String column,
                        String databaseCode, String missingName) {

    public static final String UNIQUE_VIOLATION = "unique_violation";
    public static final String FOREIGN_KEY_VIOLATION = "foreign_key_violation";
    public static final String CHECK_VIOLATION = "check_violation";
    public static final String NOT_NULL_VIOLATION = "not_null_violation";
    public static final String EXCLUSION_VIOLATION = "exclusion_violation";
    /** Any other integrity failure the database does not classify further. */
    public static final String CONSTRAINT_VIOLATION = "constraint_violation";
    /** An error a function or trigger raised itself (Postgres RAISE, MySQL SIGNAL). */
    public static final String RAISED_EXCEPTION = "raised_exception";
    public static final String INVALID_VALUE = "invalid_value";
    public static final String PERMISSION_DENIED = "permission_denied";
    /** An embed names a table that more than one relationship leads to; the request must say which. */
    public static final String AMBIGUOUS_RELATIONSHIP = "ambiguous_relationship";
    /** The project's database could not be reached: down, restarting, or shut down by a pause. */
    public static final String PROJECT_UNAVAILABLE = "project_unavailable";
    public static final String UNKNOWN_RELATIONSHIP_HINT = "unknown_relationship_hint";
    /** The answer is bigger than the database can hand back as one value; a narrower select or a lower limit fits. */
    public static final String RESULT_TOO_LARGE = "result_too_large";
    private static final int PAYLOAD_TOO_LARGE = 413;
    /** The database takes no writes now: a full disk, a read replica or a read-only transaction. */
    public static final String DATABASE_READ_ONLY = "database_read_only";
    /** A write was not taken, and it is not known whether waiting helps: see {@link #databaseNotWritable()}. */
    public static final String DATABASE_NOT_WRITABLE = "database_not_writable";
    private static final int NOT_WRITABLE_RETRY_AFTER_SECONDS = 5;
    /** The project is paused on purpose; like {@link #PROJECT_UNAVAILABLE}, it means retry later. */
    public static final String PROJECT_PAUSED = "project_paused";
    /** The project's serverless database was asleep and is being woken; the same request succeeds once it is up. */
    public static final String DATABASE_WAKING = "database_waking";
    /** What a client is told to wait before asking again while its database wakes. */
    private static final int WAKING_RETRY_AFTER_SECONDS = 3;
    /** The project's database is being restored in place; the same request succeeds once that has finished. */
    public static final String PROJECT_RESTORING = "project_restoring";
    private static final int RESTORING_RETRY_AFTER_SECONDS = 30;
    /** The connection was lost while committing: the write may or may not have been applied. Never retry blindly. */
    public static final String COMMIT_UNKNOWN = "commit_unknown";
    public static final String EMBED_KEY_COLLISION = "embed_key_collision";

    private static final int BAD_REQUEST = 400;
    private static final int FORBIDDEN = 403;
    private static final int MULTIPLE_CHOICES = 300;
    private static final int CONFLICT = 409;
    private static final int SERVICE_UNAVAILABLE = 503;
    private static final int INTERNAL_ERROR_STATUS = 500;
    private static final String KEY_CODE = "code";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_CONSTRAINT = "constraint";
    private static final String KEY_COLUMN = "column";

    public DataError {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(message, "message");
    }

    public DataError(int status, String code, String message, String constraint, String column) {
        this(status, code, message, constraint, column, null, null);
    }

    public static DataError unknownColumn(String databaseCode) {
        return refusedStatement("unknown_column", "A column this request uses does not exist", databaseCode);
    }

    public static DataError unknownTable(String databaseCode) {
        return refusedStatement("unknown_table", "A table this request uses does not exist", databaseCode);
    }

    public static DataError invalidSearch(String databaseCode) {
        return refusedStatement(INVALID_VALUE, "The full-text search expression is not valid", databaseCode);
    }

    /** A statement refused for what it names: a sentence of ours, and the database's code to count it by. */
    private static DataError refusedStatement(String code, String message, String databaseCode) {
        return new DataError(BAD_REQUEST, code, message, null, null, databaseCode, null);
    }

    /** The same refusal, about {@code name}: what the database says it lacks. Never rendered. */
    public DataError naming(String name) {
        return new DataError(status, code, message, constraint, column, databaseCode, name);
    }

    public static DataError conflict(String code, String message, String constraint) {
        return new DataError(CONFLICT, code, message, constraint, null);
    }

    public static DataError badRequest(String code, String message) {
        return new DataError(BAD_REQUEST, code, message, null, null);
    }

    public static DataError badRequest(String code, String message, String constraint, String column) {
        return new DataError(BAD_REQUEST, code, message, constraint, column);
    }

    /** Several relationships fit {@code relation}; {@code options} are embed names that each pick exactly one. */
    public static DataError ambiguousRelationship(String relation, java.util.List<String> options) {
        return new DataError(MULTIPLE_CHOICES, AMBIGUOUS_RELATIONSHIP, "More than one relationship fits '"
                + relation + "'; use one of: " + String.join(", ", options), null, null);
    }

    /** Two embeds of one select would answer under {@code key}; an alias ({@code alias:name(...)}) tells them apart. */
    public static DataError embedKeyCollision(String key) {
        return badRequest(EMBED_KEY_COLLISION, "More than one embed would be returned as '" + key
                + "'; give each its own key with an alias, as in creator:" + key + "!column(...)");
    }

    /** An embed's alias is also a column the select answers, and would overwrite its value. */
    public static DataError embedAliasCollidesWithColumn(String alias) {
        return badRequest(EMBED_KEY_COLLISION, "The embed alias '" + alias + "' collides with column '" + alias
                + "'; choose another alias");
    }

    /** An embed's {@code !hint} names no foreign key column of the relationship it is on. */
    public static DataError unknownRelationshipHint(String relation, String hint) {
        return badRequest(UNKNOWN_RELATIONSHIP_HINT,
                "No foreign key column '" + hint + "' leads to '" + relation + "'");
    }

    /**
     * A write was refused because the database is read-only. The server does not say why, so the message names the
     * full disk only as what to check: a replica or a transaction opened read-only is refused the same way.
     */
    public static DataError databaseReadOnly() {
        return new DataError(CONFLICT, DATABASE_READ_ONLY, "The database is read-only, so nothing was written. "
                + "Reading works. If its disk is nearly full, free space or move to a bigger plan.", null, null);
    }

    /**
     * The database did not take a write and cannot say why: MongoDB's NotWritablePrimary is the answer both for a
     * database made read-only and for one whose primary is changing. So it says what is true of both, and to retry.
     */
    public static DataError databaseNotWritable() {
        return new DataError(SERVICE_UNAVAILABLE, DATABASE_NOT_WRITABLE, "The database is not accepting writes right now. "
                + "Try again shortly. If this goes on, check whether the database's disk is nearly full.", null, null);
    }

    /** The database is not there; says nothing of where it is or what the driver reported. */
    public static DataError projectUnavailable() {
        return new DataError(SERVICE_UNAVAILABLE, PROJECT_UNAVAILABLE, "Project unavailable", null, null);
    }

    /** The project is paused; the database comes back when it is resumed. */
    public static DataError projectPaused() {
        return new DataError(SERVICE_UNAVAILABLE, PROJECT_PAUSED, "Project paused", null, null);
    }

    /** The database was asleep (serverless) and is being woken: retry after {@link #retryAfterSeconds()}. */
    public static DataError databaseWaking() {
        return new DataError(SERVICE_UNAVAILABLE, DATABASE_WAKING, "Database is waking, retry shortly", null, null);
    }

    /** The database is being restored; it takes minutes: retry after {@link #retryAfterSeconds()}. */
    public static DataError projectRestoring() {
        return new DataError(SERVICE_UNAVAILABLE, PROJECT_RESTORING,
                "The database is being restored, retry shortly", null, null);
    }

    /** Seconds the client should wait before asking again, for the {@code Retry-After} header; empty when no wait helps. */
    public OptionalInt retryAfterSeconds() {
        return switch (code) {
            case DATABASE_WAKING -> OptionalInt.of(WAKING_RETRY_AFTER_SECONDS);
            case DATABASE_NOT_WRITABLE -> OptionalInt.of(NOT_WRITABLE_RETRY_AFTER_SECONDS);
            case PROJECT_RESTORING -> OptionalInt.of(RESTORING_RETRY_AFTER_SECONDS);
            default -> OptionalInt.empty();
        };
    }

    /** A read whose rows the database could not return as one value (MySQL's max_allowed_packet). */
    public static DataError resultTooLarge() {
        return new DataError(PAYLOAD_TOO_LARGE, RESULT_TOO_LARGE,
                "The result is too large to return in one response; select fewer columns or lower the limit", null, null);
    }

    /** The same refusal for a write whose transaction is rolled back, which the client must be told. */
    public DataError asRolledBackWrite() {
        return equals(resultTooLarge()) ? new DataError(PAYLOAD_TOO_LARGE, RESULT_TOO_LARGE,
                "The result of this write is too large to return in one response, so the write was rolled back and "
                        + "nothing was changed; ask for fewer columns or write fewer rows", null, null) : this;
    }

    /** The data of one statement was over what the driver sends, so the database never got it. */
    public static DataError statementTooLarge() {
        return new DataError(PAYLOAD_TOO_LARGE, "payload_too_large", "The data to be written is too large to send to "
                + "the database in one statement; send fewer rows or smaller values. Nothing was written", null, null);
    }

    /** No rows beside a warning list so full that the one saying they were cut may be missing from it. */
    public static DataError resultUnconfirmed() {
        return new DataError(PAYLOAD_TOO_LARGE, RESULT_TOO_LARGE,
                "The result could not be confirmed complete: the database raised more warnings than it reports", null, null);
    }

    /** The connection was lost at commit; says nothing of what was written. */
    public static DataError commitUnknown() {
        return new DataError(INTERNAL_ERROR_STATUS, COMMIT_UNKNOWN,
                "The outcome of the request is unknown; check the data before retrying", null, null);
    }

    public static DataError forbidden(String message, String column) {
        return new DataError(FORBIDDEN, PERMISSION_DENIED, message, null, column);
    }

    public static DataError invalidValue(String column, String message) {
        return new DataError(BAD_REQUEST, INVALID_VALUE, message, null, column);
    }

    /** This error attributed to {@code name}; an error that already names a column keeps it. */
    public DataError withColumn(String name) {
        if (column != null || name == null) {
            return this;
        }
        return new DataError(status, code, "Invalid value for column '" + name + "': " + message, constraint, name,
                databaseCode, missingName);
    }

    /** REST body: {@code code}, {@code message}, the {@code error} key every REST error carries, and what it names. */
    public Map<String, Object> restBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(KEY_CODE, code);
        body.put(KEY_MESSAGE, message);
        body.put("error", message);
        putNamed(body);
        return Collections.unmodifiableMap(body);
    }

    /** GraphQL {@code errors[]} entry: the message, and the code with what it names in {@code extensions}. */
    public Map<String, Object> graphqlError() {
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put(KEY_CODE, code);
        putNamed(extensions);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put(KEY_MESSAGE, message);
        error.put("extensions", Collections.unmodifiableMap(extensions));
        return Collections.unmodifiableMap(error);
    }

    private void putNamed(Map<String, Object> target) {
        if (constraint != null) {
            target.put(KEY_CONSTRAINT, constraint);
        }
        if (column != null) {
            target.put(KEY_COLUMN, column);
        }
    }
}
