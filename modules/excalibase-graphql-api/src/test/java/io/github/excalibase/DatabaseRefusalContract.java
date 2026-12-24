package io.github.excalibase;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.github.excalibase.errors.RefusedStatements;
import io.github.excalibase.schema.GraphqlSchemaManager;
import io.github.excalibase.support.CapturedLogs;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A statement the database refuses because of what it names is a 400 with a sentence of ours, counted by the
 * database's code. The engine's schema copy is not polled here, so a table changed underneath it stays stale.
 */
abstract class DatabaseRefusalContract extends EngineIntegrationTest {

    private static final String REST = "/test-proj/api/v1/";

    @Inject
    MeterRegistry meters;

    @Inject
    GraphqlSchemaManager schemas;

    static Map<String, String> withoutPoll(Map<String, String> properties) {
        properties.put("app.cache.schema-poll-seconds", "3600");
        return properties;
    }

    abstract void execute(String sql);

    abstract String unknownColumnCode();

    abstract String unknownTableCode();

    abstract String badSearchCode();

    /** A full-text expression the database cannot parse, URL encoded. */
    abstract String badSearch();

    abstract void createSearchableTable(String table);

    private double refused(String code) {
        Counter counter = meters.find("excalibase.database.refused").tag("code", code).counter();
        return counter == null ? 0 : counter.count();
    }

