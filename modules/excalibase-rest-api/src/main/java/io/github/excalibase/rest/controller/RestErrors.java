package io.github.excalibase.rest.controller;

import io.github.excalibase.SqlDialect;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrors;
import io.github.excalibase.errors.RefusedStatements;
import io.micrometer.core.instrument.MeterRegistry;
import io.github.excalibase.rest.compiler.RestQueryCompiler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpResponse;
import io.github.excalibase.http.Reply;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The REST answer to a request that failed while it ran: the database's reason as a 4xx the client can act
 * on, or a 500 that says nothing more while the cause is logged here in full.
 */
final class RestErrors {

    private static final Logger log = LoggerFactory.getLogger(RestErrors.class);

    /** The value a Postgres input function quotes: {@code ...: "value"}, or {@code value "v" is out of range ...}. */
    private static final Pattern QUOTED_VALUE =
            Pattern.compile("(?:: |^value (?=.* is out of range))\"(.*?)\"(?:$| is out of range)");

    private RestErrors() {
    }

    /**
     * @param filters the request's filters, to name the column a malformed value was meant for
     * @param serverFault what the 500 says when the failure is the server's own
     * @param meters counts a refused statement; null when the server has no registry
     */
    static HttpResponse<Object> of(Exception failure, SqlDialect dialect,
                                     List<RestQueryCompiler.FilterSpec> filters, String serverFault,
                                     MeterRegistry meters) {
        return of(failure, dialect, filters, serverFault, meters, UnaryOperator.identity());
    }

    /** As {@link #of}, for a request that wrote and whose transaction the failure rolls back. */
    static HttpResponse<Object> ofWrite(Exception failure, SqlDialect dialect,
                                          List<RestQueryCompiler.FilterSpec> filters, String serverFault,
                                          MeterRegistry meters) {
        return of(failure, dialect, filters, serverFault, meters, DataError::asRolledBackWrite);
    }

    private static HttpResponse<Object> of(Exception failure, SqlDialect dialect,
                                             List<RestQueryCompiler.FilterSpec> filters, String serverFault,
                                             MeterRegistry meters, UnaryOperator<DataError> told) {
        return DataErrors.describe(failure, dialect)
                .filter(error -> RefusedStatements.namedByCaller(error, failure, CurrentRequest.text()))
                .map(error -> {
                    RefusedStatements.record(error, CurrentRequest.project(), meters);
                    return error;
                })
                .map(error -> attribute(error, filters))
                .map(told)
                .map(RestErrors::response)
                .orElseGet(() -> {
                    RefusedStatements.codeOnly(failure).ifPresentOrElse(
                            code -> log.error("rest_request_failed code={}", code),
                            () -> log.error("rest_request_failed", failure));
                    return Reply.status(HttpStatus.INTERNAL_SERVER_ERROR)
                            .body(Map.of("error", serverFault, "code", "internal_error"));
                });
    }

    static HttpResponse<Object> response(DataError error) {
        MutableHttpResponse<Object> answer = Reply.status(error.status()).body(error.restBody());
        error.retryAfterSeconds().ifPresent(seconds -> answer.header("Retry-After", Integer.toString(seconds)));
        return answer;
    }

    /** A transaction could not begin: the database is waking when the failure says so, otherwise unreachable. */
    static HttpResponse<Object> databaseUnreachable(Exception failure) {
        return response(DataErrors.describe(failure, null)
                .filter(error -> DataError.DATABASE_WAKING.equals(error.code()))
                .orElseGet(DataError::projectUnavailable));
    }

    /** An invalid value names its column when exactly one filter carried that value. */
    private static DataError attribute(DataError error, List<RestQueryCompiler.FilterSpec> filters) {
        if (!DataError.INVALID_VALUE.equals(error.code()) || error.column() != null || filters.isEmpty()) {
            return error;
        }
        Matcher quoted = QUOTED_VALUE.matcher(error.message());
        if (!quoted.find()) {
            return error;
        }
        String value = quoted.group(1);
        List<String> columns = filters.stream()
                .filter(filter -> carries(filter, value))
                .map(RestQueryCompiler.FilterSpec::column)
                .distinct()
                .toList();
        return columns.size() == 1 ? error.withColumn(columns.getFirst()) : error;
    }

    private static boolean carries(RestQueryCompiler.FilterSpec filter, String value) {
        String raw = Objects.toString(filter.value(), "");
        String inner = raw.startsWith("(") && raw.endsWith(")") ? raw.substring(1, raw.length() - 1) : raw;
        return raw.equals(value) || Arrays.stream(inner.split(",")).map(String::trim).anyMatch(value::equals);
    }
}
