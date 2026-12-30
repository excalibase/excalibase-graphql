package io.github.excalibase.mysql;

import io.github.excalibase.errors.DataError;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;

class MysqlErrorsTest {

    private final MysqlDialect dialect = new MysqlDialect();

    private DataError describe(SQLException failure) {
        return dialect.describeError(failure).orElseThrow();
    }

    @Test
    void aDuplicateEntry_isAConflictNamingTheKey() {
        DataError error = describe(new SQLIntegrityConstraintViolationException(
                "Duplicate entry 'a@b.c' for key 'users.email_unique'", "23000", 1062));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo(DataError.UNIQUE_VIOLATION);
        assertThat(error.constraint()).isEqualTo("email_unique");
        assertThat(error.message()).doesNotContain("users.");
    }

    @Test
    void mysqlInsertsBeforeTheLookupOfAnUpsert_andRecognisesADuplicateAnywhereInTheCauseChain() {
        SQLException duplicate = new SQLIntegrityConstraintViolationException("Duplicate entry '1' for key 'PRIMARY'", "23000", 1062);

        assertThat(dialect.insertsBeforeLookup()).isTrue();
        assertThat(dialect.isDuplicateKey(new IllegalStateException("wrapped", duplicate))).isTrue();
        assertThat(dialect.isDuplicateKey(new SQLException("deadlock", "40001", 1213))).isFalse();
    }

    @Test
    void aForeignKeyFailure_namesTheConstraintButNoSchema() {
        DataError error = describe(new SQLIntegrityConstraintViolationException(
                "Cannot add or update a child row: a foreign key constraint fails (`appdb`.`orders`, CONSTRAINT "
                        + "`orders_customer_fk` FOREIGN KEY (`customer_id`) REFERENCES `customers` (`id`))",
                "23000", 1452));

        assertThat(error.status()).isEqualTo(400);
        assertThat(error.code()).isEqualTo(DataError.FOREIGN_KEY_VIOLATION);
        assertThat(error.constraint()).isEqualTo("orders_customer_fk");
        assertThat(error.message()).doesNotContain("appdb");
        assertThat(describe(new SQLIntegrityConstraintViolationException("Cannot delete or update a parent row: "
                + "a foreign key constraint fails (`appdb`.`orders`, CONSTRAINT `fk2` FOREIGN KEY (`c`))", "23000", 1451))
                .constraint()).isEqualTo("fk2");
    }

    @Test
    void checkAndNotNull_areBadRequests() {
        assertThat(describe(new SQLException("Check constraint 'positive_total' is violated.", "HY000", 3819)))
                .extracting(DataError::code, DataError::constraint)
                .containsExactly(DataError.CHECK_VIOLATION, "positive_total");
        assertThat(describe(new SQLIntegrityConstraintViolationException("Column 'name' cannot be null", "23000", 1048)))
                .extracting(DataError::code, DataError::column)
                .containsExactly(DataError.NOT_NULL_VIOLATION, "name");
        assertThat(describe(new SQLException("Field 'name' doesn't have a default value", "HY000", 1364)))
                .extracting(DataError::code, DataError::column)
                .containsExactly(DataError.NOT_NULL_VIOLATION, "name");
    }

    @Test
    void aSignal_answersItsMessage() {
        DataError error = describe(new SQLException("Not enough stock", "45000", 1644));

        assertThat(error.code()).isEqualTo(DataError.RAISED_EXCEPTION);
        assertThat(error.message()).isEqualTo("Not enough stock");
    }

    @Test
    void anIncorrectValue_isAnInvalidValue() {
        assertThat(describe(new SQLException("Incorrect integer value: 'x' for column 'age' at row 1", "HY000", 1366)))
                .extracting(DataError::code, DataError::column)
                .containsExactly(DataError.INVALID_VALUE, "age");
        assertThat(describe(new SQLException("Data too long for column 'name' at row 1", "22001", 1406)).code())
                .isEqualTo(DataError.INVALID_VALUE);
    }

    @Test
    void aDeniedCommand_isForbiddenWithoutTheDatabaseUser() {
        DataError error = describe(new SQLException(
                "INSERT command denied to user 'app'@'10.0.0.5' for table 'secrets'", "42000", 1142));

        assertThat(error.status()).isEqualTo(403);
        assertThat(error.message()).doesNotContain("10.0.0.5").doesNotContain("'app'");
    }

    @Test
    void aServerFault_isNoClientError() {
        assertThat(dialect.describeError(new SQLException("Table 'x' already exists", "42S01", 1050))).isEmpty();
    }

    @Test
    void aSearchWithoutAFullTextIndex_isABadRequestSayingSo() {
        DataError error = describe(new SQLException("Can't find FULLTEXT index matching the column list", "HY000", 1191));

        assertThat(error.status()).isEqualTo(400);
        assertThat(error.message()).contains("FULLTEXT index");
    }

    @Test
    void aDeadlock_isARetryableConflictWithNoInternalDetail() {
        DataError error = describe(new SQLException("Deadlock found when trying to get lock; try restarting "
                + "transaction (schema `appdb`)", "40001", 1213));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("deadlock_detected");
        assertThat(error.message()).doesNotContain("appdb");
    }

