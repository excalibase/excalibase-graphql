package io.github.excalibase.metadata;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.assertj.core.api.SoftAssertions;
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
import java.util.function.Function;

import static io.github.excalibase.support.Expect.jsonPath;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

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

    private HttpAnswer openApi(String token) {
        return http.get("/" + PROJECT + "/api/v1", AUTHORIZATION, BEARER + token, "Accept", "application/openapi+json");
    }

    @Test
    void theOpenApiDescribesOnlyWhatTheCallerMayReach() {
        HttpAnswer reader = openApi(token(CAROL, READER));
        HttpAnswer user = openApi(token(ALICE, "user"));
        HttpAnswer stranger = openApi(token(ALICE, "stranger"));

        assertThat(reader.status()).isEqualTo(200);
        reader.expect(jsonPath("$.paths['/orders'].get", notNullValue()))
                .expect(jsonPath("$.paths['/orders'].post", nullValue()))
                .expect(jsonPath("$.components.schemas.Orders.properties.paid", notNullValue()));
        assertThat(reader.body()).doesNotContain(SECRET);
        user.expect(jsonPath("$.paths['/orders'].patch", notNullValue()))
                .expect(jsonPath("$.paths['/orders'].delete", notNullValue()))
                .expect(jsonPath("$.components.schemas.Orders.properties.paid", nullValue()));
        assertThat(user.body()).doesNotContain(SECRET).doesNotContain("paid");
        assertThat(stranger.status()).isEqualTo(200);
        stranger.expect(jsonPath("$.paths", anEmptyMap()));
        assertThat(stranger.body()).doesNotContain("orders");
    }

    @Test
    void bulkAndFilterWritesOverRestFollowThePermissionsAndTheCaps() {
        String erin = token("erin", "user");
        String[] withRepresentation = headers(erin, PREFER, "return=representation");
        List<Map<String, Object>> three = List.of(Map.of(TOTAL, 1), Map.of(TOTAL, 2), Map.of(TOTAL, 3));

        HttpAnswer created = http.postJson(PATH, three, withRepresentation);
        assertThat(created.status()).isEqualTo(201);
        created.expect(jsonPath("$", hasSize(3))).expect(jsonPath("$[*].owner", containsInAnyOrder("erin", "erin", "erin")));
        assertThat(http.postJson(PATH, List.of(Map.of(TOTAL, 1), Map.of(OWNER, ALICE)), headers(erin)).status()).isEqualTo(400);
        assertThat(http.postJson(PATH, List.of(), headers(erin)).status()).isEqualTo(400);
        assertThat(http.postJson(PATH, three, headers(token(CAROL, READER))).status()).isEqualTo(403);

        assertThat(http.patchJson(PATH, Map.of(TOTAL, 7), headers(erin)).status()).isEqualTo(400);
        assertThat(http.delete(PATH, headers(erin)).status()).isEqualTo(400);
        HttpAnswer patched = http.patchJson(PATH + "?total=gte.2", Map.of(TOTAL, 7), withRepresentation);
        assertThat(patched.status()).isEqualTo(200);
        patched.expect(jsonPath("$", hasSize(2))).expect(jsonPath("$[*].total", containsInAnyOrder(7, 7)));
        assertThat(http.patchJson(PATH + "?total=gte.0", Map.of(TOTAL, 5000), headers(erin)).status()).isEqualTo(403);
        HttpAnswer removed = http.delete(PATH + "?total=gte.7", withRepresentation);
        assertThat(removed.status()).isEqualTo(200);
        removed.expect(jsonPath("$", hasSize(2)));
        assertThat(http.delete(PATH + "?total=gte.0", headers(erin)).status()).isEqualTo(204);
        get(erin, "").expect(jsonPath("$", hasSize(0)));
        get(token(ALICE, "user"), "").expect(jsonPath("$", hasSize(2)));
    }

    private static final String ROLLBACK = "tx=rollback";
    private static final String CAP = "max-affected=1";

    private record Write(String method, String query, Object body) {
    }

    private static final List<Write> WRITES = List.of(
            new Write("POST", "", Map.of(TOTAL, 1)),
            new Write("POST", "", List.of(Map.of(TOTAL, 2), Map.of(TOTAL, 3))),
            new Write("PATCH", "?total=gte.0", Map.of(TOTAL, 9)),
            new Write("PUT", "?total=gte.0", Map.of(TOTAL, 9)),
            new Write("DELETE", "?total=gte.0", null));

    /** One write, with these preferences, each on a Prefer header line of its own. */
    private HttpAnswer send(Write write, String token, String... preferences) throws Exception {
        List<String> all = new ArrayList<>(List.of("Content-Type", "application/json"));
        if (token != null) {
            all.addAll(List.of(AUTHORIZATION, BEARER + token));
        }
        for (String preference : preferences) {
            all.addAll(List.of(PREFER, preference));
        }
        String body = write.body() == null ? null : MAPPER.writeValueAsString(write.body());
        return http.send(write.method(), PATH + write.query(), body, all.toArray(String[]::new));
    }

    private static <T> T orders(Function<MongoCollection<Document>, T> work) {
        try (MongoClient client = MongoClients.create(uri())) {
            return work.apply(client.getDatabase(DATABASE).getCollection("orders"));
        }
    }

    /** Gives the caller exactly two documents and answers them as the database holds them. */
    private static List<Document> freshDocumentsOf(String owner) {
        orders(orders -> {
            orders.deleteMany(Filters.eq(OWNER, owner));
            return orders.insertMany(List.of(new Document(OWNER, owner).append(TOTAL, 1),
                    new Document(OWNER, owner).append(TOTAL, 2)));
        });
        return documentsOf(owner);
    }

    private static List<Document> documentsOf(String owner) {
        return orders(orders -> orders.find(Filters.eq(OWNER, owner)).into(new ArrayList<>()));
    }

    private static void removeDocumentsOf(String owner) {
        orders(orders -> orders.deleteMany(Filters.eq(OWNER, owner)));
    }

    private static List<String[]> waysToAsk(String preference) {
        return List.of(
                new String[] {preference},
                new String[] {"return=representation, " + preference},
                new String[] {preference + ",return=representation"},
                new String[] {"return=representation", preference},
                new String[] {preference, "return=representation"},
                new String[] {"  " + preference + "  "},
                new String[] {"handling=strict, " + preference},
                new String[] {"handling=lenient, " + preference},
                new String[] {"x=" + "y".repeat(4000) + ", " + preference});
    }

    @Test
    void aTrialOrCappedWriteIsRefusedAndNothingIsSaved() throws Exception {
        String token = token("trial", "user");
        SoftAssertions softly = new SoftAssertions();
        for (String preference : List.of(ROLLBACK, CAP, "max-affected=abc")) {
            String name = preference.substring(0, preference.indexOf('='));
            for (Write write : WRITES) {
                for (String[] headers : waysToAsk(preference)) {
                    List<Document> before = freshDocumentsOf("trial");
                    HttpAnswer answer = send(write, token, headers);
                    String asked = write.method() + " " + write.body() + " "
                            + String.join(" | ", headers).replaceAll("y{9,}", "y..");
                    softly.assertThat(answer.status()).as(asked).isEqualTo(400);
                    softly.assertThat(answer.body()).as(asked)
                            .contains("\"code\":\"bad_request\"", name, "not supported on a document database");
                    softly.assertThat(documentsOf("trial")).as(asked + ": nothing changed").isEqualTo(before);
                }
            }
        }
        removeDocumentsOf("trial");
        softly.assertAll();
    }

    @Test
    void aWriteThatAsksForNeitherIsSavedAsBeforeAndAReadIgnoresBoth() throws Exception {
        String token = token("plain", "user");
        // Unknown preferences are ignored.
        for (String preference : List.of("", "tx=commit", "Tx = commit", "handling=strict", "foo=bar")) {
            freshDocumentsOf("plain");
            assertThat(send(WRITES.get(0), token, preference).status()).as(preference).isEqualTo(201);
            assertThat(documentsOf("plain")).as(preference).hasSize(3);
        }
        http.get(PATH, AUTHORIZATION, BEARER + token, PREFER, ROLLBACK + ", " + CAP)
                .expect(jsonPath("$", hasSize(3)));
        removeDocumentsOf("plain");
    }

    @Test
    void aTrialInAnySpellingOnAnyLineSavesNothing() throws Exception {
        String token = token("spelled", "user");
        SoftAssertions softly = new SoftAssertions();
        for (String[] lines : List.of(new String[] {"Tx=rollback"}, new String[] {"tx = rollback"},
                new String[] {"tx=\"rollback\""}, new String[] {"tx=commit", "tx=rollback"},
                new String[] {"return=representation", "count=exact", "TX=rollback"}, new String[] {"Max-Affected = 1"},
                new String[] {"tx=Rollback"}, new String[] {"tx="}, new String[] {"tx=banana"}, new String[] {"tx=\"rollback"},
                new String[] {"return=representation; tx=rollback"})) {
            for (Write write : WRITES) {
                List<Document> before = freshDocumentsOf("spelled");
                HttpAnswer answer = send(write, token, lines);
                String asked = write.method() + " " + String.join(" | ", lines);
                softly.assertThat(answer.status()).as(asked).isEqualTo(400);
                softly.assertThat(documentsOf("spelled")).as(asked + ": nothing changed").isEqualTo(before);
            }
        }
        removeDocumentsOf("spelled");
        softly.assertAll();
    }

    @Test
    void aCallerWhoMayNotWriteGetsTheAnswerTheyGotBefore() throws Exception {
        List<String> callers = new ArrayList<>(List.of(token(CAROL, READER), token(ALICE, "stranger"), "not-a-token"));
        callers.add(null);
        SoftAssertions softly = new SoftAssertions();
        for (String token : callers) {
            for (Write write : WRITES) {
                HttpAnswer plain = send(write, token);
                HttpAnswer trial = send(write, token, ROLLBACK);
                softly.assertThat(send(write, token, "tx=banana").body()).as(write.method()).isEqualTo(plain.body());
                softly.assertThat(trial.status()).as(write.method()).isEqualTo(plain.status()).isIn(401, 403, 404);
                softly.assertThat(trial.body()).as(write.method()).isEqualTo(plain.body());
            }
        }
        softly.assertAll();
    }

    @Test
    void aTrialWriteIsRefusedWithoutTheDatabaseBeingAsked() throws Exception {
        String token = token("outage", "user");
        var docker = MONGO.getDockerClient();
        docker.pauseContainerCmd(MONGO.getContainerId()).exec();
        try {
            SoftAssertions softly = new SoftAssertions();
            for (Write write : WRITES) {
                long start = System.nanoTime();
                softly.assertThat(send(write, token, ROLLBACK).status()).as(write.method()).isEqualTo(400);
                softly.assertThat(Duration.ofNanos(System.nanoTime() - start)).as(write.method())
                        .isLessThan(Duration.ofSeconds(3));
                softly.assertThat(send(write, token, ROLLBACK).status()).as("again").isEqualTo(400);
            }
            softly.assertAll();
        } finally {
            docker.unpauseContainerCmd(MONGO.getContainerId()).exec();
        }
    }

    private HttpAnswer graphql(String token, String query, String... preferences) {
        List<String> all = new ArrayList<>(List.of(AUTHORIZATION, BEARER + token));
        for (String preference : preferences) {
            all.addAll(List.of(PREFER, preference));
        }
        return http.graphql("/" + PROJECT + "/graphql", query, all.toArray(String[]::new));
    }

    @Test
    void aGraphqlMutationThatAsksForATrialIsRefusedAndAQueryIsAnswered() {
        String token = token("gqltrial", "user");
        SoftAssertions softly = new SoftAssertions();
        for (String[] lines : List.of(new String[] {ROLLBACK}, new String[] {"return=representation", ROLLBACK},
                new String[] {CAP}, new String[] {"tx=banana"}, new String[] {"Tx = rollback"})) {
            List<Document> before = freshDocumentsOf("gqltrial");
            String id = before.getFirst().getObjectId("_id").toHexString();
            for (String mutation : List.of("mutation { createOrders(input: { total: 5 }) { id } }",
                    "mutation { deleteOrders(id: \"" + id + "\") { id } }",
                    "mutation { a: createOrders(input: { total: 6 }) { id } b: deleteOrders(id: \"" + id + "\") { id } }")) {
                HttpAnswer answer = graphql(token, mutation, lines);
                String asked = mutation + " " + String.join(" | ", lines);
                softly.assertThat(answer.status()).as(asked + " " + answer.body()).isEqualTo(400);
                softly.assertThat(answer.body()).as(asked).contains("Prefer", "GraphQL mutation", "nothing was run");
                softly.assertThat(documentsOf("gqltrial")).as(asked + ": nothing changed").isEqualTo(before);
            }
            HttpAnswer read = graphql(token, "{ orders { total } }", lines);
            softly.assertThat(read.status()).as(read.body()).isEqualTo(200);
            softly.assertThat(read.body()).as(String.join(" | ", lines)).contains("\"total\":1").doesNotContain("errors");
        }
        HttpAnswer stranger = graphql("not-a-token", "mutation { createOrders(input: { total: 8 }) { id } }");
        HttpAnswer strangerTrial = graphql("not-a-token", "mutation { createOrders(input: { total: 8 }) { id } }", ROLLBACK);
        softly.assertThat(strangerTrial.status()).as("no valid token").isEqualTo(stranger.status()).isEqualTo(401);
        softly.assertThat(strangerTrial.body()).isEqualTo(stranger.body());
        HttpAnswer plain = graphql(token, "mutation { createOrders(input: { total: 7 }) { id } }", "tx=commit");
        softly.assertThat(plain.body()).doesNotContain("errors");
        softly.assertThat(documentsOf("gqltrial")).hasSize(3);
        removeDocumentsOf("gqltrial");
        softly.assertAll();
    }

    @Test
    void aRequestThatCannotBeReadWithATrialIsRefusedBeforeTheDatabaseSeesIt() {
        String token = token("gqlbroken", "user");
        List<Document> before = freshDocumentsOf("gqlbroken");
        SoftAssertions softly = new SoftAssertions();
        for (String broken : List.of("mutation { createOrders(input: { total: 5 }) { id }",
                "mutation { createOrders(input: { total: 5 }) { id } } }", "mutation createOrders(input: { total: 5 })")) {
            for (String preference : List.of(ROLLBACK, CAP)) {
                HttpAnswer answer = graphql(token, broken, preference);
                softly.assertThat(answer.status()).as(broken + " " + preference + " " + answer.body()).isEqualTo(400);
                softly.assertThat(answer.body()).as(broken).contains("Prefer", "cannot be read", "nothing was run");
            }
            HttpAnswer plain = graphql(token, broken);
            softly.assertThat(plain.body()).as(broken + " without a preference: the engine says why")
                    .doesNotContain("Prefer");
        }
        softly.assertThat(documentsOf("gqlbroken")).isEqualTo(before);
        removeDocumentsOf("gqlbroken");
        softly.assertAll();
    }

    @Test
    void aProjectThatIsNotThisDeploymentsIsNotFound() {
        HttpAnswer answer = http.get("/other/api/v1/orders", AUTHORIZATION, BEARER + token(CAROL, READER));

        assertThat(answer.status()).isEqualTo(404);
    }
}
