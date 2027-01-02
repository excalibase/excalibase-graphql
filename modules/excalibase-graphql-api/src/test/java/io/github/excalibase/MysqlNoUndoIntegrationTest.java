package io.github.excalibase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A MySQL table whose storage engine cannot take a write back (MEMORY, MyISAM): a write that would need to be taken
 * back if something after it fails (a trial, a cap judged after the write, rows that must pass a check) is refused
 * before anything is written, naming the table and InnoDB. Every other write goes on as before. The tables are read
 * back through JDBC after each request, never from the answer.
 */
class MysqlNoUndoIntegrationTest extends EngineIntegrationTest {

    private static final String USER = "11111111-1111-1111-1111-111111111111";
    private static final String PROJECT = "proj-no-undo";
    private static final String ROLE = "app_authenticated";
    private static final String NOT_LOCKED = "{\"status\":{\"_neq\":\"locked\"}}";
    private static final List<String> TABLES = List.of("mem_notes", "isam_notes", "inno_notes", "mem_plain",
            "isam_plain", "inno_plain", "shifting");

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withInitScript("init-mysql-no-undo.sql")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig().withMemory(512L * 1024 * 1024));

    private static final ECPrivateKey PRIVATE_KEY;
    private static final HttpServer CONTROL_PLANE;

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keys = generator.generateKeyPair();
            PRIVATE_KEY = (ECPrivateKey) keys.getPrivate();
            CONTROL_PLANE = HttpServer.create(new InetSocketAddress(0), 0);
            String jwks = jwks((ECPublicKey) keys.getPublic());
            CONTROL_PLANE.createContext("/.well-known/jwks.json", exchange -> {
                byte[] bytes = jwks.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            PermissionDocs.serve(CONTROL_PLANE, PROJECT, MysqlNoUndoIntegrationTest::permissions);
            CONTROL_PLANE.start();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() {
        CONTROL_PLANE.stop(0);
    }

    @Override
    public Map<String, String> getProperties() {
        mysql.start();
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("spring.datasource.url", mysql.getJdbcUrl());
        properties.put("spring.datasource.username", mysql.getUsername());
        properties.put("spring.datasource.password", mysql.getPassword());
        properties.put("spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver");
        properties.put("app.database-type", "mysql");
        properties.put("app.project-id", PROJECT);
        properties.put("app.cache.schema-poll-seconds", "0");
        properties.put("app.security.jwt-enabled", "true");
        String base = "http://localhost:" + CONTROL_PLANE.getAddress().getPort();
        properties.put("app.security.auth.jwks-url", base + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", base + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.security.rls.policy-ttl-ms", "0");
        return properties;
    }

    private static String table(String name) {
        return mysql.getDatabaseName() + "." + name;
    }

    /** The *_notes tables check every inserted and updated row; the *_plain tables and shifting check nothing. */
    private static String permissions() {
        String[] checked = {PermissionDocs.selectAll(), PermissionDocs.insert(NOT_LOCKED, "\"*\"", "{}"),
                PermissionDocs.update("{}", NOT_LOCKED, "\"*\"", "{}"), PermissionDocs.delete("{}")};
        return PermissionDocs.document(PROJECT,
                PermissionDocs.entry(table("mem_notes"), ROLE, checked),
                PermissionDocs.entry(table("isam_notes"), ROLE, checked),
                PermissionDocs.entry(table("inno_notes"), ROLE, checked),
                PermissionDocs.entry(table("mem_plain"), ROLE, PermissionDocs.everything()),
                PermissionDocs.entry(table("isam_plain"), ROLE, PermissionDocs.everything()),
                PermissionDocs.entry(table("inno_plain"), ROLE, PermissionDocs.everything()),
                PermissionDocs.entry(table("shifting"), ROLE, PermissionDocs.everything()));
    }

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void emptyTables() {
        TABLES.forEach(name -> database().update("DELETE FROM " + name));
    }

    @Test
    void aTrialOrCapOnATableThatCannotUndoIsRefused() throws Exception {
        for (String name : List.of("mem_plain", "isam_plain")) {
            refused(rest("POST", name, "tx=rollback", "{\"id\":1,\"label\":\"tried\"}"), name);
            assertThat(rows(name, "1 = 1")).as(name).isZero();

            database().update("INSERT INTO " + name + " (id, label) VALUES (1, 'a'), (2, 'a'), (3, 'a')");
            refused(rest("PATCH", name + "?id=gt.0", "tx=rollback", "{\"label\":\"b\"}"), name);
            refused(rest("PATCH", name + "?id=gt.0", "max-affected=1", "{\"label\":\"b\"}"), name);
            refused(rest("PATCH", name + "?id=gt.0", "max-affected=10", "{\"label\":\"b\"}"), name);
            refused(rest("PUT", name + "?id=eq.1", "tx=rollback", "{\"id\":1,\"label\":\"b\"}"), name);
            assertThat(rows(name, "label = 'a'")).as(name).isEqualTo(3);
            refused(rest("DELETE", name + "?id=gt.0", "max-affected=1", null), name);
            refused(rest("DELETE", name + "?id=gt.0", "tx=rollback", null), name);
            assertThat(rows(name, "1 = 1")).as(name).isEqualTo(3);
        }
    }

    @Test
    void aCheckedWriteOnATableThatCannotUndoIsRefused() throws Exception {
        for (String name : List.of("mem_notes", "isam_notes")) {
            String type = name.startsWith("mem") ? "TestMemNotes" : "TestIsamNotes";
            refused(rest("POST", name, "return=minimal", "{\"id\":1,\"title\":\"x\",\"status\":\"locked\"}"), name);
            refused(rest("POST", name, "return=minimal", "{\"id\":2,\"title\":\"x\"}"), name);
            refused(graphql("mutation { create" + type + "(input: { id: 3, title: \"x\", status: \"locked\" }) { id } }"),
                    name);
            refused(graphql("mutation { create" + type + "(input: { id: 4, title: \"x\" }) { id } }"), name);
            assertThat(rows(name, "1 = 1")).as(name).isZero();

            database().update("INSERT INTO " + name + " (id, title) VALUES (10, 'kept')");
            refused(rest("PATCH", name + "?id=eq.10", "return=minimal", "{\"status\":\"locked\"}"), name);
            refused(graphql("mutation { update" + type + "(where: { id: { eq: 10 } }, input: { status: \"locked\" })"
                    + " { id } }"), name);
            assertThat(rows(name, "id = 10 AND status = 'open'")).as(name).isOne();
        }
    }

    @Test
    void aMutationOfTwoWritesIsRefusedWhole() throws Exception {
        String plain = "a: createTestIsamPlain(input: { id: 5, label: \"first\" }) { id }";
        for (String status : List.of("locked", "open")) {
            String checked = "b: createTestInnoNotes(input: { id: 5, title: \"second\", status: \"" + status + "\" }) { id }";
            refused(graphql("mutation { " + plain + " " + checked + " }"), "isam_plain");
            refused(graphql("mutation { " + checked + " " + plain + " }"), "isam_plain");
            assertThat(rows("isam_plain", "1 = 1")).as(status).isZero();
            assertThat(rows("inno_notes", "1 = 1")).as(status).isZero();
        }
    }

    @Test
    void aTableChangedToMemoryLaterIsRefused() throws Exception {
        assertThat(rest("POST", "shifting", "tx=rollback", "{\"id\":1,\"label\":\"tried\"}").status()).isEqualTo(201);
        try {
            database().execute("ALTER TABLE shifting ENGINE = MEMORY");
            refused(rest("POST", "shifting", "tx=rollback", "{\"id\":1,\"label\":\"tried\"}"), "shifting");
            assertThat(rows("shifting", "1 = 1")).isZero();
        } finally {
            database().execute("ALTER TABLE shifting ENGINE = InnoDB");
        }
        assertThat(rest("POST", "shifting", "tx=rollback", "{\"id\":1,\"label\":\"tried\"}").status()).isEqualTo(201);
        assertThat(rows("shifting", "1 = 1")).isZero();
    }

    @Test
    void anHonestWriteOnATableThatCannotUndoGoesOnAsToday() throws Exception {
        assertThat(rest("POST", "mem_plain", "return=minimal", "{\"id\":1,\"label\":\"a\"}").status()).isEqualTo(201);
        assertThat(rest("PATCH", "mem_plain?id=eq.1", "return=minimal", "{\"label\":\"b\"}").status()).isEqualTo(200);
        assertThat(rows("mem_plain", "id = 1 AND label = 'b'")).isOne();
        assertThat(rest("DELETE", "mem_plain?id=eq.1", "return=minimal", null).status()).isEqualTo(200);
        assertThat(rows("mem_plain", "1 = 1")).isZero();
        assertThat(rest("POST", "isam_plain", "max-affected=1", "{\"id\":7,\"label\":\"capped\"}").status())
                .isEqualTo(201);
        assertThat(rows("isam_plain", "id = 7")).isOne();

        HttpAnswer both = graphql("mutation { a: createTestMemPlain(input: { id: 2, label: \"x\" }) { id }"
                + " b: createTestIsamPlain(input: { id: 2, label: \"y\" }) { id } }");
        assertThat(both.status()).isEqualTo(200);
        assertThat(both.body()).doesNotContain("errors");
        assertThat(rows("mem_plain", "id = 2")).isOne();
        assertThat(rows("isam_plain", "id = 2")).isOne();

        // Beside them, InnoDB tables still try, cap and check as before.
        assertThat(rest("POST", "inno_plain", "tx=rollback", "{\"id\":1,\"label\":\"tried\"}").status()).isEqualTo(201);
        assertThat(rows("inno_plain", "1 = 1")).isZero();
        assertThat(rest("POST", "inno_notes", "return=minimal", "{\"id\":1,\"title\":\"ok\"}").status()).isEqualTo(201);
        assertThat(rest("POST", "inno_notes", "return=minimal", "{\"id\":2,\"title\":\"no\",\"status\":\"locked\"}")
                .status()).isEqualTo(403);
        assertThat(rows("inno_notes", "1 = 1")).isOne();
    }

    @Test
    void theSameRefusedTrialTwiceKeepsNothing() throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            refused(rest("POST", "mem_plain", "tx=rollback", "{\"id\":1,\"label\":\"tried\"}"), "mem_plain");
        }
        assertThat(rows("mem_plain", "1 = 1")).isZero();
    }

    /** A 400 that names the table and InnoDB. */
    private static void refused(HttpAnswer answer, String name) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(400);
        assertThat(answer.body()).contains(name).contains("InnoDB");
    }

    private HttpAnswer rest(String method, String path, String prefer, String body) throws Exception {
        return http.send(method, "/" + PROJECT + "/api/v1/" + path, body, "Authorization", "Bearer " + jwt(),
                "Prefer", prefer, "Content-Type", "application/json");
    }

    private HttpAnswer graphql(String operation) throws Exception {
        return http.post("/" + PROJECT + "/graphql", mapper.writeValueAsString(Map.of("query", operation)),
                "Authorization", "Bearer " + jwt(), "Content-Type", "application/json");
    }

    private int rows(String name, String condition) {
        return database().queryForObject("SELECT count(*) FROM " + name + " WHERE " + condition, Integer.class);
    }

    private static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(),
                mysql.getPassword()));
    }

    private static String jwt() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(USER).claim("projectId", PROJECT)
                .audience("excalibase:" + PROJECT).claim("role", ROLE).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(PRIVATE_KEY));
        return signed.serialize();
    }

    private static String jwks(ECPublicKey key) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return "{\"keys\":[{\"kty\":\"EC\",\"crv\":\"P-256\",\"alg\":\"ES256\",\"use\":\"sig\",\"x\":\""
                + encoder.encodeToString(unsigned(key.getW().getAffineX().toByteArray())) + "\",\"y\":\""
                + encoder.encodeToString(unsigned(key.getW().getAffineY().toByteArray())) + "\"}]}";
    }

    /** A P-256 coordinate as exactly 32 bytes. */
    private static byte[] unsigned(byte[] coordinate) {
        byte[] fixed = new byte[32];
        int length = Math.min(coordinate.length, 32);
        System.arraycopy(coordinate, coordinate.length - length, fixed, 32 - length, length);
        return fixed;
    }
}
