package io.github.excalibase.rest.controller;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import io.micronaut.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;

class RestErrorsWakingTest {

    @Test
    @DisplayName("a waking database is a 503 database_waking with a Retry-After header")
    void response_carriesRetryAfterForAWakingDatabase() {
        HttpResponse<Object> answer = RestErrors.response(DataError.databaseWaking());

        assertThat(answer.getStatus().getCode()).isEqualTo(503);
        assertThat(String.valueOf(answer.body())).contains("database_waking");
        assertThat(answer.getHeaders().get("Retry-After")).isEqualTo("3");
    }

    @Test
    @DisplayName("control: an unreachable database says nothing of when to retry")
    void response_carriesNoRetryAfterForAnOutage() {
        HttpResponse<Object> answer = RestErrors.response(DataError.projectUnavailable());

        assertThat(answer.getStatus().getCode()).isEqualTo(503);
        assertThat(answer.getHeaders().contains("Retry-After")).isFalse();
    }

    @Test
    @DisplayName("a transaction that could not begin because the database is waking says so; any other cause stays 'unavailable'")
    void unreachable_toldApartFromWaking() {
        CannotCreateTransactionException waking = new CannotCreateTransactionException("Could not open JDBC Connection for transaction",
                new DataErrorException(DataError.databaseWaking()));
        CannotCreateTransactionException refused = new CannotCreateTransactionException("Could not open JDBC Connection for transaction",
                new java.sql.SQLTransientConnectionException("pool - Connection is not available"));

        assertThat(String.valueOf(RestErrors.databaseUnreachable(waking).body())).contains("database_waking");
        assertThat(RestErrors.databaseUnreachable(waking).getHeaders().get("Retry-After")).isEqualTo("3");
        assertThat(String.valueOf(RestErrors.databaseUnreachable(refused).body())).contains("project_unavailable");
    }
}