    @Test
    void aLockWaitTimeout_isARetryableConflict() {
        DataError error = describe(new SQLException("Lock wait timeout exceeded", "HY000", 1205));

        assertThat(error.status()).isEqualTo(409);
        assertThat(error.code()).isEqualTo("lock_timeout");
    }

    @Test
    void aWriteOnAReadOnlyServerOrTransaction_isDatabaseReadOnly() {
        for (SQLException refused : new SQLException[] {
                new SQLException("The MySQL server is running with the --read-only option so it cannot execute this statement", "HY000", 1290),
                new SQLException("The MySQL server is running with the --super-read-only option so it cannot execute this statement", "HY000", 1290),
                new SQLException("Cannot execute statement in a READ ONLY transaction.", "25006", 1792),
                new SQLException("Running in read-only mode", "HY000", 1836)}) {
            assertThat(describe(refused)).extracting(DataError::status, DataError::code)
                    .containsExactly(409, DataError.DATABASE_READ_ONLY);
        }
        assertThat(dialect.describeError(new SQLException(
                "The MySQL server is running with the --secure-file-priv option so it cannot execute this statement",
                "HY000", 1290))).isEmpty();
    }

    @Test
    void anUnknownColumnOrTable_isABadRequestInOurWords() {
        assertThat(describe(new SQLException("Unknown column 'zzraw' in 'field list'", "42S22", 1054)))
                .extracting(DataError::status, DataError::code, DataError::databaseCode, DataError::message)
                .containsExactly(400, "unknown_column", "1054", "A column this request uses does not exist");
        assertThat(describe(new SQLException("Table 'appdb.zzraw' doesn't exist", "42S02", 1146)))
                .extracting(DataError::status, DataError::code, DataError::databaseCode, DataError::message)
                .containsExactly(400, "unknown_table", "1146", "A table this request uses does not exist");
    }

    @Test
    void theMissingNameIsReadWithoutItsDatabaseOrAlias() {
        assertThat(describe(new SQLException("Unknown column 'c.zzraw' in 'field list'", "42S22", 1054))
                .missingName()).isEqualTo("zzraw");
        assertThat(describe(new SQLException("Table 'appdb.zzraw' doesn't exist", "42S02", 1146)).missingName())
                .isEqualTo("zzraw");
    }

    @Test
    void aParseError_isTheEnginesUnlessTheSearchTextCausedIt() {
        assertThat(dialect.describeError(new SQLException(
                "You have an error in your SQL syntax; check the manual", "42000", 1064))).isEmpty();
        assertThat(describe(new SQLException("syntax error, unexpected '+'", "42000", 1064)))
                .extracting(DataError::status, DataError::code, DataError::databaseCode)
                .containsExactly(400, DataError.INVALID_VALUE, "1064");
    }

    @Test
    void aRegularExpressionItCannotRead_isAnInvalidValueInOurWords() {
        for (int code : new int[] {3688, 3691, 3696, 3699, 4007}) {
            assertThat(describe(new SQLException("Mismatched parenthesis in regular expression.", "HY000", code)))
                    .extracting(DataError::status, DataError::code, DataError::message)
                    .containsExactly(400, DataError.INVALID_VALUE, "The regular expression is not valid");
        }
    }

    @Test
    void anInternalRegexError_staysTheServers() {
        assertThat(dialect.describeError(new SQLException("Internal error in the regular expression library.",
                "HY000", 3687))).isEmpty();
    }

    /** MySQL quotes the value it refused; a JSON object reaches it as a written-out Java object, class names and all. */
    private static final String SERIALIZED = "\\xAC\\xED\\x00\\x05sr\\x00\\x17java.util.LinkedHashMap4";

    private static io.github.excalibase.errors.DataError refusal(String message, int code) {
        return MysqlErrors.describe(new java.sql.SQLException(message, "HY000", code)).orElseThrow();
    }

    @org.junit.jupiter.api.Test
    void aWrittenOutObjectIsNotQuotedBack() {
        var error = refusal("Incorrect integer value: '" + SERIALIZED + "' for column 'qty' at row 1", 1366);

        org.assertj.core.api.Assertions.assertThat(error.message()).isEqualTo("Invalid value for column 'qty'");
        org.assertj.core.api.Assertions.assertThat(error.code()).isEqualTo(io.github.excalibase.errors.DataError.INVALID_VALUE);
    }

    @org.junit.jupiter.api.Test
    void aWrittenOutObjectWithoutAColumnIsNotQuotedBack() {
        org.assertj.core.api.Assertions.assertThat(refusal("Truncated incorrect INTEGER value: '" + SERIALIZED + "'", 1292)
                .message()).isEqualTo("Invalid value");
    }

    @org.junit.jupiter.api.Test
    void anyOtherRefusedValueIsStillQuoted() {
        org.assertj.core.api.Assertions.assertThat(refusal("Incorrect integer value: 'ten' for column 'qty' at row 1", 1366)
                .message()).contains("'ten'", "'qty'");
    }
}
