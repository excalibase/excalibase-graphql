package io.github.excalibase.config.datasource;

import io.github.excalibase.compiler.BoundedAnswers;
import io.github.excalibase.errors.DataErrors;
import io.github.excalibase.errors.ResultTooLarge;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;

/**
 * A template that refuses an answer the database cut short, which it reports only as a warning on the statement.
 * It notes whether a read's answer came back missing, because a full warning list is only suspect then.
 */
public class CutResultAwareJdbcTemplate extends JdbcTemplate implements BoundedAnswers {

    /** The column every compiled read answers in, and what an empty answer of it reads. */
    private static final String ANSWER = "body";
    private static final String NO_ROWS = "[]";

    private final ThreadLocal<Boolean> answerMissing = new ThreadLocal<>();

    private final long maxAnswerBytes;

    public CutResultAwareJdbcTemplate(DataSource dataSource) {
        this(dataSource, AnswerLimits.DEFAULT_MYSQL_BYTES);
    }

    public CutResultAwareJdbcTemplate(DataSource dataSource, long maxAnswerBytes) {
        super(dataSource);
        this.maxAnswerBytes = maxAnswerBytes;
    }

    @Override
    public long maxAnswerBytes() {
        return maxAnswerBytes;
    }

    @Override
    public <T> T query(PreparedStatementCreator creator, PreparedStatementSetter setter, ResultSetExtractor<T> extractor)
            throws DataAccessException {
        answerMissing.remove();
        // Through execute, where the statement is still open when it fails: query itself closes it first.
        return execute(creator, statement -> {
            if (setter != null) {
                setter.setValues(statement);
            }
            try (ResultSet results = statement.executeQuery()) {
                T answer = extractor.extractData(results);
                answerMissing.set(isMissing(answer));
                return answer;
            }
        });
    }

    @Override
    public <T> T execute(PreparedStatementCreator creator, PreparedStatementCallback<T> action)
            throws DataAccessException {
        return super.execute(creator, statement -> {
            try {
                return action.doInPreparedStatement(statement);
            } catch (SQLException e) {
                discardIfOverDriverBound(statement, e);
                throw e;
            }
        });
    }

    /**
     * After MySQL's driver refuses a packet over its bound, the rest of that packet is still on the wire: the
     * connection is unusable, under a state the pool does not know. It is ended here, and used once more so the
     * pool hears that it is closed and drops it instead of handing it to the next request.
     */
    private static void discardIfOverDriverBound(PreparedStatement statement, SQLException failure) {
        if (!DataErrors.overMysqlPacketBound(failure)) {
            return;
        }
        try {
            Connection connection = statement.getConnection();
            connection.abort(Runnable::run);
            connection.createStatement().close();
        } catch (SQLException closed) {
            failure.addSuppressed(closed);
        }
    }

    @Override
    protected void handleWarnings(Statement statement) throws SQLException {
        boolean missing = Boolean.TRUE.equals(answerMissing.get());
        answerMissing.remove();
        ResultTooLarge.refuseIfCut(statement.getWarnings(), missing);
        super.handleWarnings(statement);
    }

    /** No answer: nothing, or a list with no row, or only rows with no value (a REST read answers one row map). */
    private static boolean isMissing(Object answer) {
        if (answer instanceof Collection<?> rows) {
            return rows.stream().allMatch(CutResultAwareJdbcTemplate::isMissingRow);
        }
        return answer == null;
    }

    /**
     * A row of no value: nothing, or a row map (a REST read's) whose answer column holds no rows: NULL, or the empty
     * array a dialect coalesces a NULL aggregate into. With a full warning list the two cannot be told from a read
     * that matched nothing, so that is refused too.
     */
    private static boolean isMissingRow(Object row) {
        if (row == null) {
            return true;
        }
        if (row instanceof Map<?, ?> values) {
            return values.values().stream().allMatch(Objects::isNull)
                    || values.containsKey(ANSWER) && (values.get(ANSWER) == null || NO_ROWS.equals(values.get(ANSWER)));
        }
        return false;
    }
}
