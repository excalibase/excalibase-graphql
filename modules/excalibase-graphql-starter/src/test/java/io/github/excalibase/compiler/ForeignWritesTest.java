package io.github.excalibase.compiler;

import io.github.excalibase.schema.SchemaInfo;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ForeignWritesTest {

    private static final String BY_PLACE = "[{\"Plan\":{\"Node Type\":\"ModifyTable\",\"Operation\":\"Update\",\"Schema\":\"s\","
            + "\"Relation Name\":\"t\",\"Remote SQL\":\"UPDATE t SET a = $2 WHERE ctid = $1\"}}]";
    private static final String WHOLE = "[{\"Plan\":{\"Node Type\":\"ModifyTable\",\"Operation\":\"Update\",\"Plans\":"
            + "[{\"Node Type\":\"Foreign Scan\",\"Filter\":\"ctid = $1\",\"Remote SQL\":\"UPDATE t SET a = 'ctid'\"}]}}]";

    private final SchemaInfo schema = new SchemaInfo();
    private final Map<String, Object> params = new HashMap<>();
    private final List<String> asked = new ArrayList<>();

    @Test
    void aTableKeptHereAsksNothing() throws SQLException {
        assertThat(ForeignWrites.guard(schema, "t", "\"t\"", "u", params)).isEmpty();
        assertThat(params).isEmpty();
        assertThat(ForeignWrites.judged("UPDATE t", params, this::never)).isEqualTo("UPDATE t");
    }

    @Test
    void aWriteSentWholeRunsAsItWas() throws SQLException {
        schema.addReachesForeign("t");
        String sql = "UPDATE t WHERE id = 1" + ForeignWrites.guard(schema, "t", "\"t\"", "u", params);
        assertThat(sql).doesNotContain("ctid");
        assertThat(ForeignWrites.judged(sql, params, answering(WHOLE))).isEqualTo(sql);
        assertThat(asked.getFirst()).contains("force_custom_plan");
        assertThat(asked).hasSize(2);
    }

    @Test
    void aWriteByPlaceLooksEachPlaceUp() throws SQLException {
        schema.addReachesForeign("t");
        String sql = "UPDATE t WHERE id = 1" + ForeignWrites.guard(schema, "t", "\"t$1\"", "u", params);
        assertThat(ForeignWrites.judged(sql, params, answering(BY_PLACE)))
                .contains("u.ctid", "\"t$1\"", ForeignWrites.SQL_MARKER).doesNotContain(":foreign");
    }

    @Test
    void aQuestionThatFailsWritesNothing() {
        schema.addReachesForeign("t");
        String sql = "UPDATE t WHERE id = 1" + ForeignWrites.guard(schema, "t", "\"t\"", "u", params);
        ForeignWrites.Asker cutOff = answering("cut off");
        assertThatThrownBy(() -> ForeignWrites.judged(sql, params, this::never)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> ForeignWrites.judged(sql, params, cutOff)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aViewIsWrittenOnlyAfterTheTableBehindItWasLookedAt() throws SQLException {
        String sql = throughAView();
        assertThat(ForeignWrites.judged(sql, params, looking("yes", "0"))).isEqualTo(sql);
        ForeignWrites.Asker heldTwice = looking("yes", "1");
        ForeignWrites.Asker mayNotAsk = looking("no", "0");
        assertThatThrownBy(() -> ForeignWrites.judged(sql, params, heldTwice))
                .satisfies(e -> assertThat(ForeignWrites.refusal(e)).contains(ForeignWrites.REFUSED));
        assertThatThrownBy(() -> ForeignWrites.judged(sql, params, mayNotAsk))
                .satisfies(e -> assertThat(ForeignWrites.refusal(e)).contains(ForeignWrites.REFUSED));
    }

    @Test
    void aMissingRightBehindAViewIsNamed() {
        String sql = throughAView();
        ForeignWrites.Asker noRight = looking("no right", "0");
        assertThatThrownBy(() -> ForeignWrites.judged(sql, params, noRight))
                .satisfies(e -> assertThat(ForeignWrites.refusal(e)).hasValueSatisfying(
                        message -> assertThat(message).contains("SELECT", "nothing was written")));
    }

    private String throughAView() {
        schema.addReachesForeign("v");
        schema.addView("v");
        return "UPDATE v WHERE id = 1" + ForeignWrites.guard(schema, "v", "\"v\"", "u", params);
    }

    private ForeignWrites.Asker looking(String mayAsk, String heldTwice) {
        return (sql, values) -> sql.startsWith("EXPLAIN") ? BY_PLACE
                : sql.startsWith("SELECT CASE") ? mayAsk : heldTwice;
    }

    private String never(String sql, Map<String, Object> values) throws SQLException {
        throw new SQLException("asked " + sql);
    }

    private ForeignWrites.Asker answering(String plan) {
        return (sql, values) -> {
            asked.add(sql);
            return sql.startsWith("EXPLAIN") ? plan : "";
        };
    }
}
