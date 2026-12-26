package io.github.excalibase.errors;

import io.github.excalibase.SqlDialect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionSystemException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;

class DataErrorsTest {

    private final SqlDialect generic = Mockito.mock(SqlDialect.class, CALLS_REAL_METHODS);

    private static SQLException state(String sqlState) {
        return new SQLException("ERROR: secret internals\n  Where: PL/pgSQL function f() line 15 at RAISE", sqlState);
    }

    @Test
    @DisplayName("a unique violation is a 409 conflict, without the driver's text")
    void uniqueViolation_isConflict() {
        DataError error = DataErrors.describe(new RuntimeException(state("23505")), generic).orElseThrow();

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo(DataError.UNIQUE_VIOLATION);
        assertThat(error.message()).doesNotContain("secret").doesNotContain("Where");
    }

    @Test
    void integrityAndDataClasses_areBadRequests() {
        assertThat(DataErrors.describe(state("23503"), generic).orElseThrow().code())
                .isEqualTo(DataError.FOREIGN_KEY_VIOLATION);
        assertThat(DataErrors.describe(state("23514"), generic).orElseThrow().code())
                .isEqualTo(DataError.CHECK_VIOLATION);
        assertThat(DataErrors.describe(state("23502"), generic).orElseThrow().code())
                .isEqualTo(DataError.NOT_NULL_VIOLATION);
        assertThat(DataErrors.describe(state("23P01"), generic).orElseThrow().code())
                .isEqualTo(DataError.EXCLUSION_VIOLATION);
        assertThat(DataErrors.describe(state("23000"), generic).orElseThrow().code())
                .isEqualTo(DataError.CONSTRAINT_VIOLATION);
        DataError invalid = DataErrors.describe(state("22P02"), generic).orElseThrow();
        assertThat(invalid.code()).isEqualTo(DataError.INVALID_VALUE);
        assertThat(invalid.status()).isEqualTo(400);
    }

    @Test
    void aServerFault_isNotAClientError() {
        assertThat(DataErrors.describe(state("XX000"), generic)).isEmpty();
        assertThat(DataErrors.describe(new SQLException("no state"), generic)).isEmpty();
        assertThat(DataErrors.describe(new IllegalStateException("boom"), generic)).isEmpty();
    }

    @Test
    @DisplayName("a driver that stopped reading an answer over its bound is a too-large result, not an outage")
    void anAnswerOverTheDriversBound_isTooLarge() {
        var postgres = new SQLException("Result set exceeded maxResultBuffer limit.", "08S01");

        assertThat(DataErrors.describe(new DataAccessResourceFailureException("read", postgres), null))
                .map(DataError::code).contains(DataError.RESULT_TOO_LARGE);
    }

    @Test
    @DisplayName("a message a database function raised does not pass for the driver's")
    void aRaisedMessageNamingTheSetting_isNotTooLarge() {
        var raised = new SQLException("ERROR: maxResultBuffer", "P0001");

        assertThat(DataErrors.describe(raised, null).map(DataError::code))
                .isNotEqualTo(Optional.of(DataError.RESULT_TOO_LARGE));
    }

    @Test
    @DisplayName("a database that cannot be reached is a 503 project_unavailable, with none of the driver's text")
    void anUnreachableDatabase_isServiceUnavailable() {
        for (Throwable failure : new Throwable[] {state("08006"), state("08001"), state("57P01"), state("57P03"),
                new RuntimeException("Failed to obtain JDBC Connection",
                        new SQLTransientConnectionException("pool - Connection is not available to 10.0.0.7"))}) {
            DataError error = DataErrors.describe(failure, generic).orElseThrow();

            assertThat(error.status()).isEqualTo(503);
            assertThat(error.code()).isEqualTo(DataError.PROJECT_UNAVAILABLE);
            assertThat(error.message()).isEqualTo("Project unavailable");
        }
    }

    @Test
    @DisplayName("only a refused, lost or shutting-down connection is an outage; a client-side 08 error is not")
    void connectionClass_isNarrowedToRefusedLostAndShutdown() {
        assertThat(DataErrors.describe(state("08P01"), generic)).isEmpty();
        assertThat(DataErrors.describe(state("08000"), generic)).isEmpty();
        assertThat(DataErrors.describe(state("08003"), generic).orElseThrow().code())
                .isEqualTo(DataError.PROJECT_UNAVAILABLE);
        assertThat(DataErrors.describe(state("08004"), generic).orElseThrow().code())
                .isEqualTo(DataError.PROJECT_UNAVAILABLE);
    }

