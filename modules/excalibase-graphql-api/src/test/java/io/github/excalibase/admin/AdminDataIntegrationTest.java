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

import java.util.List;
import java.util.Map;

import static io.github.excalibase.admin.AdminTestEngine.HEADER;
import static io.github.excalibase.admin.AdminTestEngine.PROJECT;
import static io.github.excalibase.admin.AdminTestEngine.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The data browser's endpoint: the admin port runs a GraphQL request as the service role, or read-only as a role
 * the permission document names, through the same execution path as a public request.
 */
class AdminDataIntegrationTest extends EngineIntegrationTest {

    private static final int ADMIN_PORT = FreePort.find();
    private static final String DATA = "/_admin/v1/data/" + PROJECT + "/graphql";
    private static final String ROLES = "/_admin/v1/data/" + PROJECT + "/roles";
    private static final String ANN_NOTE = "note-for-ann";
    private static final String USER = "user";
    private static final String CLERK = "clerk";
    private static final String SERVICE = "service";
    private static final String VIEW_AS = "X-Excalibase-View-As";
    private static final String NOTES = "{ publicOrders { id amount secret_note } }";
    private static final String COLUMNS = "{ publicOrders { id amount } }";
    private static final String INSERT = "mutation { createPublicOrders(input: { owner: \"cy\", amount: 30, "
            + "secret_note: \"hush-value-77\" }) { id } }";
    private static final String OWNERS = "{ publicOrders { owner } }";
    private static final String SERVICE_INSERT = "mutation { createPublicOrders(input: { owner: \"dee\", amount: 40, "
            + "secret_note: \"hush-value-88\" }) { id } }";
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

    private HttpAnswer run(String query, String... extra) {
        String[] headers = new String[extra.length + 2];
        headers[0] = HEADER;
        headers[1] = SECRET;
        System.arraycopy(extra, 0, headers, 2, extra.length);
        return admin.graphql(DATA, query, headers);
    }

    private List<String> auditLines() {
        return audit.events().stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("without a role the request runs as service and sees every column")
    void serviceSeesEverything() {
        HttpAnswer answer = run(NOTES);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).contains(ANN_NOTE, "note-for-bob");
    }

    @Test
    @DisplayName("view as a role serves what that role's permissions allow, and no more")
    void viewAsRoleObeysPermissions() {
        assertThat(run(COLUMNS, VIEW_AS, USER).body()).contains("\"amount\"").doesNotContain("errors");
        HttpAnswer wide = run(NOTES, VIEW_AS, USER);

        assertThat(wide.body()).doesNotContain(ANN_NOTE).contains("errors");
    }

    @Test
    @DisplayName("view as a role with no rule on the table sees nothing of it")
    void viewAsRoleWithoutRules() {
        assertThat(run(COLUMNS, VIEW_AS, "anon").body()).doesNotContain(ANN_NOTE).contains("errors");
    }

