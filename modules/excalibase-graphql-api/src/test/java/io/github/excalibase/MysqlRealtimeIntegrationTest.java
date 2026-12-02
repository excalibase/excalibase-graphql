package io.github.excalibase;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.cdc.CDCEvent;
import io.github.excalibase.cdc.SubscriptionService;
import io.github.excalibase.support.ChangeSubscriber;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.EngineProperties;
import io.github.excalibase.support.StubControlPlane;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Realtime on MySQL is the same contract as on Postgres: a change reaches every subscriber whose select permission
 * lets them see the row, with only the columns they may read, and no one else. Real websocket clients, a real MySQL
 * (a deleted row is really gone when its change arrives) and change events shaped as the watcher publishes them from
 * the binlog: a ROW-format image of the whole row.
 */
class MysqlRealtimeIntegrationTest extends EngineIntegrationTest {

    private static final String ALICE = "11111111-1111-1111-1111-111111111111";
    private static final String BOB = "22222222-2222-2222-2222-222222222222";
    private static final String PROJECT = "proj-mysql-rt";
    private static final String ROLE = "app_authenticated";
    private static final String NOTES_CHANGES = "testNotesChanges";

    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withInitScript("init-mysql-realtime.sql").withCommand("--gtid-mode=ON", "--enforce-gtid-consistency=ON");

