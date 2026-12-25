package io.github.excalibase.mysql;

import io.github.excalibase.compiler.BoundedAnswers;
import io.github.excalibase.compiler.KeyedMutationExecutor;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Runs MySQL's keyed writes on the caller's connection and transaction. */
public class MysqlMutationExecutor extends KeyedMutationExecutor {

    public MysqlMutationExecutor() {
        super("MySQL");
    }

    /** Each root field reads its rows back on its own, so their sum is held to the same limit. */
    @Override
    public String execute(SqlCompiler.CompiledQuery compiled, MapSqlParameterSource params,
                          NamedParameterJdbcTemplate namedJdbc) {
        String answer = super.execute(compiled, params, namedJdbc);
        if (namedJdbc.getJdbcOperations() instanceof BoundedAnswers bounded
                && answer.getBytes(StandardCharsets.UTF_8).length > bounded.maxAnswerBytes()) {
            throw new DataErrorException(DataError.resultTooLarge());
        }
        return answer;
    }
}