    @Test
    @DisplayName("view as a role is read-only: a mutation is refused on the server and writes nothing")
    void viewAsRefusesMutations() {
        HttpAnswer refused = run(INSERT, VIEW_AS, CLERK);

        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.body()).contains("view_as_read_only");
        assertThat(run(OWNERS).body()).contains("ann").doesNotContain("cy");
    }

    @Test
    @DisplayName("view as service spelt out is the same as no role")
    void viewAsServiceIsService() {
        assertThat(run(NOTES, VIEW_AS, SERVICE).body()).contains(ANN_NOTE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"hacker", "admin", "USER", "user,service", "x-excalibase-user-id", "../service", ""})
    @DisplayName("a role the document does not name is refused, whatever it looks like")
    void unknownRoleRefused(String role) {
        HttpAnswer answer = run(NOTES, VIEW_AS, role);

        assertThat(answer.status()).isIn(400, 403);
        assertThat(answer.body()).doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("claims and session headers a client sends are not applied")
    void clientClaimsIgnored() {
        HttpAnswer answer = run(COLUMNS, VIEW_AS, USER, "X-Excalibase-User-Id", "1", "X-Excalibase-Role", SERVICE,
                "Authorization", "Bearer eyJhbGciOiJub25lIn0.eyJyb2xlIjoic2VydmljZSJ9.");

        assertThat(answer.body()).doesNotContain(ANN_NOTE);
        assertThat(run(NOTES, VIEW_AS, USER, "X-Excalibase-Role", SERVICE).body()).doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("a service write works, and is audit-logged with who, where, as what and which operation, never a value")
    void serviceWriteIsAudited() {
        HttpAnswer answer = run(SERVICE_INSERT);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).doesNotContain("errors");
        String line = String.join("\n", auditLines());
        assertThat(line)
                .contains("admin_data_write", "actor=admin", "project=" + PROJECT, "role=service",
                        "operation=mutation", "createPublicOrders", "admin_data_outcome", "outcome=success")
                .doesNotContain("hush-value-88")
                .doesNotContain("dee")
                .doesNotContain(SECRET);
    }

    @Test
    @DisplayName("a write the database refuses is audited as a failure, still without its values")
    void failedWriteIsAudited() {
        String failing = "mutation { createPublicOrders(input: { amount: 1, secret_note: \"hush-value-99\" }) { id } }";

        run(failing);

        assertThat(String.join("\n", auditLines()))
                .contains("admin_data_write", "admin_data_outcome", "outcome=failure")
                .doesNotContain("hush-value-99");
    }

    @Test
    @DisplayName("a refused view-as write is audit-logged as refused")
    void refusedWriteIsAudited() {
        run(INSERT, VIEW_AS, CLERK);

        String line = String.join("\n", auditLines());
        assertThat(line).contains("admin_data_refused", "role=clerk", "operation=mutation")
                .doesNotContain("hush-value-77");
    }

    @Test
    @DisplayName("a read is not an audited write")
    void readIsNotWrite() {
        run(NOTES);

        assertThat(String.join("\n", auditLines())).doesNotContain("admin_data_write");
    }

    @Test
    @DisplayName("the roles a viewer may pick come from the document, with anon, never from the client")
    void rolesList() {
        HttpAnswer answer = admin.get(ROLES, HEADER, SECRET);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.json().path("roles").findValuesAsText("name")).containsExactlyInAnyOrder("anon", CLERK, USER);
        assertThat(answer.body()).doesNotContain("service\"");
    }

    // --- reachability and project binding ---

    @Test
    @DisplayName("the endpoint is a 404 on the public port, secret or not")
    void notOnPublicPort() {
        assertThat(http.graphql(DATA, NOTES, HEADER, SECRET).status()).isEqualTo(404);
        assertThat(http.get(ROLES, HEADER, SECRET).status()).isEqualTo(404);
        assertThat(http.graphql(DATA, NOTES).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("without the admin secret the endpoint answers 401 and runs nothing")
    void needsSecret() {
        assertThat(admin.graphql(DATA, NOTES).status()).isEqualTo(401);
        assertThat(admin.graphql(DATA, INSERT, HEADER, "wrong-secret-0123456789-abcdefghijklmnopqrs").status()).isEqualTo(401);
        assertThat(admin.get(ROLES).status()).isEqualTo(401);
        assertThat(run(OWNERS).body()).contains("ann").doesNotContain("cy");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_admin/v1/data/other-project/graphql", "/_admin/v1/data/graphql", "/_admin/v1/data//graphql",
            "/_admin/v1/data/other-project/roles", "/_admin/v1/data/proj-admin/../other/graphql"})
    @DisplayName("a path that names another project, or none, runs nothing")
    void projectMustMatch(String path) {
        HttpAnswer answer = admin.graphql(path, NOTES, HEADER, SECRET);

        assertThat(answer.status()).isIn(400, 404, 405);
        assertThat(answer.body()).doesNotContain(ANN_NOTE);
        assertThat(admin.get(path, HEADER, SECRET).status()).isIn(400, 404, 405);
    }

    @Test
    @DisplayName("a body without a query is a 400, not a server error")
    void missingQuery() {
        HttpAnswer answer = admin.postJson(DATA, Map.of("variables", Map.of()), HEADER, SECRET);

        assertThat(answer.status()).isEqualTo(400);
    }
}