    @Test
    @DisplayName("an unknown transaction outcome is commit_unknown with no retry invited, never a 503")
    void unknownTransactionOutcome_isCommitUnknown() {
        for (Throwable failure : new Throwable[] {state("08007"),
                new TransactionSystemException("Could not commit JDBC transaction",
                        state("08006"))}) {
            DataError error = DataErrors.describe(failure, generic).orElseThrow();

            assertThat(error.code()).isEqualTo(DataError.COMMIT_UNKNOWN);
            assertThat(error.status()).isEqualTo(500);
            assertThat(error.message()).doesNotContain("secret");
        }
    }

    @Test
    @DisplayName("the JDBC transaction manager's own failed commit, even hidden behind a failed rollback, is commit_unknown")
    void springSevenCommitFailure_isCommitUnknown() {
        var commit = new DataAccessResourceFailureException("JDBC commit; connection lost",
                state("08006"));
        var hiddenByRollback = new TransactionSystemException("JDBC rollback failed",
                new SQLException("Connection is closed"));
        hiddenByRollback.initApplicationException(commit);

        assertThat(DataErrors.describe(commit, generic).orElseThrow().code()).isEqualTo(DataError.COMMIT_UNKNOWN);
        assertThat(DataErrors.describe(hiddenByRollback, generic).orElseThrow().code())
                .isEqualTo(DataError.COMMIT_UNKNOWN);
    }

    @Test
    void aCommitRefusedForAConstraint_isNotAnUnknownOutcome() {
        var refused = new DataIntegrityViolationException("JDBC commit; duplicate",
                state("23505"));

        assertThat(DataErrors.describe(refused, generic).orElseThrow().code()).isEqualTo(DataError.UNIQUE_VIOLATION);
    }

    @Test
    void aStatementFailure_hiddenByAFailedRollback_isStillAnOutage() {
        var hidden = new TransactionSystemException("JDBC rollback failed",
                new SQLException("Connection is closed"));
        hidden.initApplicationException(state("57P01"));

        assertThat(DataErrors.describe(hidden, generic).orElseThrow().code()).isEqualTo(DataError.PROJECT_UNAVAILABLE);
    }

    @Test
    void aFailedRollback_isNotAnUnknownOutcome() {
        var failure = new TransactionSystemException(
                "Could not roll back JDBC transaction", state("08006"));

        assertThat(DataErrors.describe(failure, generic).orElseThrow().code())
                .isEqualTo(DataError.PROJECT_UNAVAILABLE);
    }

    @Test
    void anErrorTheEngineRaised_isReturnedAsIs() {
        DataError raised = DataError.invalidValue("id", "Invalid value for column 'id'");

        assertThat(DataErrors.describe(new RuntimeException(new DataErrorException(raised)), generic))
                .contains(raised);
    }

    @Test
    void theDialectDecides_whenItKnowsTheError() {
        SqlDialect dialect = Mockito.mock(SqlDialect.class);
        DataError custom = DataError.badRequest(DataError.RAISED_EXCEPTION, "Not enough stock");
        Mockito.when(dialect.describeError(Mockito.any())).thenReturn(Optional.of(custom));

        assertThat(DataErrors.describe(new RuntimeException(state("P0001")), dialect)).contains(custom);
    }

    @Test
    void withoutADialect_theSqlStateDecides() {
        assertThat(DataErrors.describe(state("23505"), null).orElseThrow().status()).isEqualTo(409);
    }

    @Test
    void restBody_carriesCodeMessageAndWhatTheErrorNames() {
        DataError error = DataError.conflict(DataError.UNIQUE_VIOLATION, "duplicate", "users_email_key");

        assertThat(error.restBody()).containsEntry("code", "unique_violation")
                .containsEntry("message", "duplicate")
                .containsEntry("error", "duplicate")
                .containsEntry("constraint", "users_email_key")
                .doesNotContainKey("column");
    }

