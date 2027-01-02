package io.github.excalibase.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.compiler.ForeignWrites;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.compiler.WriteRetry;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import io.github.excalibase.errors.DataErrors;
import io.github.excalibase.errors.ResultTooLarge;
import io.github.excalibase.compiler.BoundedAnswers;
import io.github.excalibase.config.datasource.AnswerLimits;
import io.github.excalibase.config.datasource.CutResultAwareJdbcTemplate;
import io.github.excalibase.config.datasource.DataSourceConfig;
import io.github.excalibase.config.datasource.TenantDataSourceFactory;
import io.github.excalibase.spi.MutationExecutor;
import io.github.excalibase.utils.SqlUtils;
import io.github.excalibase.http.Reply;
import io.micronaut.http.HttpResponse;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Map;

/**
 * Executes compiled SQL against the database. Row/column security is already
 * baked into the compiled SQL by the engine, so this layer only runs it.
 *
 * <ul>
 *   <li>{@link #executeInContext} — one connection + transaction, so a write and its
 *       read-back (MySQL's two-phase mutations) are atomic and see each other.</li>
 *   <li>{@link #executeQuery} — a single read for a request without a caller. No transaction.</li>
 * </ul>
 */
@Singleton
public class QueryExecutionService {

    private static final Logger log = LoggerFactory.getLogger(QueryExecutionService.class);

    private final NamedParameterJdbcTemplate namedJdbc;
    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    private final long maxAnswerBytes;

    @Inject
    public QueryExecutionService(NamedParameterJdbcTemplate namedJdbc,
                                 DataSource dataSource,
                                 ObjectMapper objectMapper,
                                 AnswerLimits limits) {
        this.maxAnswerBytes = limits.bytes();
        this.namedJdbc = namedJdbc;
        this.dataSource = dataSource;
        this.objectMapper = objectMapper;
    }

    public HttpResponse<Object> executeQuery(SqlCompiler.CompiledQuery compiled,
                                               MapSqlParameterSource params) throws JsonProcessingException {
        String json = namedJdbc.queryForObject(compiled.sql(), params, String.class);
        return wrapResult(json);
    }

    /**
     * Runs a compiled query inside one connection + manual transaction so the
     * two-phase mutation / plain branches share atomicity.
     */
    public HttpResponse<Object> executeInContext(SqlCompiler.CompiledQuery compiled,
                                                   MapSqlParameterSource params,
                                                   MutationExecutor mutationExecutor) throws SQLException, JsonProcessingException {
        return retrying(new WriteRetry.Run(),
                () -> inTransaction(conn -> dispatchInsideTx(conn, compiled, params, mutationExecutor)));
    }

    /**
     * Runs a mutation of ordered statements (several writes, a nested insert) in one connection and
     * transaction, whatever the request's path: a failure anywhere rolls back every statement.
     */
    public HttpResponse<Object> executeSequence(SqlCompiler.CompiledQuery compiled)
            throws SQLException, JsonProcessingException {
        return retrying(new WriteRetry.Run(), () -> inTransaction(conn -> wrapResult(
                new MutationSequenceRunner(conn, compiled.params(), maxAnswerBytes,
                        TenantDataSourceFactory.statementLimit()).run(compiled.sequence()))));
    }

    /** One try of a request's whole transaction. */
    @FunctionalInterface
    private interface Attempt {
        HttpResponse<Object> run() throws SQLException, JsonProcessingException;
    }

    /** The statements of one transaction, on the connection they share. */
    @FunctionalInterface
    private interface Work {
        HttpResponse<Object> on(Connection conn) throws SQLException, JsonProcessingException;
    }

    /** A database that lost a lock to a concurrent request rolled the transaction back, so it can run again. */
    private static HttpResponse<Object> retrying(WriteRetry.Run run, Attempt attempt)
            throws SQLException, JsonProcessingException {
        try {
            return attempt.run();
        } catch (SQLException | JsonProcessingException | RuntimeException e) {
            if (!run.retry(e)) throw e;
        }
        return retrying(run, attempt);
    }

