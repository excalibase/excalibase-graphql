package io.github.excalibase.admin;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.github.excalibase.support.CapturedLogs;
import io.github.excalibase.support.EngineClient;
import io.github.excalibase.support.EngineIntegrationTest;
import io.github.excalibase.support.FreePort;
import io.github.excalibase.support.HttpAnswer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.Map;

import static io.github.excalibase.admin.AdminTestEngine.HEADER;
import static io.github.excalibase.admin.AdminTestEngine.PROJECT;
import static io.github.excalibase.admin.AdminTestEngine.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The API explorer's REST endpoint: the admin port runs a REST request as the service role, or read-only as a role the
 * permission document names, through the same controller a public request reaches.
 */
class AdminRestIntegrationTest extends EngineIntegrationTest {

    private static final int ADMIN_PORT = FreePort.find();
    private static final String REST = "/_admin/v1/data/" + PROJECT + "/rest";
    private static final String ORDERS = REST + "/orders";
    private static final String ANN_NOTE = "note-for-ann";
    private static final String USER = "user";
    private static final String CLERK = "clerk";
    private static final String VIEW_AS = "X-Excalibase-View-As";
    private static final String OPENAPI = "application/openapi+json";
    private static final String POST = "POST";
    private static final String ACCEPT = "Accept";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String JSON = "application/json";
    private static final String ROLE_HEADER = "X-Excalibase-Role";
    private static final String SELECT_ID_AMOUNT = "?select=id,amount";
    private static final String SELECT_NOTE = "?select=secret_note";
    private static final String NEW_ROW = "hush-value-55";
    private static final String OWNER = "owner";
    private static final String AUTHORIZATION = "Authorization";
    private static final String ANN = "ann";
    private static final String BOB = "bob";
    private static final String VIEW_AS_USER = "X-Excalibase-View-As-User";
    private static final String SELECT_ID_OWNER = "?select=id,owner";
    private static final String DOCUMENT = """
            format: 1
            projectId: proj-admin
            tables:
              - table: public.orders
                role: user
                select:
                  filter: {}
                  columns: ["id", "amount"]
              - table: public.orders
                role: clerk
                select:
                  filter: {}
                  columns: "*"
              - table: public.orders
                role: owner
                select:
                  filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
                  columns: ["id", "owner"]
              - table: public.orders
                role: writer
                select:
                  filter: {}
                  columns: "*"
                insert:
                  check: {}
                  columns: "*"
                  set: {}
            """;
    private static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withInitScript("init-admin-data.sql");

    private final EngineClient admin = AdminTestEngine.on(ADMIN_PORT);
    private CapturedLogs audit;
    private final Logger auditLog = (Logger) LoggerFactory.getLogger(AdminDataAudit.class);

    @Override
    public Map<String, String> getProperties() {
        postgres.start();
        Map<String, String> properties = AdminTestEngine.consoleOn(AdminTestEngine.documentFile(DOCUMENT), -1, ADMIN_PORT);
        properties.put("spring.datasource.url", postgres.getJdbcUrl());
        properties.put("spring.datasource.username", postgres.getUsername());
        properties.put("spring.datasource.password", postgres.getPassword());
        return properties;
    }

    @BeforeEach
    void attach() {
        audit = new CapturedLogs();
        audit.start();
        auditLog.addAppender(audit);
    }

    @AfterEach
    void detach() {
        auditLog.detachAppender(audit);
    }

    private static String[] withSecret(String... extra) {
        String[] headers = new String[extra.length + 2];
        headers[0] = HEADER;
        headers[1] = SECRET;
        System.arraycopy(extra, 0, headers, 2, extra.length);
        return headers;
    }

    private HttpAnswer get(String path, String... extra) {
        return admin.get(path, withSecret(extra));
    }

    private HttpAnswer send(String method, String path, String body, String... extra) {
        return admin.send(method, path, body, withSecret(extra));
    }

    private String auditText() {
        return String.join("\n", audit.events().stream().map(ILoggingEvent::getFormattedMessage).toList());
    }