    @Test
    @SuppressWarnings("unchecked")
    void graphqlError_carriesTheCodeInExtensions() {
        DataError error = DataError.invalidValue("created_at", "Invalid value for column 'created_at'");

        Map<String, Object> extensions = (Map<String, Object>) error.graphqlError().get("extensions");
        assertThat(error.graphqlError()).containsEntry("message", "Invalid value for column 'created_at'");
        assertThat(extensions).containsEntry("code", "invalid_value").containsEntry("column", "created_at")
                .doesNotContainKey("constraint");
    }

    @Test
    void withColumn_namesTheColumnOnce() {
        DataError error = DataError.badRequest(DataError.INVALID_VALUE, "invalid input syntax for type uuid: \"x\"");

        DataError named = error.withColumn("id");
        assertThat(named.column()).isEqualTo("id");
        assertThat(named.message()).isEqualTo("Invalid value for column 'id': invalid input syntax for type uuid: \"x\"");
        assertThat(named.withColumn("other")).isEqualTo(named);
    }

    @Test
    @DisplayName("a database that is waking is a retryable 503 that says so, not 'unavailable'")
    void aWakingDatabase_isARetryable503() {
        DataError waking = DataError.databaseWaking();

        assertThat(waking.status()).isEqualTo(503);
        assertThat(waking.code()).isEqualTo(DataError.DATABASE_WAKING);
        assertThat(waking.message()).isEqualTo("Database is waking, retry shortly");
        assertThat(waking.retryAfterSeconds().orElseThrow()).isPositive();
        assertThat(waking.restBody()).containsEntry("code", "database_waking");
        assertThat(waking.graphqlError()).containsEntry("extensions", Map.of("code", "database_waking"));
    }

    @Test
    @DisplayName("only a waking database carries a Retry-After; an outage or a pause says nothing of when")
    void otherUnavailableAnswersCarryNoRetryAfter() {
        assertThat(DataError.projectUnavailable().retryAfterSeconds()).isEmpty();
        assertThat(DataError.projectPaused().retryAfterSeconds()).isEmpty();
        assertThat(DataError.commitUnknown().retryAfterSeconds()).isEmpty();
    }

    @Test
    @DisplayName("a waking database is found behind the wrapper a failed transaction start adds")
    void aWakingDatabase_isFoundBehindATransactionFailure() {
        Throwable wrapped = new org.springframework.transaction.CannotCreateTransactionException(
                "Could not open JDBC Connection for transaction", new DataErrorException(DataError.databaseWaking()));

        assertThat(DataErrors.describe(wrapped, generic)).map(DataError::code).contains(DataError.DATABASE_WAKING);
    }

    @Test
    @DisplayName("a write on a read-only database is a 409 that says reading works, without claiming why")
    void readOnlyTransaction() {
        DataError error = DataErrors.describe(state("25006"), generic).orElseThrow();

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("database_read_only");
        assertThat(error.message()).contains("Reading works").contains("If its disk is nearly full");
    }

    /** What the driver throws: its state and words, no vendor code, and where it was thrown. */
    private static final class PacketTooBigException extends SQLException {
        PacketTooBigException(String thrownIn) {
            super("Packet for query is too large (1200000 > 1048576).", "S1000");
            setStackTrace(new StackTraceElement[] {
                    new StackTraceElement("com.mysql.cj.jdbc.ClientPreparedStatement", thrownIn, "Statement.java", 1)});
        }
    }

    @Test
    void aStatementTooLargeToSend_isNotCalledALargeResult() {
        DataError error = DataErrors.describe(new RuntimeException(new PacketTooBigException("executeUpdateInternal")), null).orElseThrow();

        assertThat(error.status()).isEqualTo(413);
        assertThat(error.code()).isEqualTo("payload_too_large");
        assertThat(error.message()).contains("Nothing was written");
    }

    @Test
    void aPacketTooLargeFromAQuery_isALargeResult() {
        DataError error = DataErrors.describe(new PacketTooBigException("executeQuery"), null).orElseThrow();

        assertThat(error.code()).isEqualTo(DataError.RESULT_TOO_LARGE);
    }

    /** A message a customer's own trigger raises has a vendor code, whatever state and words it chose. */
    @Test
    void anErrorTheDatabaseRaisesWithTheDriversWords_isNotCalledALargeResult() {
        SQLException raised = new SQLException("Packet for query is too large (2 > 1).", "S1000", 1644);

        assertThat(DataErrors.overMysqlPacketBound(raised)).isFalse();
        assertThat(DataErrors.describe(raised, null)).isEmpty();
    }
}
