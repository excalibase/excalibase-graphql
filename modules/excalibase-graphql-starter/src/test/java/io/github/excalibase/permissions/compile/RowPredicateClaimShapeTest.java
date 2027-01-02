package io.github.excalibase.permissions.compile;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static io.github.excalibase.permissions.compile.FixtureSchema.NOTES;
import static io.github.excalibase.permissions.compile.PermissionDialect.POSTGRES;
import static org.assertj.core.api.Assertions.assertThat;

/** Live changes are decided in memory: for a login value of any shape they must pick the rows the database picks. */
class RowPredicateClaimShapeTest {

    private static final List<Object> VALUES = List.of(Map.of("a", 1), Map.of(), List.of("open", "x"), List.of(),
            List.of("open", Map.of("a", 1)), "open");

    private static List<String> rules() {
        List<String> rules = new ArrayList<>();
        for (String operator : List.of("_eq", "_neq", "_in", "_nin", "_gt", "_nlike")) {
            String compare = "{\"status\":{\"" + operator + "\":\"X-Excalibase-C\"}}";
            String either = "{\"_or\":[{\"id\":{\"_eq\":3}}," + compare + "]}";
            rules.add(compare);
            rules.add("{\"_not\":" + compare + "}");
            rules.add(either);
            rules.add("{\"_not\":" + either + "}");
        }
        rules.add("{\"X-Excalibase-C\":{\"_neq\":\"x\"}}");
        rules.add("{\"_not\":{\"X-Excalibase-C\":{\"_eq\":\"x\"}}}");
        rules.add("{\"X-Excalibase-C\":{\"_nin\":[\"open\",\"{}\"]}}");
        return rules;
    }

    private static Set<String> inDatabase(String rule, SessionBinding binding) {
        SqlFragment filter = FilterCompiler.compile(POSTGRES, FixtureSchema.parse(rule), NOTES, "t",
                DifferentialFixture.schema(), binding, new ParamNamer("p"));
        return new TreeSet<>(new NamedParameterJdbcTemplate(DifferentialFixture.dataSource())
                .queryForList("SELECT t.id::text FROM " + NOTES + " t WHERE " + filter.sql(), filter.params(),
                        String.class));
    }

    @Test
    void liveChangesDecideAsTheDatabase() {
        List<Map<String, Object>> rows = new JdbcTemplate(DifferentialFixture.dataSource())
                .queryForList("SELECT * FROM " + NOTES);
        for (Object value : VALUES) {
            SessionBinding binding = new SessionBinding(Map.of("x-excalibase-c", value));
            for (String rule : rules()) {
                RowPredicate predicate = RowPredicate.compile(POSTGRES, FixtureSchema.parse(rule), NOTES,
                        DifferentialFixture.schema(), binding);
                Set<String> inMemory = new TreeSet<>();
                boolean asks = false;
                for (Map<String, Object> row : rows) {
                    RowPredicate.Outcome outcome = predicate.test(row);
                    asks |= outcome == RowPredicate.Outcome.NEEDS_DATABASE;
                    if (outcome == RowPredicate.Outcome.MATCH) {
                        inMemory.add(String.valueOf(row.get("id")));
                    }
                }
                // Ordering text is left to the database, which then decides with the same SQL.
                if (!asks) {
                    assertThat(inMemory).as("%s with %s", rule, value).isEqualTo(inDatabase(rule, binding));
                } else {
                    assertThat(rule).as("only ordering asks, with %s", value).contains("_gt");
                }
            }
        }
    }

    @Test
    void anObjectReachesNoRowThroughANegation() {
        SessionBinding binding = new SessionBinding(Map.of("x-excalibase-c", Map.of("a", 1)));
        assertThat(inDatabase("{\"_not\":{\"status\":{\"_eq\":\"X-Excalibase-C\"}}}", binding)).isEmpty();
        assertThat(inDatabase("{\"status\":{\"_neq\":\"X-Excalibase-C\"}}", binding)).isEmpty();
    }
}
