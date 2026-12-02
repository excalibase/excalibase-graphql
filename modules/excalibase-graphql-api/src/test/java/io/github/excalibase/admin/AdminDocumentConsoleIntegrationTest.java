package io.github.excalibase.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.github.excalibase.support.EngineClient;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.FreePort;
import io.github.excalibase.support.HttpAnswer;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.github.excalibase.admin.AdminTestEngine.HEADER;
import static io.github.excalibase.admin.AdminTestEngine.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

/** The console on an engine started with {@code APP_DATABASE_TYPE=mongodb}: schema, data browser, roles and the REST explorer. */
class AdminDocumentConsoleIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-admin";
    private static final String DATABASE = "consoledb";
    private static final int ADMIN_PORT = FreePort.find();
    private static final String DATA = "/_admin/v1/data/" + PROJECT;
    private static final String VIEW_AS = "X-Excalibase-View-As";
    private static final String ORDERS = "orders";
    private static final String TOTAL = "total";
    private static final String READER = "reader";

    private static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse("mongo:7"))
            .withExposedPorts(27017)
            .waitingFor(Wait.forLogMessage(".*[Ww]aiting for connections.*", 1).withStartupTimeout(Duration.ofMinutes(2)));

    private final EngineClient admin = AdminTestEngine.on(ADMIN_PORT);

    @AfterAll
    static void stop() {
        MONGO.stop();
    }

    private static final String PERMISSIONS = """
            format: 1
            projectId: proj-admin
            tables:
              - table: consoledb.orders
                role: reader
                select:
                  filter: {}
                  columns: ["id", "owner", "total"]
              - table: consoledb.orders
                role: alice
                select:
                  filter: {"owner": {"_eq": "alice"}}
                  columns: ["id", "owner", "total"]
            """;

    private static String uri() {
        return "mongodb://" + MONGO.getHost() + ":" + MONGO.getMappedPort(27017) + "/?directConnection=true";
    }

    @Override
    public Map<String, String> getProperties() {
        MONGO.start();
        try (MongoClient client = MongoClients.create(uri())) {
            var orders = client.getDatabase(DATABASE).getCollection(ORDERS);
            orders.drop();
            orders.insertMany(List.of(
                    new Document("owner", "alice").append(TOTAL, 10).append("secret", "s1"),
                    new Document("owner", "bob").append(TOTAL, 30).append("secret", "s2")));
        }
        Map<String, String> properties = AdminTestEngine.consoleOn(AdminTestEngine.documentFile(PERMISSIONS), -1, ADMIN_PORT);
        properties.put("app.database-type", "mongodb");
        properties.put("app.project-id", PROJECT);
        properties.put("app.mongodb.uri", uri());
        properties.put("app.mongodb.database", DATABASE);
        properties.put("app.mongodb.collections-file", collections().toString());
        return properties;
    }

    private static Path collections() {
        try {
            Path file = Files.createTempDirectory("console-mongo").resolve("collections.yaml");
            Files.writeString(file, """
                    collections:
                      - name: orders
                        fields:
                          owner: string
                          total: int
                          secret: string
                    """);
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpAnswer get(String path, String... extra) {
        String[] headers = new String[extra.length + 2];
        headers[0] = HEADER;
        headers[1] = SECRET;
        System.arraycopy(extra, 0, headers, 2, extra.length);
        return admin.get(path, headers);
    }

    @Test
    void theSchemaListsTheDeclaredCollectionsWithTheirFields() {
        HttpAnswer answer = get("/_admin/v1/schema");

        assertThat(answer.status()).isEqualTo(200);
        JsonNode table = answer.json().path("tables").get(0);
        assertThat(table.path("name").asText()).isEqualTo(ORDERS);
        assertThat(table.path("kind").asText()).isEqualTo("table");
        assertThat(table.path("columns").findValuesAsText("name")).containsExactly("id", "owner", TOTAL, "secret");
        assertThat(table.path("columns").get(0).path("primaryKey").asBoolean()).isTrue();
        assertThat(table.path("document").asBoolean()).isTrue();
        JsonNode total = table.path("columns").get(2);
        assertThat(total.path("type").asText()).isEqualTo("int4");
        assertThat(total.path("ruleInput").asText()).isEqualTo("number");
        assertThat(total.path("ruleOperators").toString()).contains("_gte", "_is_null").doesNotContain("_like");
        assertThat(answer.json().path("database").asText()).isEqualTo("document");
    }

    @Test
    void theDataBrowserReadsAsServiceAndAsARole() {
        HttpAnswer service = admin.graphql(DATA + "/graphql", "{ orders { id owner total secret } }", HEADER, SECRET);
        HttpAnswer reader = admin.graphql(DATA + "/graphql", "{ orders { id owner total } }", HEADER, SECRET, VIEW_AS, READER);

        assertThat(service.body()).contains("alice", "s1", "bob");
        assertThat(reader.body()).contains("alice").doesNotContain("errors");
        HttpAnswer hidden = admin.graphql(DATA + "/graphql", "{ orders { secret } }", HEADER, SECRET, VIEW_AS, READER);
        assertThat(hidden.body()).contains("errors").doesNotContain("s1");
    }

    @Test
    void aRolesRowRuleLimitsTheRowsTheDataBrowserShows() {
        HttpAnswer answer = admin.graphql(DATA + "/graphql", "{ orders { owner } }", HEADER, SECRET, VIEW_AS, "alice");

        assertThat(answer.body()).contains("alice").doesNotContain("bob").doesNotContain("errors");
    }

    @Test
    void theRolesAreTheOnesTheDocumentNames() {
        HttpAnswer answer = get(DATA + "/roles");

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).contains(READER);
    }

    @Test
    void theApiExplorerReadsRestAsServiceAndAsARole() {
        assertThat(get(DATA + "/rest/orders").body()).contains("alice", "s1");
        HttpAnswer reader = get(DATA + "/rest/orders", VIEW_AS, READER);
        assertThat(reader.status()).isEqualTo(200);
        assertThat(reader.body()).contains("alice").doesNotContain("s1");
        assertThat(get(DATA + "/rest").status()).isEqualTo(200);
    }

    @Test
    void thePermissionsDocumentIsServedAndValidated() {
        assertThat(get("/_admin/v1/metadata").status()).isEqualTo(200);
        HttpAnswer validated = admin.post("/_admin/v1/validate", PERMISSIONS, HEADER, SECRET);
        assertThat(validated.status()).isEqualTo(200);
    }

    @Test
    void theDataBrowserChangesADocumentAsServiceAndNeverAsARole() {
        String graphql = DATA + "/graphql";
        HttpAnswer created = admin.graphql(graphql, "mutation { createOrders(input: {owner: \"carol\", total: 5}) { id owner } }", HEADER, SECRET);
        assertThat(created.body()).contains("carol").doesNotContain("errors");
        String id = created.json().path("data").path("createOrders").path("id").asText();

        HttpAnswer updated = admin.graphql(graphql, "mutation { updateOrders(id: \"" + id + "\", input: {total: 6}) { total } }", HEADER, SECRET);
        assertThat(updated.json().path("data").path("updateOrders").path("total").asInt()).isEqualTo(6);
        HttpAnswer refused = admin.graphql(graphql, "mutation { deleteOrders(id: \"" + id + "\") { id } }", HEADER, SECRET, VIEW_AS, READER);
        assertThat(refused.status()).isEqualTo(403);
        assertThat(admin.graphql(graphql, "mutation { deleteOrders(id: \"" + id + "\") { id } }", HEADER, SECRET).body())
                .doesNotContain("errors");
    }

    @Test
    void theApiExplorerWritesAsServiceAndNeverAsARole() {
        HttpAnswer created = admin.postJson(DATA + "/rest/orders", Map.of("owner", "dan", TOTAL, 7), HEADER, SECRET,
                "Prefer", "return=representation");
        assertThat(created.status()).isEqualTo(201);
        assertThat(admin.postJson(DATA + "/rest/orders", Map.of("owner", "eve", TOTAL, 8), HEADER, SECRET, VIEW_AS, READER)
                .status()).isEqualTo(403);
    }

    @Test
    void aDraftOfTheRulesCannotBeTriedYetAndSaysSo() {
        HttpAnswer answer = admin.postJson(DATA + "/graphql", Map.of("query", "{ orders { id } }", "draftRules", PERMISSIONS),
                HEADER, SECRET, VIEW_AS, READER);

        assertThat(answer.status()).isEqualTo(409);
        assertThat(answer.body()).contains("draft_unavailable");
    }
}