    private static final ECPrivateKey PRIVATE_KEY;
    private static final StubControlPlane CONTROL_PLANE;

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keys = generator.generateKeyPair();
            PRIVATE_KEY = (ECPrivateKey) keys.getPrivate();
            String jwks = new JWKSet(new ECKey.Builder(Curve.P_256, (ECPublicKey) keys.getPublic())
                    .keyUse(KeyUse.SIGNATURE).keyID("test-key").build()).toString();
            CONTROL_PLANE = new StubControlPlane()
                    .serveJson("/.well-known/jwks.json", jwks)
                    .serveJson("/api/provision/" + PROJECT + "/permissions/", MysqlRealtimeIntegrationTest::permissions)
                    .start();
        } catch (Exception e) {
            throw new IllegalStateException("control plane stub failed to start", e);
        }
    }

    /** The MySQL loader names a table {@code <database>.<table>}: the database is its schema. */
    private static String table(String name) {
        return mysql.getDatabaseName() + "." + name;
    }

    private static String permissions() {
        String membersOnly = "{\"_exists\":{\"_table\":\"" + table("members") + "\",\"_where\":"
                + "{\"member_user\":{\"_eq\":\"X-Excalibase-User-Id\"}}}}";
        return PermissionDocs.document(PROJECT,
                PermissionDocs.entry(table("notes"), ROLE,
                        PermissionDocs.select(PermissionDocs.OWNED, "[\"id\",\"owner_id\"]")),
                PermissionDocs.entry(table("ledger"), ROLE,
                        PermissionDocs.select("{\"amount\":{\"_gt\":100}}", "[\"id\",\"amount\"]")),
                PermissionDocs.entry(table("gated"), ROLE, PermissionDocs.select(membersOnly, "\"*\"")));
    }

    @AfterAll
    static void stopControlPlane() {
        CONTROL_PLANE.close();
    }

    @Override
    public Map<String, String> getProperties() {
        mysql.start();
        Map<String, String> properties = new HashMap<>(EngineProperties.mysql(mysql, PROJECT));
        properties.put("app.nats.enabled", "true");
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.insecure-dev-mode", "false");
        properties.put("app.security.auth.jwks-url", CONTROL_PLANE.url("/.well-known/jwks.json"));
        properties.put("app.security.rls.policy-url", CONTROL_PLANE.url("/api"));
        properties.put("app.security.rls.policy-pat", "test-pat");
        return properties;
    }

    @Inject
    private SubscriptionService subscriptionService;

    private final List<ChangeSubscriber> subscribers = new ArrayList<>();

    @AfterEach
    void closeSubscribers() {
        subscribers.forEach(ChangeSubscriber::close);
    }

    private ChangeSubscriber subscribe(String userId, String field) throws Exception {
        ChangeSubscriber subscriber = ChangeSubscriber.open(server.getPort(), PROJECT, jwt(userId), field);
        subscribers.add(subscriber);
        return subscriber;
    }

    private static void update(String sql, Object... parameters) throws SQLException {
        try (Connection connection = mysql.createConnection("");
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        }
    }

    private void publish(String type, String tableName, String data) {
        subscriptionService.publish(PROJECT, new CDCEvent(type, mysql.getDatabaseName(), tableName, data,
                System.currentTimeMillis()));
    }

    @Test
    void anInsert_reachesOnlyTheOwner_withOnlyTheirColumns() throws Exception {
        ChangeSubscriber alice = subscribe(ALICE, NOTES_CHANGES);
        ChangeSubscriber bob = subscribe(BOB, NOTES_CHANGES);
        update("INSERT INTO notes VALUES (101, ?, 'alice secret'), (102, ?, 'bob secret')", ALICE, BOB);

        publish("INSERT", "notes", row(101, ALICE, "alice secret"));
        publish("INSERT", "notes", row(102, BOB, "bob secret"));

        JsonNode aliceChange = alice.nextChange();
        assertThat(aliceChange.get("operation").asText()).isEqualTo("INSERT");
        assertThat(aliceChange.get("data").fieldNames()).toIterable().containsExactlyInAnyOrder("id", "owner_id");
        assertThat(aliceChange.get("data").get("owner_id").asText()).isEqualTo(ALICE);
        assertThat(bob.nextChange().get("data").get("id").asInt()).as("only Bob's own row reached Bob").isEqualTo(102);
        update("INSERT INTO notes VALUES (103, ?, 'second')", ALICE);
        publish("INSERT", "notes", row(103, ALICE, "second"));
        assertThat(alice.nextChange().get("data").get("id").asInt()).as("Bob's row never reached Alice").isEqualTo(103);
    }

    @Test
    void aDelete_isJudgedByTheImage_andAKeyOnlyImageReachesNoOne() throws Exception {
        ChangeSubscriber alice = subscribe(ALICE, NOTES_CHANGES);

        publish("DELETE", "notes", "{\"id\": 201}");
        publish("DELETE", "notes", row(202, BOB, "bob"));
        publish("DELETE", "notes", row(203, ALICE, "alice"));

        JsonNode change = alice.nextChange();
        assertThat(change.get("operation").asText()).isEqualTo("DELETE");
        assertThat(change.get("data").get("id").asInt()).isEqualTo(203);
    }

    @Test
    void anOwnershipTransfer_showsEachSubscriberOnlyTheImageTheyCouldSee() throws Exception {
        ChangeSubscriber alice = subscribe(ALICE, NOTES_CHANGES);
        ChangeSubscriber bob = subscribe(BOB, NOTES_CHANGES);
        update("INSERT INTO notes VALUES (301, ?, 't')", BOB);

        publish("UPDATE", "notes", "{\"old\": " + row(301, ALICE, "t") + ", \"new\": " + row(301, BOB, "t") + "}");

        assertThat(alice.nextChange().get("data").fieldNames()).toIterable().containsExactly("old");
        assertThat(bob.nextChange().get("data").fieldNames()).toIterable().containsExactly("new");
    }

    @Test
    void aDecimalFilter_judgesTheExactValue_andTheAmountReadsAsAQueryReadsIt() throws Exception {
        ChangeSubscriber alice = subscribe(ALICE, "testLedgerChanges");

        publish("DELETE", "ledger", "{\"id\": 401, \"amount\": 100.00, \"created_at\": \"2026-10-01 00:00:00\"}");
        publish("DELETE", "ledger", "{\"id\": 402, \"amount\": 100.01, \"created_at\": \"2026-10-01 00:00:00\"}");

        JsonNode change = alice.nextChange();
        assertThat(change.get("data").get("id").asInt()).isEqualTo(402);
        assertThat(change.get("data").get("amount").isTextual()).as("a decimal arrives as the string a query returns").isTrue();
        assertThat(change.get("data").get("amount").asText()).isEqualTo("100.01");
    }

    @Test
    void aRuleOnlyTheDatabaseCanJudge_isAskedOfMySql() throws Exception {
        ChangeSubscriber alice = subscribe(ALICE, "testGatedChanges");
        ChangeSubscriber bob = subscribe(BOB, "testGatedChanges");
        update("INSERT INTO gated VALUES (501, 'members only')");

        publish("INSERT", "gated", "{\"id\": 501, \"title\": \"members only\"}");

        assertThat(alice.nextChange().get("data").get("title").asText()).isEqualTo("members only");
        update("INSERT INTO members VALUES (?)", BOB);
        update("INSERT INTO gated VALUES (502, 'now a member')");
        publish("INSERT", "gated", "{\"id\": 502, \"title\": \"now a member\"}");
        assertThat(bob.nextChange().get("data").get("id").asInt()).as("Bob heard nothing before he was a member").isEqualTo(502);
    }

    @Test
    void aTableNoPermissionNamesIsNotSubscribable() throws Exception {
        ChangeSubscriber nobody = subscribe(ALICE, "testMembersChanges");

        assertThat(nobody.refusal()).contains("Unknown subscription");
    }

    private static String row(int id, String owner, String title) {
        return "{\"id\": " + id + ", \"owner_id\": \"" + owner + "\", \"title\": \"" + title + "\"}";
    }

    private static String jwt(String userId) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId)
                .claim("projectId", PROJECT)
                .audience("excalibase:" + PROJECT)
                .claim("role", ROLE)
                .issuer("excalibase")
                .issueTime(Date.from(Instant.parse("2024-01-01T00:00:00Z")))
                .expirationTime(Date.from(Instant.parse("2099-01-01T00:00:00Z")))
                .build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(PRIVATE_KEY));
        return signed.serialize();
    }
}
