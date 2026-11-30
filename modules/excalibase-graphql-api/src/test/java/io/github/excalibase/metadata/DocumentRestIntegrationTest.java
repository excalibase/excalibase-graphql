package io.github.excalibase.metadata;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.github.excalibase.support.Expect.jsonPath;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

/**
 * REST on a standalone engine started with {@code APP_DATABASE_TYPE=mongodb}: the same permission file decides what each
 * role reads, writes and sees of the collection, over HTTP against a real MongoDB.
 */
class DocumentRestIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-mongo-rest";
    private static final String DATABASE = "shoprestdb";
    private static final String ROLE_CLAIM = "https://demo/role";
    private static final String AUTHORIZATION = "Authorization";
    private static final String BEARER = "Bearer ";
    private static final String PREFER = "Prefer";
    private static final String ALICE = "alice";
    private static final String CAROL = "carol";
    private static final String READER = "reader";
    private static final String OWNER = "owner";
    private static final String TOTAL = "total";
    private static final String SECRET = "secret";
    private static final String BY_ID = "?id=eq.";
    private static final String PATH = "/" + PROJECT + "/api/v1/orders";

    private static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse("mongo:7"))
            .withExposedPorts(27017)
            .waitingFor(Wait.forLogMessage(".*[Ww]aiting for connections.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JwksStub IDP = new JwksStub();
    private static final Path DIRECTORY = newDirectory();

    private static Path newDirectory() {
        try {
            return Files.createTempDirectory("mongo-document-it");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path write(String name, String text) {
        try {
            Path file = DIRECTORY.resolve(name);
            Files.writeString(file, text);
            return file;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        IDP.close();
        MONGO.stop();
    }

    private static String permissions() {
        return """
                format: 1
                projectId: %s
                jwt:
                  issuer: "%s"
                  jwksUrl: %s
                  audience: %s
                  claims:
                    role: %s
                tables:
                  - table: %s.orders
                    role: user
                    select:
                      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
                      columns: ["id", "owner", "total"]
                    insert:
                      check: {}
                      columns: ["total"]
                      set: {"owner": "X-Excalibase-User-Id"}
                    update:
                      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
                      check: {"total": {"_lt": 1000}}
                      columns: ["total"]
                    delete:
                      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
                  - table: %s.orders
                    role: reader
                    select:
                      filter: {}
                      columns: ["id", "owner", "total", "paid"]
                """.formatted(PROJECT, IDP.issuer(), IDP.jwksUrl(), JwksStub.AUDIENCE, ROLE_CLAIM, DATABASE, DATABASE);
    }

    @Override
    public Map<String, String> getProperties() {
        MONGO.start();
        try (MongoClient client = MongoClients.create(uri())) {
            var orders = client.getDatabase(DATABASE).getCollection("orders");
            orders.drop();
            orders.insertMany(List.of(
                    new Document(OWNER, ALICE).append(TOTAL, 10).append("paid", true).append(SECRET, "sv-alice-1"),
                    new Document(OWNER, ALICE).append(TOTAL, 20).append("paid", false).append(SECRET, "sv-alice-2"),
                    new Document(OWNER, "bob").append(TOTAL, 30).append("paid", true).append(SECRET, "sv-bob-1")));
        }
        Path collections = write("collections.yaml", """
                collections:
                  - name: orders
                    fields:
                      owner: string
                      total: int
                      paid: boolean
                      secret: string
                """);
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("app.database-type", "mongodb");
        properties.put("app.project-id", PROJECT);
        properties.put("app.mongodb.uri", uri());
        properties.put("app.mongodb.database", DATABASE);
        properties.put("app.mongodb.collections-file", collections.toString());
        properties.put("app.security.jwt-enabled", "true");
        properties.put("metadata.source", "file");
        properties.put("metadata.file.path", write("permissions.yaml", permissions()).toString());
        properties.put("metadata.file.poll-interval-ms", "50");
        return properties;
    }

    private static String uri() {
        return "mongodb://" + MONGO.getHost() + ":" + MONGO.getMappedPort(27017) + "/?directConnection=true";
    }

    private String token(String subject, String role) {
        return IDP.rs256(IDP.claims().subject(subject).audience(JwksStub.AUDIENCE).claim(ROLE_CLAIM, role).build());
    }

    private HttpAnswer get(String token, String query) {
        String path = "/" + PROJECT + "/api/v1/orders" + (query.isEmpty() ? "" : "?" + query);
        return token == null ? http.get(path) : http.get(path, AUTHORIZATION, BEARER + token);
    }

    private static String[] headers(String token, String... more) {
        List<String> all = new ArrayList<>(List.of(AUTHORIZATION, BEARER + token));
        all.addAll(List.of(more));
        return all.toArray(String[]::new);
    }

    private static String id(HttpAnswer created) throws Exception {
        return MAPPER.readTree(created.body()).get(0).get("id").asText();
    }

    @Test
    void aUserReadsOnlyTheirOwnDocumentsAndOnlyTheirRolesFields() {
        HttpAnswer answer = get(token(ALICE, "user"), "");

        assertThat(answer.status()).isEqualTo(200);
        answer.expect(jsonPath("$", hasSize(2))).expect(jsonPath("$[*].owner", containsInAnyOrder(ALICE, ALICE)));
        assertThat(answer.body()).doesNotContain(SECRET).doesNotContain("sv-").doesNotContain("paid").doesNotContain("bob");
        get(token("bob", "user"), "total=gte.30").expect(jsonPath("$", hasSize(1)));
    }

    @Test
    void aFilterNarrowsWithinTheRoleAndNeverReachesPastIt() {
        get(token(ALICE, "user"), "total=gt.10").expect(jsonPath("$", hasSize(1)));
        get(token(ALICE, "user"), "owner=eq.bob").expect(jsonPath("$", hasSize(0)));
        get(token(CAROL, READER), "paid=eq.true&order=total.desc").expect(jsonPath("$[0].owner", is("bob")));
    }

    @Test
    void aHiddenFieldIsUnknownToTheRoleNeverFilteredNeverRevealed() {
        HttpAnswer filtered = get(token(ALICE, "user"), "secret=eq.sv-alice-1");
        HttpAnswer selected = get(token(CAROL, READER), "select=id,secret");

        assertThat(filtered.status()).isEqualTo(400);
        assertThat(selected.status()).isEqualTo(400);
        assertThat(filtered.body() + selected.body()).doesNotContain("sv-");
        assertThat(get(token(CAROL, READER), "").body()).doesNotContain(SECRET);
    }

    @Test
    void aRoleWithNoPermissionAndARequestWithNoTokenDoNotSeeTheCollection() {
        assertThat(get(token(ALICE, "stranger"), "").status()).isEqualTo(404);
        HttpAnswer anonymous = get(null, "");
        assertThat(anonymous.status()).isEqualTo(404);
        assertThat(anonymous.body()).doesNotContain(ALICE);
    }

    @Test
    void anOperatorTheFieldTypeLacksIsA400ThatNamesItNeverAnIgnoredFilter() {
        HttpAnswer flag = get(token(CAROL, READER), "paid=gt.false");
        HttpAnswer pattern = get(token(CAROL, READER), "owner=like.al*");

        assertThat(flag.status()).isEqualTo(400);
        assertThat(flag.body()).contains("gt").contains("paid");
        assertThat(pattern.status()).isEqualTo(400);
        assertThat(pattern.body()).contains("like");
        assertThat(get(token(CAROL, READER), "or=(total.eq.1,total.eq.2)").status()).isEqualTo(400);
    }

    @Test
    void aRoleWritesOnlyWhatItsPermissionAllowsOverRest() throws Exception {
        String dave = token("dave", "user");
        HttpAnswer created = http.postJson(PATH, Map.of(TOTAL, 99), headers(dave, PREFER, "return=representation"));
        assertThat(created.status()).isEqualTo(201);
        created.expect(jsonPath("$[0].owner", is("dave"))).expect(jsonPath("$[0].total", is(99)));
        String id = id(created);

        assertThat(http.postJson(PATH, Map.of(OWNER, ALICE, TOTAL, 1), headers(dave)).status()).isEqualTo(400);
        assertThat(http.postJson(PATH, Map.of(TOTAL, 1), headers(token(CAROL, READER))).status()).isEqualTo(403);
        assertThat(http.patchJson(PATH + BY_ID + id, Map.of(TOTAL, 5000), headers(dave)).status()).isEqualTo(403);
        assertThat(http.patchJson(PATH + BY_ID + id, Map.of(TOTAL, 5), headers(token("bob", "user"))).status()).isEqualTo(404);
        assertThat(http.patchJson(PATH + BY_ID + id, Map.of(TOTAL, 7), headers(dave, PREFER, "return=representation")).status())
                .isEqualTo(200);
        assertThat(http.patchJson(PATH + "?status=eq.x", Map.of(TOTAL, 7), headers(dave)).status()).isEqualTo(400);

        assertThat(http.delete(PATH + BY_ID + id, headers(token("bob", "user"))).status()).isEqualTo(404);
        assertThat(http.delete(PATH + BY_ID + id, headers(dave)).status()).isEqualTo(204);
        get(dave, "").expect(jsonPath("$", hasSize(0)));
    }

    @Test
    void theOpenApiDescriptionIsStillNotServedForDocuments() {
        HttpAnswer answer = http.get("/" + PROJECT + "/api/v1", AUTHORIZATION, BEARER + token(CAROL, READER),
                "Accept", "application/openapi+json");

        assertThat(answer.status()).isEqualTo(501);
        assertThat(answer.body()).contains("surface_not_served").doesNotContain(ALICE);
    }

    @Test
    void aProjectThatIsNotThisDeploymentsIsNotFound() {
        HttpAnswer answer = http.get("/other/api/v1/orders", AUTHORIZATION, BEARER + token(CAROL, READER));

        assertThat(answer.status()).isEqualTo(404);
    }
}