    @Test
    @DisplayName("without a role a read runs as service and sees every column")
    void serviceReads() {
        HttpAnswer answer = get(ORDERS);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).contains(ANN_NOTE, "note-for-bob");
    }

    @Test
    @DisplayName("view as a role reads what that role's permissions allow, and no more")
    void viewAsObeysPermissions() {
        assertThat(get(ORDERS + SELECT_ID_AMOUNT, VIEW_AS, USER).body()).contains("amount").doesNotContain(ANN_NOTE);
        HttpAnswer wide = get(ORDERS + SELECT_NOTE, VIEW_AS, USER);

        assertThat(wide.status()).isGreaterThanOrEqualTo(400);
        assertThat(wide.body()).doesNotContain(ANN_NOTE);
        assertThat(get(ORDERS, VIEW_AS, "anon").body()).doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("a trial write from the explorer keeps nothing, on whichever Prefer line it is asked")
    void trialFromTheExplorerKeepsNothing() {
        String row = "{\"owner\":\"trial\",\"amount\":1,\"secret_note\":\"" + "never-kept-1429\"}";

        HttpAnswer trial = send(POST, ORDERS, row, CONTENT_TYPE, JSON, "Prefer", "return=representation",
                "Prefer", "Tx=rollback");
        HttpAnswer unknown = send(POST, ORDERS, row, CONTENT_TYPE, JSON, "Prefer", "tx=banana");

        assertThat(trial.status()).isEqualTo(201);
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(get(ORDERS).body()).doesNotContain("never-kept-1429");
    }

    @ParameterizedTest
    @ValueSource(strings = {POST, "PATCH", "PUT", "DELETE"})
    @DisplayName("view as a role is read-only: every write method is refused on the server and writes nothing")
    void viewAsRefusesWrites(String method) {
        String path = ORDERS + "?owner=eq.ann";
        String body = "DELETE".equals(method) ? null : "{\"owner\":\"cy\",\"amount\":30,\"secret_note\":\"" + NEW_ROW + "\"}";

        HttpAnswer refused = send(method, path, body, CONTENT_TYPE, JSON, VIEW_AS, CLERK);

        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body()).contains("view_as_read_only");
        assertThat(get(ORDERS).body()).contains("ann").doesNotContain("cy").doesNotContain(NEW_ROW);
        assertThat(auditText()).contains("admin_data_refused", "role=clerk").doesNotContain(NEW_ROW);
    }

    @Test
    @DisplayName("view as a role that may insert is still refused, and writes nothing")
    void viewAsRoleWithInsertRightIsRefused() {
        String row = "{\"owner\":\"wes\",\"amount\":50,\"secret_note\":\"" + NEW_ROW + "\"}";

        HttpAnswer refused = send(POST, ORDERS, row, CONTENT_TYPE, JSON, VIEW_AS, "writer");

        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body()).contains("view_as_read_only");
        assertThat(get(ORDERS).body()).doesNotContain("wes").doesNotContain(NEW_ROW);
    }

    @Test
    @DisplayName("view as a role with a user id: an own-rows rule returns only that user's rows")
    void viewAsUserSeesOwnRows() {
        HttpAnswer ann = get(ORDERS + SELECT_ID_OWNER, VIEW_AS, OWNER, VIEW_AS_USER, ANN);
        HttpAnswer bob = get(ORDERS + SELECT_ID_OWNER, VIEW_AS, OWNER, VIEW_AS_USER, BOB);

        assertThat(ann.status()).isEqualTo(200);
        assertThat(ann.body()).contains(ANN).doesNotContain(BOB);
        assertThat(bob.status()).isEqualTo(200);
        assertThat(bob.body()).contains(BOB).doesNotContain(ANN);
    }

    @Test
    @DisplayName("view as a role without a user id: an own-rows rule fails with the missing session variable, and no row")
    void viewAsWithoutUserNamesTheMissingVariable() {
        HttpAnswer answer = get(ORDERS + SELECT_ID_OWNER, VIEW_AS, OWNER);

        assertThat(answer.status()).isGreaterThanOrEqualTo(400);
        assertThat(answer.body()).contains("no session variable x-excalibase-user-id")
                .doesNotContain("\"" + ANN + "\"").doesNotContain("\"bob\"");
    }

    @Test
    @DisplayName("a user id with a control character, or longer than the limit, is refused before anything runs")
    void invalidUserIdRefused() {
        HttpAnswer control = get(ORDERS + SELECT_ID_OWNER, VIEW_AS, OWNER, VIEW_AS_USER, "tab\there");
        HttpAnswer tooLong = get(ORDERS + SELECT_ID_OWNER, VIEW_AS, OWNER, VIEW_AS_USER, "a".repeat(129));

        assertThat(control.status()).isEqualTo(400);
        assertThat(control.body()).contains("invalid_user_id").doesNotContain(BOB);
        assertThat(tooLong.status()).isEqualTo(400);
        assertThat(tooLong.body()).contains("invalid_user_id");
    }

    @Test
    @DisplayName("a user id without a role is refused, so it never runs as service")
    void userWithoutRoleRefused() {
        HttpAnswer answer = get(ORDERS, VIEW_AS_USER, ANN);

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.body()).contains("view_as_user_needs_role").doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("a write as a role and a user is refused, and the audit line names both")
    void viewAsUserIsReadOnlyAndAudited() {
        String row = "{\"owner\":\"ann\",\"amount\":70,\"secret_note\":\"" + NEW_ROW + "\"}";

        HttpAnswer refused = send(POST, ORDERS, row, CONTENT_TYPE, JSON, VIEW_AS, OWNER, VIEW_AS_USER, ANN);

        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body()).contains("view_as_read_only");
        assertThat(get(ORDERS).body()).doesNotContain(NEW_ROW);
        assertThat(auditText()).contains("admin_data_refused", "role=owner", "user=\"ann\"").doesNotContain(NEW_ROW);
    }

    @Test
    @DisplayName("an end user's token on the public port cannot pick the user id with the view-as headers")
    void endUserTokenCannotSetTheUser() {
        String token = AdminTestEngine.endUserToken(BOB, OWNER);

        HttpAnswer answer = http.get("/" + PROJECT + "/api/v1/orders" + SELECT_ID_OWNER, "Accept-Profile", "public",
                AUTHORIZATION, "Bearer " + token, VIEW_AS, OWNER, VIEW_AS_USER, ANN);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).contains(BOB).doesNotContain(ANN);
    }

    @Test
    @DisplayName("an end user's token on the admin port is refused, user id or not")
    void endUserTokenRefusedOnAdminPort() {
        String token = AdminTestEngine.endUserToken(BOB, OWNER);

        HttpAnswer answer = admin.get(ORDERS + SELECT_ID_OWNER, AUTHORIZATION, "Bearer " + token, VIEW_AS, OWNER,
                VIEW_AS_USER, ANN);

        assertThat(answer.status()).isEqualTo(401);
        assertThat(answer.body()).doesNotContain(ANN);
    }

    @Test
    @DisplayName("a draft in a REST body is not read: it grants nothing, and a write as a role is still refused")
    void restDoesNotReadADraft() {
        String draft = DOCUMENT.replace("role: user\n    select:", "role: user\n    insert: {check: {}, columns: '*'}\n    select:")
                .replace("\n", "\\n").replace("\"", "\\\"");
        String row = "{\"owner\":\"zed\",\"amount\":60,\"secret_note\":\"" + NEW_ROW + "\",\"draftRules\":\"" + draft + "\"}";

        HttpAnswer refused = send(POST, ORDERS, row, CONTENT_TYPE, JSON, VIEW_AS, USER);

        assertThat(refused.status()).isIn(400, 403);
        assertThat(get(ORDERS).body()).doesNotContain("zed");
    }

    @Test
    @DisplayName("a write that names a column the table does not have is a 400, not a server error")
    void unknownColumnIsBadRequest() {
        HttpAnswer answer = send(POST, ORDERS, "{\"nope\":1}", CONTENT_TYPE, JSON);

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.body()).doesNotContain("INSERT");
    }

    @Test
    @DisplayName("view as a role cannot call a function with a write either")
    void viewAsRefusesRpcPost() {
        HttpAnswer refused = send(POST, REST + "/rpc/anything", "{}", CONTENT_TYPE, JSON, VIEW_AS, CLERK);

        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body()).contains("view_as_read_only");
    }

    @Test
    @DisplayName("a service write works and is audit-logged without its values")
    void serviceWriteIsAudited() {
        HttpAnswer created = send(POST, ORDERS, "{\"owner\":\"dee\",\"amount\":40,\"secret_note\":\"" + NEW_ROW + "\"}",
                CONTENT_TYPE, JSON);

        assertThat(created.status()).isEqualTo(201);
        assertThat(auditText()).contains("admin_data_write", "role=service", "POST orders", "outcome=success")
                .doesNotContain(NEW_ROW).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("the document served is the role's own: service sees the table, a role without rights does not")
    void openApiIsPerRole() {
        HttpAnswer service = get(REST, ACCEPT, OPENAPI);
        HttpAnswer nobody = get(REST, ACCEPT, OPENAPI, VIEW_AS, "anon");

        assertThat(service.status()).isEqualTo(200);
        assertThat(service.json().path("paths").has("/orders")).isTrue();
        assertThat(nobody.json().path("paths").has("/orders")).isFalse();
    }

    @Test
    @DisplayName("an engine refusal keeps its own shape: a bad limit is a 400, not a server error")
    void badRequestKeepsItsShape() {
        assertThat(get(ORDERS + "?limit=abc").status()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"hacker", "admin", "USER", "user,service", "../service"})
    @DisplayName("a role the document does not name is refused")
    void unknownRoleRefused(String role) {
        HttpAnswer answer = get(ORDERS, VIEW_AS, role);

        assertThat(answer.status()).isIn(400, 403);
        assertThat(answer.body()).doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("claims a client sends are not applied")
    void clientClaimsIgnored() {
        HttpAnswer answer = get(ORDERS + SELECT_ID_AMOUNT, VIEW_AS, USER, ROLE_HEADER, "service",
                AUTHORIZATION, "Bearer eyJhbGciOiJub25lIn0.eyJyb2xlIjoic2VydmljZSJ9.");

        assertThat(answer.body()).doesNotContain(ANN_NOTE);
        assertThat(get(ORDERS + SELECT_NOTE, VIEW_AS, USER, ROLE_HEADER, "service").body())
                .doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("the endpoint is a 404 on the public port and a 401 without the secret")
    void reachability() {
        assertThat(http.get(ORDERS, HEADER, SECRET).status()).isEqualTo(404);
        assertThat(admin.get(ORDERS).status()).isEqualTo(401);
        assertThat(admin.send(POST, ORDERS, "{}").status()).isEqualTo(401);
    }

    @Test
    @DisplayName("a path that names another project runs nothing")
    void projectMustMatch() {
        HttpAnswer answer = get("/_admin/v1/data/other-project/rest/orders");

        assertThat(answer.status()).isIn(400, 404);
        assertThat(answer.body()).doesNotContain(ANN_NOTE);
        assertThat(get("/_admin/v1/data/rest/orders").status()).isGreaterThanOrEqualTo(400);
    }
}