    private void assertRefused(HttpAnswer answer, String code, String message) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.json().get("code").asText()).isEqualTo(code);
        assertThat(answer.json().get("message").asText()).isEqualTo(message);
        assertThat(answer.body()).doesNotContain("doomed", "refusal_");
    }

    void loadSchema() {
        schemas.reloadIfSchemaChanged();
    }

    @Test
    @DisplayName("every code is exported at 0 from the start, so a first burst is a rise the alert can see")
    void everyCodeIsCountedFromTheStart() {
        for (String code : List.of("42703", "42P01", "42601", "1054", "1146", "1064")) {
            assertThat(meters.find("excalibase.database.refused").tag("code", code).counter()).as(code).isNotNull();
        }
    }

    @Test
    @DisplayName("the warning names the code and the project, and none of the database's words")
    void warningNamesTheProject() {
        execute("CREATE TABLE refusal_logged (id INT PRIMARY KEY, doomed VARCHAR(40))");
        loadSchema();
        execute("ALTER TABLE refusal_logged DROP COLUMN doomed");
        Logger logger = (Logger) LoggerFactory.getLogger(RefusedStatements.class);
        CapturedLogs logs = new CapturedLogs();
        logs.start();
        logger.addAppender(logs);
        try {
            http.get(REST + "refusal_logged?select=doomed");
            http.graphql("/test-proj/graphql", "{ " + schemaField("RefusalLogged") + " { doomed } }");
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(logs.events()).hasSize(2).allSatisfy(event -> {
            assertThat(event.getFormattedMessage())
                    .isEqualTo("database_refused_statement code=" + unknownColumnCode());
            assertThat(event.getMDCPropertyMap()).containsEntry("tenant", "test-proj");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("a column dropped under the engine is a counted 400, and the next reload forgets it")
    void droppedColumn() {
        execute("CREATE TABLE refusal_columns (id INT PRIMARY KEY, doomed VARCHAR(40), kept VARCHAR(40))");
        loadSchema();
        assertThat(http.get(REST + "refusal_columns?select=id,doomed").status()).isEqualTo(200);
        execute("ALTER TABLE refusal_columns DROP COLUMN doomed");
        double before = refused(unknownColumnCode());

        assertRefused(http.get(REST + "refusal_columns?select=id,doomed"), "unknown_column",
                "A column this request uses does not exist");
        HttpAnswer graphql = http.graphql("/test-proj/graphql", "{ " + schemaField("RefusalColumns") + " { doomed } }");

        assertThat(graphql.json().at("/errors/0/extensions/code").asText()).as(graphql.body())
                .isEqualTo("unknown_column");
        assertThat(refused(unknownColumnCode())).isEqualTo(before + 2);

        loadSchema();
        assertThat(http.get(REST + "refusal_columns?select=id,kept").status()).isEqualTo(200);
        assertThat(http.get(REST + "refusal_columns").body()).doesNotContain("unknown_column");
    }

    abstract String schemaField(String type);

    /** Makes every insert into {@code table} also write to {@code audit}, inside the database. */
    abstract void createAuditTrigger(String table, String audit);

    abstract void dropForeignKey(String table, String constraint);

    @Test
    @DisplayName("a trigger of the database's that writes to a dropped table is a 500, not the caller's mistake")
    void triggerWritingToADroppedTable() {
        execute("CREATE TABLE refusal_triggered (id INT PRIMARY KEY)");
        execute("CREATE TABLE refusal_audit_gone (id INT)");
        createAuditTrigger("refusal_triggered", "refusal_audit_gone");
        loadSchema();
        execute("DROP TABLE refusal_audit_gone");
        double before = refused(unknownTableCode());

        HttpAnswer answer = http.post(REST + "refusal_triggered", "{\"id\":1}", "Content-Type", "application/json");

        assertThat(answer.status()).as(answer.body()).isEqualTo(500);
        assertThat(answer.json().get("code").asText()).isEqualTo("internal_error");
        assertThat(refused(unknownTableCode())).isEqualTo(before);
    }

    @Test
    @DisplayName("a column the engine put into the statement itself is a 500, logged by its code alone")
    void columnTheRequestNeverNamed() {
        execute("CREATE TABLE refusal_parent (id INT PRIMARY KEY)");
        execute("CREATE TABLE refusal_child (id INT PRIMARY KEY, doomed INT, "
                + "CONSTRAINT refusal_child_link FOREIGN KEY (doomed) REFERENCES refusal_parent (id))");
        execute("INSERT INTO refusal_parent VALUES (1)");
        loadSchema();
        dropForeignKey("refusal_child", "refusal_child_link");
        execute("ALTER TABLE refusal_child DROP COLUMN doomed");
        Logger logger = (Logger) LoggerFactory.getLogger("io.github.excalibase.rest.controller.RestErrors");
        CapturedLogs logs = new CapturedLogs();
        logs.start();
        logger.addAppender(logs);
        HttpAnswer answer;
        try {
            // The join names the child's key column; the request does not.
            answer = http.get(REST + "refusal_parent?select=id,refusal_child(id)");
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(answer.status()).as(answer.body()).isEqualTo(500);
        assertThat(logs.events()).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo("rest_request_failed code=" + unknownColumnCode());
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("a column named in a written body is the caller's: 400")
    void droppedColumnInAWrittenBody() {
        execute("CREATE TABLE refusal_written (id INT PRIMARY KEY, doomed VARCHAR(40))");
        loadSchema();
        execute("ALTER TABLE refusal_written DROP COLUMN doomed");

        assertRefused(http.post(REST + "refusal_written", "{\"id\":1,\"doomed\":\"x\"}",
                "Content-Type", "application/json"), "unknown_column",
                "A column this request uses does not exist");
    }

    @Test
    @DisplayName("a table dropped under the engine is a counted 400")
    void droppedTable() {
        execute("CREATE TABLE refusal_tables (id INT PRIMARY KEY)");
        loadSchema();
        assertThat(http.get(REST + "refusal_tables").status()).isEqualTo(200);
        execute("DROP TABLE refusal_tables");
        double before = refused(unknownTableCode());

        assertRefused(http.get(REST + "refusal_tables"), "unknown_table", "A table this request uses does not exist");

        assertThat(refused(unknownTableCode())).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("a full-text expression the database cannot parse is a counted 400")
    void badSearchExpression() {
        createSearchableTable("refusal_search");
        loadSchema();
        double before = refused(badSearchCode());

        assertRefused(http.get(REST + "refusal_search?label=fts." + badSearch()), "invalid_value",
                "The full-text search expression is not valid");

        assertThat(refused(badSearchCode())).isEqualTo(before + 1);
    }
}
