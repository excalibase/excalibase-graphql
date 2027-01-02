package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.security.JwtClaims;
import io.github.excalibase.security.Principal;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.HttpAnswer;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A permission that compares one value with a login value of another shape (an object, or a list where one value
 * is meant) matches no row, and neither does its negation, on every way in and for every operation.
 */
abstract class ClaimShapeIntegrationTest extends EngineIntegrationTest {

    private static final String PROJECT = "proj-shape";
    private static final AtomicReference<String> DOCUMENT = new AtomicReference<>();
    private static final AtomicLong VERSION = new AtomicLong();
    private static final ECPrivateKey KEY;
    private static final HttpServer VAULT;
    private static final Object OBJECT = Map.of("a", 1);
    private static final Object LIST = List.of("a", "x");
    private static final Object MIXED = List.of("a", Map.of("k", 1));
    private static final String ALL = "[1, 2, 3, 4, 5]";
    private static final String NONE = "[]";
    private static final String OWN = "{\"owner_id\":{\"_eq\":\"X-Excalibase-User-Id\"}}";

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            KEY = (ECPrivateKey) pair.getPrivate();
            VAULT = HttpServer.create(new InetSocketAddress(0), 0);
            byte[] jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) pair.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("k1").build()).toString().getBytes(StandardCharsets.UTF_8);
            VAULT.createContext("/.well-known/jwks.json", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
                exchange.close();
            });
            PermissionDocs.serve(VAULT, PROJECT, DOCUMENT::get);
            VAULT.start();
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Starts the database and names it in the engine's settings. */
    abstract Map<String, String> database();

    abstract Connection connect() throws SQLException;

    /** The schema the two tables stand in. */
    abstract String schema();

    /** Whether the database has array columns. */
    boolean arrays() {
        return false;
    }

    @Override
    public Map<String, String> getProperties() {
        Map<String, String> properties = database();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE members (id INT PRIMARY KEY, team VARCHAR(40))");
            statement.execute("CREATE TABLE notes (id INT PRIMARY KEY, owner_id VARCHAR(40), status VARCHAR(40), n INT, "
                    + "member_id INT, " + (arrays() ? "tags TEXT[], " : "")
                    + "FOREIGN KEY (member_id) REFERENCES members(id))");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        DOCUMENT.set(PermissionDocs.document(PROJECT, VERSION.incrementAndGet()));
        String base = "http://localhost:" + VAULT.getAddress().getPort();
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.insecure-dev-mode", "false");
        properties.put("app.project-id", PROJECT);
        properties.put("app.security.auth.jwks-url", base + "/.well-known/jwks.json");
        properties.put("app.security.rls.policy-url", base + "/api");
        properties.put("app.security.rls.policy-pat", "test-pat");
        properties.put("app.security.rls.policy-ttl-ms", "0");
        return properties;
    }

    void freshRows() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM notes");
            statement.execute("DELETE FROM members");
            statement.execute("INSERT INTO members VALUES (1,'red'),(2,'blue')");
            statement.execute("INSERT INTO notes (id,owner_id,status,n,member_id) VALUES (1,'u-1','a',1,1),"
                    + "(2,'u-2','b',2,2),(3,'u-2','5',5,NULL),(4,'u-3','true',4,1),(5,NULL,NULL,NULL,NULL)");
            if (arrays()) {
                statement.execute("UPDATE notes SET tags = ARRAY['a','b'] WHERE id = 1");
                statement.execute("UPDATE notes SET tags = ARRAY['c'] WHERE id = 2");
            }
        }
    }

    private static String token(Object claim, String role, String scope) {
        return token("c", claim, role, scope);
    }

    private static String token(String name, Object claim, String role, String scope) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject("u-1").claim("projectId", PROJECT)
                .claim("role", role).claim("scope", scope).audience("excalibase:" + PROJECT).issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")));
        if (claim != null) {
            claims.claim(name, claim);
        }
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims.build());
        try {
            signed.sign(new ECDSASigner(KEY));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return "Bearer " + signed.serialize();
    }

    private static String bearer(Object claim) {
        return token(claim, "user", "authenticated");
    }

    private void permitRead(String filter) {
        DOCUMENT.set(PermissionDocs.document(PROJECT, VERSION.incrementAndGet(),
                PermissionDocs.entry(schema() + ".notes", "user", PermissionDocs.select(filter, "\"*\"")),
                PermissionDocs.entry(schema() + ".members", "user", PermissionDocs.selectAll())));
    }

    /** Reading is open; the rule guards insert, update and delete. */
    private void permitWrites(String filter) {
        DOCUMENT.set(PermissionDocs.document(PROJECT, VERSION.incrementAndGet(),
                PermissionDocs.entry(schema() + ".notes", "user", PermissionDocs.selectAll(),
                        PermissionDocs.insert(filter, "\"*\"", "{}"),
                        PermissionDocs.update(filter, "{}", "\"*\"", "{}"), PermissionDocs.delete(filter))));
    }

    /** The ids an answer lists, or its status and error code. */
    private static String ids(HttpAnswer answer) {
        if (answer.status() != 200) {
            return answer.status() + " " + answer.json().path("code").asText();
        }
        TreeSet<String> ids = new TreeSet<>();
        answer.json().get("data").forEach(row -> ids.add(row.get("id").asText()));
        return ids.toString();
    }

    private String read(String filter, Object claim) {
        return readAs(filter, bearer(claim));
    }

    private String readAs(String filter, String bearer) {
        permitRead(filter);
        return ids(http.get("/" + PROJECT + "/api/v1/notes", "Authorization", bearer, "Accept-Profile", schema()));
    }

    /** As a service-key holder acting as the role, who hands the value over in a header. */
    private String readWithHeader(String filter, String value) {
        return readWithHeader(filter, "X-Excalibase-C", value);
    }

    private String readWithHeader(String filter, String name, String value) {
        permitRead(filter);
        return ids(http.get("/" + PROJECT + "/api/v1/notes", "Authorization", token(null, "service", "service"),
                "Accept-Profile", schema(), "X-Excalibase-Role", "user", name, value));
    }

    private String graphqlRead(String filter, Object claim) {
        return graphqlReadAs(filter, bearer(claim));
    }

    private String graphqlReadAs(String filter, String auth) {
        permitRead(filter);
        String field = null;
        for (JsonNode query : graphql("{ __schema { queryType { fields { name } } } }", auth)
                .at("/data/__schema/queryType/fields")) {
            if (query.get("name").asText().toLowerCase().endsWith("notes")) {
                field = query.get("name").asText();
            }
        }
        JsonNode answer = graphql("{ " + field + "(orderBy: {id: ASC}) { id } }", auth);
        assertThat(answer.get("errors")).as(answer.toString()).isNull();
        TreeSet<String> ids = new TreeSet<>();
        answer.get("data").get(field).forEach(row -> ids.add(row.get("id").asText()));
        return ids.toString();
    }

    private JsonNode graphql(String query, String auth) {
        return http.postJson("/" + PROJECT + "/graphql", Map.of("query", query), "Authorization", auth).json();
    }

    private static String compare(String column, String operator) {
        return "{\"" + column + "\":{\"" + operator + "\":\"X-Excalibase-C\"}}";
    }

    private static String not(String filter) {
        return "{\"_not\":" + filter + "}";
    }

    private static String claim(String operator, String operand) {
        return "{\"X-Excalibase-C\":{\"" + operator + "\":" + operand + "}}";
    }

    private String existsMember(String filter) {
        return "{\"_exists\":{\"_table\":\"" + schema() + ".members\",\"_where\":" + filter + "}}";
    }

    /** Every way to write a rule on one value, each also negated. */
    private List<String> oneValueRules() {
        List<String> rules = new ArrayList<>();
        for (String column : List.of("status", "n")) {
            for (String operator : List.of("_eq", "_neq", "_gt")) {
                rules.add(compare(column, operator));
                rules.add(not(compare(column, operator)));
                rules.add(not(not(compare(column, operator))));
            }
        }
        rules.add(compare("status", "_nlike"));
        rules.add(not(compare("status", "_nlike")));
        rules.add(not(existsMember(compare("team", "_eq"))));
        rules.add(existsMember(not(compare("team", "_eq"))));
        return rules;
    }

    private static List<String> fixedValueRules() {
        return List.of(claim("_neq", "\"banned\""), claim("_nin", "[\"banned\"]"), claim("_eq", "\"banned\""),
                not(claim("_eq", "\"banned\"")), not(claim("_in", "[\"banned\"]")));
    }

    @Test
    void theNegatedRuleIsClosedToo() throws SQLException {
        freshRows();
        for (Object value : List.of(OBJECT, Map.of(), LIST, List.of(OBJECT), List.of(List.of("a")), MIXED)) {
            for (String rule : oneValueRules()) {
                assertThat(read(rule, value)).as("%s with %s", rule, value).isEqualTo(NONE);
            }
        }
        for (Object value : List.of(OBJECT, Map.of(), List.of(OBJECT), MIXED)) {
            for (String rule : fixedValueRules()) {
                assertThat(read(rule, value)).as("%s with %s", rule, value).isEqualTo(NONE);
            }
        }
        for (String rule : List.of(compare("status", "_in"), compare("status", "_nin"), not(compare("status", "_in")),
                not(compare("status", "_nin")))) {
            assertThat(read(rule, OBJECT)).as(rule).isEqualTo(NONE);
        }
        assertThat(read(compare("status", "_nin"), MIXED)).isEqualTo(NONE);
        assertThat(read(not(compare("status", "_in")), MIXED)).isEqualTo(NONE);
        assertThat(graphqlRead(compare("status", "_neq"), OBJECT)).isEqualTo(NONE);
        assertThat(graphqlRead(compare("status", "_neq"), LIST)).isEqualTo(NONE);
        assertThat(readWithHeader(compare("status", "_neq"), "{\"a\",\"x\"}")).isEqualTo(NONE);
        if (arrays()) {
            assertThat(read(compare("tags", "_neq"), OBJECT)).isEqualTo(NONE);
            assertThat(read(compare("tags", "_neq"), MIXED)).isEqualTo(NONE);
        }
    }

    @Test
    void aMixedFixedListIsClosedToo() throws SQLException {
        freshRows();
        Object banned = List.of("banned");
        String two = "[\"banned\",\"{}\"]";
        for (String rule : List.of(claim("_nin", two), not(claim("_in", two)), claim("_neq", "\"{\\\"a\\\":1}\""),
                claim("_neq", "\"{banned\""))) {
            assertThat(read(rule, banned)).as(rule).isEqualTo(NONE);
        }
        assertThat(read(claim("_nin", two), OBJECT)).isEqualTo(NONE);

        assertThat(read(claim("_nin", two), "ok")).isEqualTo(ALL);
        assertThat(read(claim("_nin", two), "banned")).isEqualTo(NONE);
        assertThat(read(claim("_in", "[\"{\\\"a\\\"}\",\"b\"]"), List.of("a"))).isEqualTo(ALL);
        assertThat(read(claim("_in", "[\"{\\\"a\\\"}\",\"b\"]"), "b")).isEqualTo(ALL);
        assertThat(read(claim("_neq", "\"{}\""), List.of("a"))).isEqualTo(ALL);
    }

    /** What is left of the table: each id, with a star where a write changed the row. */
    private String left() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT id, status FROM notes ORDER BY id")) {
            List<String> left = new ArrayList<>();
            while (rows.next()) {
                left.add(rows.getInt(1) + ("touched".equals(rows.getString(2)) ? "*" : ""));
            }
            return left.toString();
        }
    }

    private record Written(String updated, String deleted, int inserted) {
    }

    private Written write(String rule, Object value) throws SQLException {
        return writeAs(rule, bearer(value));
    }

    private Written writeAs(String rule, String auth) throws SQLException {
        permitWrites(rule);
        String notes = "/" + PROJECT + "/api/v1/notes";
        freshRows();
        http.send("PATCH", notes + "?id=gt.0", "{\"status\":\"touched\"}", "Authorization", auth,
                "Content-Profile", schema(), "Content-Type", "application/json");
        String updated = left();
        freshRows();
        http.send("DELETE", notes + "?id=gt.0", null, "Authorization", auth, "Content-Profile", schema());
        String deleted = left();
        freshRows();
        HttpAnswer inserted = http.send("POST", notes, "{\"id\":9,\"status\":\"z\"}", "Authorization", auth,
                "Content-Profile", schema(), "Content-Type", "application/json");
        return new Written(updated, deleted, inserted.status());
    }

    @Test
    void writesAreClosed() throws SQLException {
        Written nothing = new Written(ALL, ALL, 403);
        for (Object value : List.of(OBJECT, LIST, MIXED)) {
            for (String rule : List.of(compare("status", "_neq"), compare("status", "_eq"),
                    not(compare("status", "_eq")))) {
                assertThat(write(rule, value)).as("%s with %s", rule, value).isEqualTo(nothing);
            }
        }
        assertThat(write(compare("status", "_nin"), OBJECT)).isEqualTo(nothing);
        assertThat(write(compare("status", "_nin"), MIXED)).isEqualTo(nothing);

        Written others = new Written("[1, 2*, 3*, 4*, 5]", "[1, 5]", 201);
        assertThat(write(compare("status", "_neq"), "a")).isEqualTo(others);
        assertThat(write(compare("status", "_nin"), LIST)).isEqualTo(others);
    }

    /** A rule on the caller's email asks for the same characters; whether capitals count is the column's to say. */
    @Test
    void anotherSpellingIsAnotherAddress() throws SQLException {
        freshRows();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String address : List.of("\u00e1", "a\u200b", "a\ufeff", "\uff41")) {
                assertSameRows(NONE, "[1, 2, 3, 4]", address);
            }
            statement.execute("UPDATE notes SET status = 'mike' WHERE id = 1");
            for (String address : List.of("mi\u212ae", "m\u0130ke", "mike.", "mik", "m[i]ke", "....", "mi\\ke")) {
                assertSameRows(NONE, "[1, 2, 3, 4]", address);
            }
            assertSameRows("[1]", "[2, 3, 4]", "mike");
        }
        freshRows();
        assertSameRows("[1]", "[2, 3, 4]", "a");
    }

    private void assertSameRows(String same, String others, String address) {
        String bearer = token("email", address, "user", "authenticated");
        for (String operator : List.of("_eq", "_in")) {
            String rule = "{\"status\":{\"" + operator + "\":\"X-Excalibase-Email\"}}";
            assertThat(readAs(rule, bearer)).as("%s %s", operator, address).isEqualTo(same);
            assertThat(graphqlReadAs(rule, bearer)).as("graphql %s %s", operator, address).isEqualTo(same);
            assertThat(readAs(not(rule), bearer)).as("not %s %s", operator, address).isEqualTo(others);
        }
        for (String operator : List.of("_neq", "_nin")) {
            String rule = "{\"status\":{\"" + operator + "\":\"X-Excalibase-Email\"}}";
            assertThat(readAs(rule, bearer)).as("%s %s", operator, address).isEqualTo(others);
        }
    }

    /** What is the caller's and what is not are together every row, and no row twice; a row without a value is in neither. */
    @Test
    void mineAndNotMineAreEveryRowOnce() throws SQLException {
        freshRows();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE notes SET status = '\u00f6' WHERE id = 1");
            statement.execute("UPDATE notes SET status = '\u00d6' WHERE id = 2");
            statement.execute("UPDATE notes SET status = 'o' WHERE id = 3");
            statement.execute("UPDATE notes SET status = 'b' WHERE id = 4");
        }
        assertSameRows("[1]", "[2, 3, 4]", "\u00f6");
        assertSameRows("[2]", "[1, 3, 4]", "\u00d6");
        assertSameRows("[3]", "[1, 2, 4]", "o");
        assertSameRows(NONE, "[1, 2, 3, 4]", "\u014d");
    }

    void assertCallerA(String found) {
        permitRead("{\"status\":{\"_eq\":\"X-Excalibase-Email\"}}");
        assertThat(ids(http.get("/" + PROJECT + "/api/v1/notes?select=id", "Authorization", token("email", "a", "user", "authenticated"),
                "Accept-Profile", schema()))).isEqualTo(found);
    }

    void assertCapitals(String found) throws SQLException {
        freshRows();
        assertThat(readAs("{\"status\":{\"_eq\":\"X-Excalibase-Email\"}}", token("email", "A", "user", "authenticated"))).isEqualTo(found);
    }

    @Test
    void anotherSpellingWritesNothing() throws SQLException {
        for (String address : List.of("\u00e1", "a\u200b", "\uff41")) {
            for (String operator : List.of("_eq", "_in")) {
                assertThat(writeAs("{\"status\":{\"" + operator + "\":\"X-Excalibase-Email\"}}",
                        token("email", address, "user", "authenticated"))).as("%s %s", operator, address)
                        .isEqualTo(new Written(ALL, ALL, 403));
            }
        }
    }

    /** An address is one value. */
    @Test
    void anAddressIsOneValueHoweverItIsWritten() throws SQLException {
        freshRows();
        String in = "{\"status\":{\"_in\":\"X-Excalibase-Email\"}}";
        String nin = "{\"status\":{\"_nin\":\"X-Excalibase-Email\"}}";
        for (String address : List.of("{a}", "{\"a\"}", "{b,a}", "{}", "{a", "{{a}}")) {
            String bearer = token("email", address, "user", "authenticated");
            assertThat(readAs(in, bearer)).as("rest, %s", address).isEqualTo(NONE);
            assertThat(graphqlReadAs(in, bearer)).as("graphql, %s", address).isEqualTo(NONE);
            assertThat(writeAs(in, bearer)).as("write, %s", address).isEqualTo(new Written(ALL, ALL, 403));
            assertThat(readAs(nin, bearer)).as("not in, %s", address).isEqualTo("[1, 2, 3, 4]");
        }
        assertThat(readWithHeader(in, "X-Excalibase-Email", "{a}")).isEqualTo(NONE);
        if (arrays()) {
            String tags = "{\"tags\":{\"_eq\":\"X-Excalibase-Email\"}}";
            for (String address : List.of("{a,b}", "a@b.test")) {
                assertThat(readAs(tags, token("email", address, "user", "authenticated"))).as("array column, %s", address)
                        .startsWith("400");
            }
        }
    }

    @Test
    void aRealAddressAndAnyOtherListAreReadAsBefore() throws SQLException {
        freshRows();
        String in = "{\"status\":{\"_in\":\"X-Excalibase-Email\"}}";
        String bearer = token("email", "a", "user", "authenticated");
        assertThat(readAs(in, bearer)).isEqualTo("[1]");
        assertThat(graphqlReadAs(in, bearer)).isEqualTo("[1]");
        assertThat(readWithHeader(in, "X-Excalibase-Email", "a")).isEqualTo("[1]");
        assertThat(readWithHeader(in, "X-Excalibase-Email", "{\"a\",\"x\"}")).isEqualTo("[1]");
        assertThat(read(compare("status", "_in"), "{a,b}")).isEqualTo("[1, 2]");
    }

    @Test
    void emptyListKeepsItsMeaning() throws SQLException {
        freshRows();
        assertThat(read(compare("status", "_in"), List.of())).isEqualTo(NONE);
        assertThat(read(compare("status", "_nin"), List.of())).isEqualTo(ALL);
        assertThat(read(compare("n", "_nin"), List.of())).isEqualTo(ALL);
        assertThat(read(compare("status", "_eq"), List.of())).isEqualTo(NONE);
        assertThat(read(compare("status", "_neq"), List.of())).isEqualTo(NONE);
    }

    @Test
    void ownRowsStayBesideAWrongClaim() throws SQLException {
        freshRows();
        for (Object value : List.of(OBJECT, LIST, MIXED, List.of())) {
            for (String column : List.of("status", "n")) {
                String rule = "{\"_or\":[" + OWN + "," + compare(column, "_eq") + "]}";
                assertThat(read(rule, value)).as("%s with %s", rule, value).isEqualTo("[1]");
            }
        }
    }

    @Test
    void rightValuesAnswerAsBefore() throws SQLException {
        freshRows();
        String others = "[2, 3, 4]";
        assertThat(read(compare("status", "_eq"), "a")).isEqualTo("[1]");
        assertThat(read(compare("status", "_neq"), "a")).isEqualTo(others);
        assertThat(read(not(compare("status", "_eq")), "a")).isEqualTo(others);
        assertThat(read(compare("status", "_in"), "a")).isEqualTo("[1]");
        assertThat(read(compare("status", "_in"), LIST)).isEqualTo("[1]");
        assertThat(read(compare("status", "_nin"), LIST)).isEqualTo(others);
        assertThat(read(compare("status", "_in"), MIXED)).isEqualTo("[1]");
        assertThat(read(claim("_neq", "\"banned\""), "a")).isEqualTo(ALL);
        assertThat(read(compare("n", "_eq"), 5)).isEqualTo("[3]");
        assertThat(read(compare("status", "_eq"), true)).isEqualTo("[4]");
        assertThat(graphqlRead(compare("status", "_neq"), "a")).isEqualTo(others);
        assertThat(readWithHeader(compare("status", "_in"), "{\"a\",\"x\"}")).isEqualTo("[1]");
        assertThat(readWithHeader(compare("status", "_eq"), "a")).isEqualTo("[1]");
        assertThat(readWithHeader(compare("status", "_eq"), "{550e8400-e29b}")).isEqualTo(NONE);
        if (arrays()) {
            assertThat(read(compare("tags", "_neq"), LIST)).isEqualTo("[1, 2]");
        }
    }

    @Inject
    private AccessPlans accessPlans;

    /** What a subscriber whose login carries {@code claim} is sent of one new row, or nothing. */
    private boolean sent(String filter, Object claim) {
        return sent(filter, "c", claim);
    }

    private boolean sent(String filter, String name, Object claim) {
        permitRead(filter);
        JwtClaims claims = new JwtClaims("u-1", PROJECT, null, null, "", "user", null, "authenticated", 0L,
                Map.of(name, claim), null);
        AccessPlans.RealtimeAccess access = accessPlans.realtime(null, PROJECT,
                new Principal("user", false, claims, Map.of()), schema() + ".notes").orElseThrow();
        return access.filter().render("INSERT", Map.of("id", 2, "owner_id", "u-2", "status", "b", "n", 2),
                access.probes()).isPresent();
    }

    /** For a database that sends its changes to subscriptions. */
    void assertALiveChangeReadsAnAddressAsOneValue() {
        String in = "{\"status\":{\"_in\":\"X-Excalibase-Email\"}}";
        assertThat(sent(in, "email", "{b}")).isFalse();
        assertThat(sent(in, "email", "b")).isTrue();
        assertThat(sent(compare("status", "_in"), "{b}")).isTrue();
    }

    /** For a database that sends its changes to subscriptions. */
    void assertALiveChangeAsksForTheSameCharacters() {
        for (String operator : List.of("_eq", "_in")) {
            String rule = "{\"status\":{\"" + operator + "\":\"X-Excalibase-Email\"}}";
            assertThat(sent(rule, "email", "b")).as(operator).isTrue();
            for (String address : List.of("b\u200b", "\uff42", "b.")) {
                assertThat(sent(rule, "email", address)).as("%s %s", operator, address).isFalse();
                assertThat(sent(not(rule), "email", address)).as("not %s %s", operator, address).isTrue();
            }
        }
    }

    /** For a database that sends its changes to subscriptions. */
    void assertLiveChangesAreClosed() {
        List<String> rules = List.of(compare("status", "_neq"), not(compare("status", "_eq")), claim("_neq", "\"banned\""));
        for (String rule : rules) {
            for (Object value : List.of(OBJECT, LIST, MIXED, List.of())) {
                assertThat(sent(rule, value)).as("%s with %s", rule, value).isFalse();
            }
            assertThat(sent(rule, "a")).as("%s with one value", rule).isTrue();
        }
        assertThat(sent(compare("status", "_nin"), OBJECT)).isFalse();
        assertThat(sent(compare("status", "_nin"), LIST)).isTrue();
    }
}
