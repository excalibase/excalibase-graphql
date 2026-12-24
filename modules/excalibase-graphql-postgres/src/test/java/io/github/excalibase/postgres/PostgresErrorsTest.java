package io.github.excalibase.postgres;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.RefusedStatements;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.sql.SQLException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class PostgresErrorsTest {

    private final PostgresDialect dialect = new PostgresDialect();

    /** A server error as the driver receives it: fields separated by NUL, each led by its one-letter tag. */
    private static PSQLException server(String state, String message, String... extra) {
        StringBuilder fields = new StringBuilder("SERROR\0VERROR\0C").append(state).append('\0')
                .append('M').append(message).append('\0');
        for (String field : extra) {
            fields.append(field).append('\0');
        }
        return new PSQLException(new ServerErrorMessage(fields.toString()));
    }

    private DataError describe(SQLException failure) {
        return dialect.describeError(failure).orElseThrow();
    }

    @Test
    void aUniqueViolation_isAConflictNamingTheConstraint() {
        DataError error = describe(server("23505", "duplicate key value violates unique constraint \"users_email_key\"",
                "DKey (email)=(a@b.c) already exists.", "nusers_email_key", "tusers", "spublic"));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo(DataError.UNIQUE_VIOLATION);
        assertThat(error.constraint()).isEqualTo("users_email_key");
        assertThat(error.message()).isEqualTo("duplicate key value violates unique constraint \"users_email_key\"");
    }

    @Test
    void foreignKeyCheckNotNullAndExclusion_areBadRequests() {
        assertThat(describe(server("23503", "insert or update on table \"orders\" violates foreign key constraint \"fk\"",
                "nfk"))).extracting(DataError::status, DataError::code, DataError::constraint)
                .containsExactly(400, DataError.FOREIGN_KEY_VIOLATION, "fk");
        assertThat(describe(server("23514", "new row for relation \"orders\" violates check constraint \"positive\"",
                "npositive"))).extracting(DataError::code, DataError::constraint)
                .containsExactly(DataError.CHECK_VIOLATION, "positive");
        assertThat(describe(server("23502", "null value in column \"name\" of relation \"t\" violates not-null constraint",
                "cname"))).extracting(DataError::code, DataError::column)
                .containsExactly(DataError.NOT_NULL_VIOLATION, "name");
        assertThat(describe(server("23P01", "conflicting key value violates exclusion constraint \"no_overlap\"",
                "nno_overlap"))).extracting(DataError::status, DataError::code)
                .containsExactly(400, DataError.EXCLUSION_VIOLATION);
    }

    @Test
    void aRaise_answersOnlyTheRaisedMessage() {
        DataError error = describe(server("P0001", "Not enough stock for product 7",
                "WPL/pgSQL function reserve_stock() line 15 at RAISE", "Fpl_exec.c", "L3911", "Rexec_stmt_raise"));

        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo(DataError.RAISED_EXCEPTION);
        assertThat(error.message()).isEqualTo("Not enough stock for product 7");
        assertThat(error.restBody().toString()).doesNotContain("PL/pgSQL").doesNotContain("line 15");
    }

    @Test
    void aMalformedValue_isAnInvalidValue() {
        DataError error = describe(server("22P02", "invalid input syntax for type uuid: \"nope\""));

        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo(DataError.INVALID_VALUE);
        assertThat(error.message()).isEqualTo("invalid input syntax for type uuid: \"nope\"");
    }

    @Test
    void aValueOfTheWrongTypeForAColumn_isAnInvalidValueNamingTheColumn() {
        DataError error = describe(server("42804",
                "column \"qty\" is of type integer but expression is of type character varying"));

        assertThat(error).extracting(DataError::status, DataError::code, DataError::column)
                .containsExactly(400, DataError.INVALID_VALUE, "qty");
    }

    @Test
    void aTypeMismatchThatIsNotAColumnValue_staysUndescribed() {
        SQLException inUnion = server("42804", "UNION types integer and text cannot be matched");
        SQLException inFunction = server("42804",
                "column \"qty\" is of type integer but expression is of type text", "WPL/pgSQL function f() line 3 at SQL statement");

        assertThat(dialect.describeError(inUnion)).isEmpty();
        assertThat(dialect.describeError(inFunction)).isEmpty();
    }

    @Test
    void anInsufficientPrivilege_isForbidden() {
        DataError error = describe(server("42501", "permission denied for table secrets"));

        assertThat(error.status()).isEqualTo(403);
        assertThat(error.code()).isEqualTo(DataError.PERMISSION_DENIED);
    }

    @Test
    void aServerFault_isNoClientError() {
        assertThat(dialect.describeError(server("XX000", "could not open file \"base/1/2\": No such file"))).isEmpty();
        assertThat(dialect.describeError(server("42P07", "relation \"x\" already exists"))).isEmpty();
    }

    @Test
    void anUnknownOnConflictConstraint_isAnInvalidValueNamingIt() {
        DataError error = describe(server("42704", "constraint \"nope\" for table \"users\" does not exist"));

        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo(DataError.INVALID_VALUE);
        assertThat(error.message()).isEqualTo("constraint \"nope\" for table \"users\" does not exist");
    }

    @Test
    void aHostileLongMessage_isDecidedInLinearTime() {
        String hostileHead = "constraint \"" + "\" for table \"".repeat(20_000);
        String hostileNoTail = "constraint \"" + "a\" for table \"b".repeat(20_000);
        String hostileOverlap = "constraint \"" + "\" does not exist".repeat(20_000);

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertThat(PostgresErrors.isMissingConstraint(hostileHead)).isFalse();
            assertThat(PostgresErrors.isMissingConstraint(hostileNoTail)).isFalse();
            assertThat(PostgresErrors.isMissingConstraint(hostileOverlap)).isFalse();
            assertThat(PostgresErrors.isMissingConstraint(hostileNoTail + "\" does not exist")).isTrue();
        });
    }

    @Test
    void theMissingConstraintMessage_stillParsesWithOddNames() {
        assertThat(PostgresErrors.isMissingConstraint("constraint \"a\" for table \"b\" does not exist")).isTrue();
        assertThat(PostgresErrors.isMissingConstraint("constraint \"a\nb\" for table \"c\" does not exist")).isTrue();
        assertThat(PostgresErrors.isMissingConstraint("constraint \"a\" does not exist")).isFalse();
        assertThat(PostgresErrors.isMissingConstraint("constraint \"a\" for table \" does not exist")).isFalse();
    }

    @Test
    void anyOtherUndefinedObject_isNoClientError() {
        assertThat(dialect.describeError(server("42704", "type \"mood\" does not exist"))).isEmpty();
        assertThat(dialect.describeError(server("42704", "role \"app\" does not exist"))).isEmpty();
        assertThat(dialect.describeError(server("42704", "constraint \"nope\" does not exist"))).isEmpty();
    }

    @Test
    void aMissingConstraintInsideAFunctionOrTrigger_isNoClientError() {
        assertThat(dialect.describeError(server("42704", "constraint \"gone\" for table \"audit\" does not exist",
                "WPL/pgSQL function audit_row() line 3 at SQL statement"))).isEmpty();
    }

    @Test
    void aFailureWithoutServerDetail_fallsBackToTheSqlState() {
        DataError error = describe(new SQLException("ERROR: duplicate key\n  Where: SQL statement", "23505"));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.message()).doesNotContain("Where");
    }

    @Test
    void aWriteInAReadOnlyTransaction_isAConflictInTheEnginesOwnWords() {
        DataError error = describe(server("25006", "cannot execute INSERT in a read-only transaction"));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo(DataError.DATABASE_READ_ONLY);
        assertThat(error.message()).doesNotContain("INSERT");
    }

    @Test
    void aNameTheStatementUsesAndTheDatabaseLacks_isABadRequestInOurWords() {
        DataError error = describe(server("42703", "column t.zzraw does not exist"));

        assertThat(error).extracting(DataError::status, DataError::code, DataError::databaseCode)
                .containsExactly(400, "unknown_column", "42703");
        assertThat(error.restBody().toString()).doesNotContain("zzraw");
        assertThat(RefusedStatements.CODES).containsExactlyInAnyOrder("42703", "42P01", "42601", "1054", "1146",
                "1064");
    }

    @Test
    void theMissingNameIsReadWithoutItsSchemaOrAlias() {
        assertThat(describe(server("42703", "column t.zzraw does not exist")).missingName()).isEqualTo("zzraw");
        assertThat(describe(server("42703", "column \"zz raw\" of relation \"t\" does not exist")).missingName())
                .isEqualTo("zz raw");
        assertThat(describe(server("42P01", "relation \"public.zzraw\" does not exist")).missingName())
                .isEqualTo("zzraw");
    }

    @Test
    void aMistakeOnlyTheEnginesSqlCanMake_isNoRefusalOfTheRequest() {
        assertThat(dialect.describeError(server("42P01", "missing FROM-clause entry for table \"c\""))).isEmpty();
        assertThat(dialect.describeError(server("42702", "column reference \"id\" is ambiguous"))).isEmpty();
        assertThat(dialect.describeError(server("42883", "operator does not exist: integer ~ unknown"))).isEmpty();
        assertThat(dialect.describeError(server("42725", "function f(unknown) is not unique"))).isEmpty();
        assertThat(dialect.describeError(server("42846", "cannot cast type integer to point"))).isEmpty();
    }

    @Test
    void theSameCodeRaisedInsideAFunction_isNotTheRequests() {
        assertThat(dialect.describeError(server("42703", "column t.x does not exist",
                "WPL/pgSQL function f() line 3 at SQL statement"))).isEmpty();
        assertThat(dialect.describeError(server("42601", "syntax error in tsquery: \"a b\"",
                "WPL/pgSQL function f() line 3 at SQL statement"))).isEmpty();
    }

    @Test
    void aSyntaxOrGroupingError_isTheEnginesUnlessTheSearchTextCausedIt() {
        assertThat(dialect.describeError(server("42601", "syntax error at or near \"FORM\""))).isEmpty();
        assertThat(dialect.describeError(server("42803", "column must appear in the GROUP BY clause"))).isEmpty();
        assertThat(describe(server("42601", "syntax error in tsquery: \"a b\"")))
                .extracting(DataError::status, DataError::code, DataError::message)
                .containsExactly(400, DataError.INVALID_VALUE, "The full-text search expression is not valid");
    }
}
