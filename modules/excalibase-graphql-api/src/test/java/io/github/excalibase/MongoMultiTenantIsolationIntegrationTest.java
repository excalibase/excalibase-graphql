package io.github.excalibase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.model.Filters;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TestPki;
import io.github.excalibase.document.DocumentEngines;
import io.github.excalibase.document.DocumentGateway;
import io.github.excalibase.document.TenantDocumentGateway;
import io.github.excalibase.security.UnknownProjectCache;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import io.github.excalibase.support.StubControlPlane;
import io.micronaut.context.ApplicationContext;
import jakarta.inject.Inject;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One multi-tenant engine serving two MongoDB projects and one Postgres project side by side. MongoDB runs with
 * authentication and TLS; each document project has its own database and a login limited to it, filed in its own vault
 * record. Whatever a caller sends, a project reads and writes only its own database, under its own permissions, and
 * project A's token or path never reaches B's data; the SQL project stays SQL.
 */
class MongoMultiTenantIsolationIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT_A = "proj_mongoa12345";
    private static final String PROJECT_B = "proj_mongob12345";
    private static final String SQL_PROJECT = "proj_sqlside1234";
    private static final String PROJECT_C = "proj_mongoc12345";
    private static final String DB_A = "db_a";
    private static final String DB_B = "db_b";
    private static final String USER_A = "engine_a";
    private static final String USER_B = "engine_b";
    private static final String DB_C = "db_c";
    private static final String USER_C = "engine_c";
    private static final String PASSWORD_C = "pw-c";
    // C's server presents a certificate from C's own CA naming only this host, while the engine dials localhost.
    private static final String OTHER_NAME = "mongo.other.test";
    private static final String ROOT_PASSWORD = "root-secret";
    private static final String LABEL_A = "only-in-a";
    private static final String LABEL_B = "only-in-b";
    private static final String LABEL_SQL = "only-in-sql";
    private static final String LABEL_C = "only-in-c";
    private static final String ORDERS = "orders";
    private static final String QUERY = "{ orders { id owner label } }";
    private static final String ERRORS = "errors";
    private static final String AUTHORIZATION = "Authorization";
    private static final String COLLECTIONS = "[{\"name\":\"orders\",\"fields\":{\"owner\":\"string\",\"label\":\"string\"}}]";
    // Pinned by digest: the server whose TLS and login behaviour these tests rely on never changes under them.
    private static final String MONGO_IMAGE = "mongo:7@sha256:41e8195b2791692695e1dc9bd21cd51d0a3af05fff8ace9304a5c1acf94f1ae1";
    private static final String POSTGRES_IMAGE =
            "postgres:16-alpine@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path PKI_DIR = createPkiDir();
    private static final TestPki PKI = generatePki(PKI_DIR, "DNS:localhost");
    private static final Path OTHER_PKI_DIR = createPkiDir();
    private static final TestPki OTHER_PKI = generatePki(OTHER_PKI_DIR, "DNS:" + OTHER_NAME);

    private static final GenericContainer<?> MONGO = mongo(PKI);
    private static final GenericContainer<?> OTHER_NAME_MONGO = mongo(OTHER_PKI);
    @SuppressWarnings("resource")
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"));

    private static final ECPrivateKey PRIVATE_KEY;
    private static final StubControlPlane CONTROL_PLANE;
    private static final AtomicReference<String> PASSWORD_A = new AtomicReference<>("pw-a-1");
    private static final AtomicInteger STATUS_A = new AtomicInteger(200);
    private static final AtomicInteger STATUS_B = new AtomicInteger(200);

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keys = generator.generateKeyPair();
            PRIVATE_KEY = (ECPrivateKey) keys.getPrivate();
            String jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) keys.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("test-key").build()).toString();
            CONTROL_PLANE = new StubControlPlane().serveJson("/.well-known/jwks.json", jwks);
        } catch (Exception e) {
            throw new IllegalStateException("control plane stub failed to start", e);
        }
    }

    @Inject
    private DynamicDataSourceManager databases;

    @Inject
    private UnknownProjectCache unknownProjects;

    @Inject
    private ApplicationContext context;

    private static Path createPkiDir() {
        try {
            return Files.createTempDirectory("mongo-tenants-pki");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("resource")
    private static GenericContainer<?> mongo(TestPki pki) {
        return new GenericContainer<>(DockerImageName.parse(MONGO_IMAGE))
                .withExposedPorts(27017)
                .withEnv("MONGO_INITDB_ROOT_USERNAME", "root")
                .withEnv("MONGO_INITDB_ROOT_PASSWORD", ROOT_PASSWORD)
                .withCopyToContainer(Transferable.of(pki.serverCertificate + pki.serverKey), "/tls/server.pem")
                .withCopyToContainer(Transferable.of(pki.caCertificate), "/tls/ca.crt")
                .withCommand("--tlsMode", "preferTLS", "--tlsCertificateKeyFile", "/tls/server.pem",
                        "--tlsCAFile", "/tls/ca.crt", "--tlsAllowConnectionsWithoutCertificates")
                .waitingFor(Wait.forLogMessage(".*Waiting for connections.*", 2).withStartupTimeout(Duration.ofMinutes(2)));
    }

    private static TestPki generatePki(Path dir, String subjectAltName) {
        try {
            return TestPki.generate(dir, "unused-client", subjectAltName);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A's role {@code user} reads and inserts; B grants {@code user} nothing, only {@code reader} reads. */
    private static String permissions(String project) {
        return switch (project) {
            case PROJECT_C -> PermissionDocs.document(PROJECT_C, PermissionDocs.entry(DB_C + "." + ORDERS, "user",
                    PermissionDocs.selectAll()));
            case PROJECT_A -> PermissionDocs.document(PROJECT_A, PermissionDocs.entry(DB_A + "." + ORDERS, "user",
                    PermissionDocs.selectAll(), PermissionDocs.insert("{}", "[\"owner\",\"label\"]", "{}")));
            case PROJECT_B -> PermissionDocs.document(PROJECT_B, PermissionDocs.entry(DB_B + "." + ORDERS, "reader",
                    PermissionDocs.selectAll(), PermissionDocs.insert("{}", "[\"owner\",\"label\"]", "{}")));
            default -> PermissionDocs.document(SQL_PROJECT, PermissionDocs.entry("public.notes", "user",
                    PermissionDocs.selectAll()));
        };
    }

    private static String documentRecord(String database, String user, String password) {
        return documentRecord(MONGO, PKI, database, user, password);
    }

    private static String documentRecord(GenericContainer<?> server, TestPki pki, String database, String user,
                                         String password) {
        return json(Map.of("engine", "mongodb", "tls", "required", "host", "localhost",
                "port", String.valueOf(server.getMappedPort(27017)), "database", database, "username", user,
                "password", password, "sslrootcert", pki.caCertificate, "collections", COLLECTIONS));
    }

    private static String sqlRecord() {
        return json(Map.of("host", POSTGRES.getHost(), "port", String.valueOf(POSTGRES.getFirstMappedPort()),
                "database", POSTGRES.getDatabaseName(), "username", POSTGRES.getUsername(),
                "password", POSTGRES.getPassword()));
    }

    private static String json(Map<String, Object> fields) {
        try {
            return MAPPER.writeValueAsString(fields);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MongoClient root() {
        return root(MONGO);
    }

    private static MongoClient root(GenericContainer<?> server) {
        return MongoClients.create("mongodb://root:" + ROOT_PASSWORD + "@" + server.getHost() + ":"
                + server.getMappedPort(27017) + "/?authSource=admin&directConnection=true");
    }

    /** Each database gets a login that may read and write that database and nothing else. */
    private static void seedMongo(GenericContainer<?> server, List<String[]> tenants) {
        try (MongoClient root = root(server)) {
            for (String[] tenant : tenants) {
                var database = root.getDatabase(tenant[0]);
                database.runCommand(new Document("createUser", tenant[1]).append("pwd", tenant[2])
                        .append("roles", List.of(new Document("role", "readWrite").append("db", tenant[0]))));
                database.getCollection(ORDERS).insertOne(new Document("owner", "alice").append("label", tenant[3]));
            }
        }
    }

    private static void seedPostgres() {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE notes (id serial PRIMARY KEY, title text)");
            statement.execute("INSERT INTO notes (title) VALUES ('" + LABEL_SQL + "')");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static StubControlPlane.Answer standing(AtomicInteger status, String body) {
        return status.get() == 200 ? new StubControlPlane.Answer(200, body)
                : new StubControlPlane.Answer(status.get(), "{\"error\":\"not served\"}");
    }

    @Override
    public Map<String, String> getProperties() {
        MONGO.start();
        OTHER_NAME_MONGO.start();
        POSTGRES.start();
        seedMongo(MONGO, List.of(new String[]{DB_A, USER_A, PASSWORD_A.get(), LABEL_A},
                new String[]{DB_B, USER_B, "pw-b", LABEL_B}));
        seedMongo(OTHER_NAME_MONGO, List.<String[]>of(new String[]{DB_C, USER_C, PASSWORD_C, LABEL_C}));
        seedPostgres();
        String vault = "/api/vault/secrets/projects/";
        String credentialsPath = "/credentials/excalibase_app";
        CONTROL_PLANE.serve(vault + PROJECT_A + credentialsPath,
                () -> standing(STATUS_A, documentRecord(DB_A, USER_A, PASSWORD_A.get())));
        CONTROL_PLANE.serve(vault + PROJECT_B + credentialsPath, () -> standing(STATUS_B, documentRecord(DB_B, USER_B, "pw-b")));
        CONTROL_PLANE.serveJson(vault + SQL_PROJECT + credentialsPath, sqlRecord());
        CONTROL_PLANE.serveJson(vault + PROJECT_C + credentialsPath,
                documentRecord(OTHER_NAME_MONGO, OTHER_PKI, DB_C, USER_C, PASSWORD_C));
        for (String project : List.of(PROJECT_A, PROJECT_B, SQL_PROJECT, PROJECT_C)) {
            CONTROL_PLANE.serveJson("/api/provision/" + project + "/permissions/", () -> permissions(project));
            CONTROL_PLANE.serveJson("/api/projects/" + project + "/info", "{\"corsAllowedOrigins\":[]}");
        }
        CONTROL_PLANE.start();
        String api = CONTROL_PLANE.url("/api");
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", "");
        properties.put("management.health.db.enabled", "false");
        properties.put("app.cors.provisioning-url", api);
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.jwks-url", CONTROL_PLANE.url("/.well-known/jwks.json"));
        properties.put("app.security.multi-tenant.provisioning-url", api);
        properties.put("app.security.multi-tenant.provisioning-pat", "test-pat");
        properties.put("app.security.multi-tenant.lookup-rate-per-client", "1000");
        properties.put("app.tenant-db.sslmode", "disable");
        properties.put("app.security.rls.policy-url", api);
        properties.put("app.security.rls.policy-pat", "test-pat");
        return properties;
    }

    @AfterEach
    void restoreStanding() {
        boolean movedA = STATUS_A.getAndSet(200) != 200;
        boolean movedB = STATUS_B.getAndSet(200) != 200;
        boolean moved = movedA || movedB;
        if (moved) {
            List.of(PROJECT_A, PROJECT_B).forEach(project -> {
                databases.evictNow(project);
                unknownProjects.forget(project);
            });
        }
    }

    @AfterAll
    static void stop() throws IOException {
        CONTROL_PLANE.close();
        MONGO.stop();
        OTHER_NAME_MONGO.stop();
        POSTGRES.stop();
        for (Path dir : List.of(PKI_DIR, OTHER_PKI_DIR)) {
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static String token(String project, String role) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("11111111-1111-1111-1111-111111111111")
                    .claim("projectId", project).audience("excalibase:" + project).claim("role", role)
                    .issuer("excalibase").issueTime(Date.from(Instant.now().minusSeconds(60)))
                    .expirationTime(Date.from(Instant.now().plusSeconds(3600))).build();
            SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("test-key").build(), claims);
            signed.sign(new ECDSASigner(PRIVATE_KEY));
            return signed.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpAnswer graphql(String project, String token, String query) {
        return http.graphql("/" + project + "/graphql", query, AUTHORIZATION, "Bearer " + token);
    }

    private HttpAnswer rest(String project, String token) {
        return http.get("/" + project + "/api/v1/" + ORDERS, AUTHORIZATION, "Bearer " + token);
    }

    private static List<String> labels(JsonNode documents) {
        List<String> labels = new ArrayList<>();
        documents.forEach(document -> labels.add(document.path("label").asText()));
        return labels;
    }

    private static List<String> labelsInMongo(String database) {
        try (MongoClient root = root()) {
            List<String> labels = new ArrayList<>();
            root.getDatabase(database).getCollection(ORDERS).find().forEach(document -> labels.add(document.getString("label")));
            return labels;
        }
    }

    @Test
    void theEngineServesDocumentProjectsThroughTheTenantGateway_andNeverTheSingleProjectOne() {
        assertThat(context.getBeansOfType(DocumentEngines.class)).isEmpty();
        assertThat(context.getBeansOfType(DocumentGateway.class)).singleElement().isInstanceOf(TenantDocumentGateway.class);
    }

    @Test
    void eachProject_readsOnlyItsOwnDatabase_onGraphqlAndRestAlike() {
        HttpAnswer graphqlA = graphql(PROJECT_A, token(PROJECT_A, "user"), QUERY);
        HttpAnswer graphqlB = graphql(PROJECT_B, token(PROJECT_B, "reader"), QUERY);
        HttpAnswer restA = rest(PROJECT_A, token(PROJECT_A, "user"));
        HttpAnswer restB = rest(PROJECT_B, token(PROJECT_B, "reader"));

        assertThat(graphqlA.status()).as(graphqlA.body()).isEqualTo(200);
        assertThat(labels(graphqlA.json().at("/data/orders"))).contains(LABEL_A).doesNotContain(LABEL_B);
        assertThat(labels(graphqlB.json().at("/data/orders"))).contains(LABEL_B).doesNotContain(LABEL_A);
        assertThat(restA.status()).as(restA.body()).isEqualTo(200);
        assertThat(labels(restA.json())).as("REST and GraphQL agree")
                .containsExactlyInAnyOrderElementsOf(labels(graphqlA.json().at("/data/orders")));
        assertThat(labels(restB.json())).containsExactlyInAnyOrderElementsOf(labels(graphqlB.json().at("/data/orders")));
    }

    @Test
    void aWrite_landsOnlyInTheProjectsOwnDatabase() {
        HttpAnswer created = graphql(PROJECT_A, token(PROJECT_A, "user"),
                "mutation { createOrders(input: {owner: \"bob\", label: \"written-by-a\"}) { id label } }");
        HttpAnswer posted = http.postJson("/" + PROJECT_B + "/api/v1/" + ORDERS,
                Map.of("owner", "bob", "label", "written-by-b"), AUTHORIZATION, "Bearer " + token(PROJECT_B, "reader"));

        assertThat(created.status()).as(created.body()).isEqualTo(200);
        assertThat(created.body()).doesNotContain(ERRORS);
        assertThat(posted.status()).as(posted.body()).isEqualTo(201);
        assertThat(labelsInMongo(DB_A)).contains("written-by-a").doesNotContain("written-by-b");
        assertThat(labelsInMongo(DB_B)).contains("written-by-b").doesNotContain("written-by-a");
        try (MongoClient root = root()) {
            root.getDatabase(DB_A).getCollection(ORDERS).deleteMany(Filters.eq("label", "written-by-a"));
            root.getDatabase(DB_B).getCollection(ORDERS).deleteMany(Filters.eq("label", "written-by-b"));
        }
    }

    @Test
    void aDocumentDatabase_runsOnlyTheNamedOperation() {
        String document = "mutation M { createOrders(input: {owner: \"bob\", label: \"named\"}) { id } } "
                + "query Q { orders { label } }";

        HttpAnswer read = named(document, "Q");
        for (String refused : new String[] {null, "", "X"}) {
            assertThat(named(document, refused).body()).as("name " + refused).contains(ERRORS).doesNotContain("\"data\"");
        }
        HttpAnswer single = named("mutation M { createOrders(input: {owner: \"bob\", label: \"named\"}) { id } }", "Q");

        assertThat(named("{ orders {", "Q").body()).as("the engine says why").contains("Invalid syntax");

        assertThat(read.body()).contains(LABEL_A).doesNotContain(ERRORS);
        assertThat(single.body()).contains("Unknown operation named 'Q'.");
        assertThat(labelsInMongo(DB_A)).doesNotContain("named");
        assertThat(named(document, "M").body()).doesNotContain(ERRORS);
        assertThat(labelsInMongo(DB_A)).contains("named");
        try (MongoClient root = root()) {
            root.getDatabase(DB_A).getCollection(ORDERS).deleteMany(Filters.eq("label", "named"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // only the other operation uses it, directly and through another fragment
            "query Other { orders { ...F } } query Q { orders { label } } fragment F on Orders { label }",
            "mutation Other { createOrders(input: {owner: \"bob\", label: \"named\"}) { ...F } } "
                    + "query Q { orders { label } } fragment F on Orders { ...G } fragment G on Orders { id }",
            // each its own, one both use, and a cycle only the other uses
            "query Other { orders { ...F } } query Q { orders { ...G } } "
                    + "fragment F on Orders { id } fragment G on Orders { label }",
            "query Other { orders { ...F } } query Q { orders { ...F } } fragment F on Orders { label }",
            "query Other { orders { ...A } } query Q { orders { label } } "
                    + "fragment A on Orders { ...B } fragment B on Orders { ...A }",
            "query Other { orders { id } } query Q { __typename orders { ...G } } fragment G on Orders { label }"})
    void aDocumentDatabase_answersBesideFragmentsOfAnotherOperation(String document) {
        HttpAnswer answer = named(document, "Q");

        assertThat(answer.body()).contains(LABEL_A).doesNotContain(ERRORS);
        assertThat(labelsInMongo(DB_A)).doesNotContain("named");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "query Q { orders { ...A } } fragment A on Orders { ...B } fragment B on Orders { ...A }|spreads itself",
            "query Q { orders { id } } fragment Orphan on Orders { label }|UnusedFragment"})
    @Timeout(10)
    void aDocumentDatabase_refusesACycleItUses_andAFragmentNobodyUses(String named, String refusal) {
        HttpAnswer answer = named("query Other { orders { id } } " + named, "Q");

        assertThat(answer.body()).contains(refusal).doesNotContain(LABEL_A);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    @Timeout(10)
    void aDocumentDatabase_answersBesideAThousandFragmentsOfAnotherOperation(int width) {
        StringBuilder document = new StringBuilder("query Other { orders { ...F0 } } query Q { orders { label } }");
        for (int i = 0; i < 1000; i++) {
            document.append(" fragment F").append(i).append(" on Orders {");
            for (int next = i + 1; next <= Math.min(999, i + width); next++) {
                document.append(" ...F").append(next);
            }
            document.append(i == 999 ? " id }" : " }");
        }

        assertThat(named(document.toString(), "Q").body()).contains(LABEL_A).doesNotContain(ERRORS);
    }

    private HttpAnswer named(String query, String operationName) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("query", query);
        body.put("operationName", operationName);
        return http.postJson("/" + PROJECT_A + "/graphql", body, AUTHORIZATION, "Bearer " + token(PROJECT_A, "user"));
    }

    @Test
    void aTokenOfA_onBsPath_isRefused_andShowsNothingOfB() {
        HttpAnswer graphql = graphql(PROJECT_B, token(PROJECT_A, "user"), QUERY);
        HttpAnswer rest = rest(PROJECT_B, token(PROJECT_A, "user"));

        assertThat(graphql.status()).isEqualTo(404);
        assertThat(rest.status()).isEqualTo(404);
        assertThat(graphql.body() + rest.body()).doesNotContain(LABEL_B).doesNotContain(LABEL_A);
    }

    @Test
    void craftedProjectIds_neverReachAnotherProject_orAnyProject() {
        String bearer = "Bearer " + token(PROJECT_A, "user");
        List<String> crafted = List.of(
                "/" + PROJECT_A + "%2F..%2F" + PROJECT_B + "/api/v1/orders",
                "/" + PROJECT_A + "%2f" + PROJECT_B + "/api/v1/orders",
                "/%2e%2e/" + PROJECT_B + "/api/v1/orders",
                "/" + PROJECT_A + "/..%2F" + PROJECT_B + "/api/v1/orders",
                "/" + PROJECT_A + "%2e%2e/api/v1/orders",
                "/" + PROJECT_A + "%20/api/v1/orders",
                "/" + PROJECT_A + "%00/api/v1/orders",
                "/" + PROJECT_A.toUpperCase() + "/api/v1/orders",
                "/" + PROJECT_B.toUpperCase() + "/api/v1/orders",
                "/Proj_mongoa12345/api/v1/orders");
        for (String target : crafted) {
            HttpAnswer answer = http.raw("GET", target, AUTHORIZATION, bearer);

            assertThat(answer.status()).as(target + " -> " + answer.body()).isIn(400, 401, 403, 404);
            assertThat(answer.body()).as(target).doesNotContain(LABEL_B).doesNotContain(LABEL_A);
        }
    }

    @Test
    void aBadRequestOnADocumentDatabase_showsNothingOfTheEnginesCode() {
        List<Map<String, Object>> requests = List.of(
                Map.of("query", "query A { __typename } query B { __typename }", "operationName", "Nothing"),
                Map.of("query", "{ __schema { nothing } }"),
                Map.of("query", "query($n: String!) { __type(name: $n) { name } }"),
                Map.of("query", "query($n: String!) { __type(name: $n) { name } }", "variables", Map.of("n", Map.of("a", 1))),
                Map.of("query", "query($l: Int) { orders(limit: $l) { id } }", "variables", Map.of("l", List.of("a", "b"))),
                Map.of("query", "{ __schema {"));

        for (Map<String, Object> request : requests) {
            HttpAnswer answer = http.postJson("/" + PROJECT_A + "/graphql", request,
                    AUTHORIZATION, "Bearer " + token(PROJECT_A, "user"));

            assertThat(answer.body()).as("%s", request).contains(ERRORS, "message")
                    .doesNotContain("stackTrace", "className", "java.", ".java", "graphql.", "LinkedHashMap", "ArrayList");
        }
    }

    @Test
    void thePermissionsOfA_doNotGovernB() {
        HttpAnswer answer = graphql(PROJECT_B, token(PROJECT_B, "user"), QUERY);
        HttpAnswer rest = rest(PROJECT_B, token(PROJECT_B, "user"));

        assertThat(answer.body()).as("B grants user nothing, whatever A grants it").contains(ERRORS).doesNotContain(LABEL_B);
        assertThat(rest.status()).isIn(403, 404);
        assertThat(rest.body()).doesNotContain(LABEL_B);
    }

    @Test
    void theSqlProject_staysSql_besideTheDocumentProjects() {
        HttpAnswer rest = http.get("/" + SQL_PROJECT + "/api/v1/notes", AUTHORIZATION, "Bearer " + token(SQL_PROJECT, "user"));
        HttpAnswer graphql = graphql(SQL_PROJECT, token(SQL_PROJECT, "user"), "{ publicNotes { title } }");
        HttpAnswer documentsAskedOfSql = rest(SQL_PROJECT, token(SQL_PROJECT, "user"));

        assertThat(rest.status()).as(rest.body()).isEqualTo(200);
        assertThat(rest.body()).contains(LABEL_SQL);
        assertThat(graphql.body()).contains(LABEL_SQL);
        assertThat(documentsAskedOfSql.status()).as("a SQL project has no orders table").isEqualTo(404);
        assertThat(documentsAskedOfSql.body()).doesNotContain(LABEL_A).doesNotContain(LABEL_B);
    }

    @Test
    void anUnknownProject_isNotFound() {
        HttpAnswer answer = graphql("proj_nobody12345", token("proj_nobody12345", "user"), QUERY);

        assertThat(answer.status()).isEqualTo(404);
    }

    @Test
    void aSuspendedProject_isRefusedAtOnce_andTheOtherIsStillServed() {
        assertThat(graphql(PROJECT_B, token(PROJECT_B, "reader"), QUERY).body()).contains(LABEL_B);
        STATUS_B.set(404);
        databases.evictNow(PROJECT_B);

        HttpAnswer suspended = graphql(PROJECT_B, token(PROJECT_B, "reader"), QUERY);
        HttpAnswer other = graphql(PROJECT_A, token(PROJECT_A, "user"), QUERY);

        assertThat(suspended.status()).isEqualTo(404);
        assertThat(suspended.body()).doesNotContain(LABEL_B);
        assertThat(other.body()).contains(LABEL_A);
    }

    @Test
    void aPausedProject_isA503Paused() {
        STATUS_A.set(423);
        databases.evictNow(PROJECT_A);

        HttpAnswer paused = rest(PROJECT_A, token(PROJECT_A, "user"));

        assertThat(paused.status()).isEqualTo(503);
        assertThat(paused.body()).contains("project_paused").doesNotContain(LABEL_A);
    }

    @Test
    void aRotatedPassword_buildsANewEngineFromTheNewRecord() {
        assertThat(graphql(PROJECT_A, token(PROJECT_A, "user"), QUERY).body()).contains(LABEL_A);
        try (MongoClient root = root()) {
            root.getDatabase(DB_A).runCommand(new Document("updateUser", USER_A).append("pwd", "pw-a-2"));
        }

        PASSWORD_A.set("not-the-password");
        databases.evict(PROJECT_A);
        HttpAnswer wrongRecord = graphql(PROJECT_A, token(PROJECT_A, "user"), QUERY);
        PASSWORD_A.set("pw-a-2");
        databases.evict(PROJECT_A);
        HttpAnswer rotated = graphql(PROJECT_A, token(PROJECT_A, "user"), QUERY);

        assertThat(wrongRecord.status()).as("the engine built from the new record is the one asked: " + wrongRecord.body())
                .isEqualTo(503);
        assertThat(wrongRecord.body()).contains("project_unavailable").doesNotContain("localhost")
                .doesNotContain(USER_A).doesNotContain(String.valueOf(MONGO.getMappedPort(27017)));
        assertThat(rotated.status()).isEqualTo(200);
        assertThat(rotated.body()).contains(LABEL_A).doesNotContain(LABEL_B);
    }

    @Test
    void aServerCertificateThatDoesNotNameTheDialledHost_isRefused_andNothingIsRead() {
        HttpAnswer graphql = graphql(PROJECT_C, token(PROJECT_C, "user"), QUERY);
        HttpAnswer rest = rest(PROJECT_C, token(PROJECT_C, "user"));

        assertThat(graphql.status()).as("the record's CA and login are right, only the name is not: " + graphql.body())
                .isEqualTo(503);
        assertThat(rest.status()).as(rest.body()).isEqualTo(503);
        assertThat(graphql.body() + rest.body()).contains("project_unavailable").doesNotContain(LABEL_C)
                .doesNotContain(OTHER_NAME);
    }

    @Test
    void realtimeAndSqlOnlySurfaces_areRefusedForADocumentProject_namingItsEngine() {
        HttpAnswer rpc = http.postJson("/" + PROJECT_A + "/api/v1/rpc/anything", Map.of(),
                AUTHORIZATION, "Bearer " + token(PROJECT_A, "user"));

        assertThat(rpc.status()).as(rpc.body()).isEqualTo(501);
        assertThat(rpc.body()).contains("surface_not_served").contains("mongodb").doesNotContain("localhost");
    }
}