    private HttpResponse<Object> inTransaction(Work work) throws SQLException, JsonProcessingException {
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            boolean committed = false;
            try {
                conn.setAutoCommit(false);
                HttpResponse<Object> result = work.on(conn);
                commit(conn);
                committed = true;
                return result;
            } finally {
                endTransaction(conn, committed, autoCommit);
            }
        }
    }

    /** A connection lost at commit leaves the write's outcome unknown, which the client must be told apart from a refusal. */
    private static void commit(Connection conn) throws SQLException {
        try {
            conn.commit();
        } catch (SQLException e) {
            if (DataErrors.describe(e, null).filter(error -> DataError.PROJECT_UNAVAILABLE.equals(error.code())
                    || DataError.COMMIT_UNKNOWN.equals(error.code())).isPresent()) {
                throw new DataErrorException(DataError.commitUnknown(), e);
            }
            throw e;
        }
    }

    /**
     * Rolls back unless the commit succeeded, whatever ended the work, an {@link Error} included: restoring
     * autocommit on an open transaction commits it. A connection that will not roll back is given up instead.
     */
    private static void endTransaction(Connection conn, boolean committed, boolean autoCommit) {
        if (committed || rolledBack(conn)) {
            restoreAutoCommit(conn, autoCommit);
        } else {
            DataSourceConfig.discard(conn);
        }
    }

    /** A failure here is only logged: it must not replace the failure that made the rollback necessary. */
    private static boolean rolledBack(Connection conn) {
        try {
            conn.rollback();
            return true;
        } catch (SQLException e) {
            log.warn("write_rollback_failed: {}", e.getMessage());
            return false;
        }
    }

    /** On a connection that was lost this fails too, and must not replace the failure that lost it. */
    private static void restoreAutoCommit(Connection conn, boolean autoCommit) {
        try {
            conn.setAutoCommit(autoCommit);
        } catch (SQLException e) {
            log.debug("autocommit not restored: {}", e.getMessage());
        }
    }

    private HttpResponse<Object> dispatchInsideTx(Connection conn,
                                                    SqlCompiler.CompiledQuery compiled,
                                                    MapSqlParameterSource params,
                                                    MutationExecutor mutationExecutor) throws SQLException, JsonProcessingException {
        if (compiled.isTwoPhase()) {
            return executeTwoPhaseOn(conn, compiled, params, mutationExecutor);
        }
        return executePlainOn(conn, compiled);
    }

    // ------------------------------------------------------------------------
    // Per-branch implementations against a shared Connection.
    // ------------------------------------------------------------------------

    private HttpResponse<Object> executePlainOn(Connection conn,
                                                  SqlCompiler.CompiledQuery compiled) throws SQLException, JsonProcessingException {
        String json = value(conn, ForeignWrites.judged(compiled.sql(), compiled.params(),
                (sql, params) -> value(conn, sql, params)), compiled.params());
        return wrapResult(json);
    }

    private static String value(Connection conn, String sql, Map<String, Object> params) throws SQLException {
        SqlUtils.ResolvedSql resolvedSql = SqlUtils.resolveNamedParams(sql, params);
        try (PreparedStatement pstmt = conn.prepareStatement(resolvedSql.sql())) {
            for (int i = 0; i < resolvedSql.values().size(); i++) {
                SqlUtils.bind(pstmt, i + 1, resolvedSql.values().get(i));
            }
            try (var rs = pstmt.executeQuery()) {
                String json = rs.next() ? rs.getString(1) : null;
                ResultTooLarge.refuseIfCut(pstmt.getWarnings(), json == null);
                return json;
            }
        }
    }

    private HttpResponse<Object> executeTwoPhaseOn(Connection conn,
                                                     SqlCompiler.CompiledQuery compiled,
                                                     MapSqlParameterSource params,
                                                     MutationExecutor mutationExecutor) throws JsonProcessingException {
        // Wrap the active connection so the existing MutationExecutor SPI works
        // inside our manual transaction. suppressClose=true keeps lifecycle ours.
        SingleConnectionDataSource scds = new SingleConnectionDataSource(conn, true);
        NamedParameterJdbcTemplate connBoundJdbc = new NamedParameterJdbcTemplate(namedJdbc.getJdbcOperations() instanceof BoundedAnswers bounded
                ? new CutResultAwareJdbcTemplate(scds, bounded.maxAnswerBytes()) : new CutResultAwareJdbcTemplate(scds));
        String json = mutationExecutor.execute(compiled, params, connBoundJdbc);
        return wrapResult(json);
    }

    /**
     * The data is kept as a JSON tree so a null field survives serialization: a mutation whose
     * written row the role may not read answers {@code "field": null}, not a missing key.
     */
    private HttpResponse<Object> wrapResult(String json) throws JsonProcessingException {
        if (json != null) {
            return Reply.ok(Map.of("data", objectMapper.readTree(json)));
        }
        return Reply.ok(Map.of("data", Map.of()));
    }
}
