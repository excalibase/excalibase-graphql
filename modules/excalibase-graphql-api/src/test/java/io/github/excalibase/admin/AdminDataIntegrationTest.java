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

import java.time.Duration;
import java.util.stream.IntStream;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Map;

import static io.github.excalibase.admin.AdminTestEngine.HEADER;
import static io.github.excalibase.admin.AdminTestEngine.PROJECT;
import static io.github.excalibase.admin.AdminTestEngine.SECRET;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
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
              - table: public.orders
                role: owner
                select:
                  filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
                  columns: ["id", "owner"]
            """;
    private static final String OWNER = "owner";
    private static final String AUTHORIZATION = "Authorization";
    private static final String ANN = "ann";
    private static final String BOB = "bob";
    private static final String VIEW_AS_USER = "X-Excalibase-View-As-User";
    private static final String DRAFT_KEY = "draftRules";
    private static final String OWN_ROWS = "{ publicOrders { id owner } }";
    private static final String AUDITOR = "auditor";
    private static final String DRAFT = """
            format: 1
            projectId: proj-admin
            tables:
              - table: public.orders
                role: user
                select:
                  filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
                  columns: ["id", "owner"]
              - table: public.orders
                role: auditor
                select:
                  filter: {}
                  columns: ["id", "owner"]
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


    private HttpAnswer runDraft(String query, String draft, String... extra) {
        String[] headers = new String[extra.length + 2];
        headers[0] = HEADER;
        headers[1] = SECRET;
        System.arraycopy(extra, 0, headers, 2, extra.length);
        return admin.postJson(DATA, Map.of("query", query, DRAFT_KEY, draft), headers);
    }

    private List<String> auditLines() {
        return audit.events().stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("a bad introspection on the admin port shows nothing of the engine's code")
    void anIntrospectionErrorShowsNothingInternal() {
        for (String query : List.of("query A { __typename } query B { __typename }", "{ __schema { nothing } }",
                "query($n: String!) { __type(name: $n) { name } }")) {
            HttpAnswer answer = run(query);

            assertThat(answer.body()).contains("\"errors\"", "\"message\"")
                    .doesNotContain("stackTrace", "className", "java.", ".java", "graphql.");
        }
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

    private HttpAnswer runNamed(String query, String operationName, String... extra) {
        String[] headers = new String[extra.length + 2];
        headers[0] = HEADER;
        headers[1] = SECRET;
        System.arraycopy(extra, 0, headers, 2, extra.length);
        return admin.postJson(DATA, Map.of("query", query, "operationName", operationName), headers);
    }

    @Test
    @DisplayName("view as a role judges the named operation: a mutation beside the named query neither refuses nor runs")
    void viewAsJudgesTheNamedOperation() {
        String document = "mutation M " + INSERT.substring("mutation ".length()) + " query Q " + COLUMNS;

        HttpAnswer read = runNamed(document, "Q", VIEW_AS, CLERK);
        HttpAnswer write = runNamed(document, "M", VIEW_AS, CLERK);

        assertThat(read.status()).as(read.body()).isEqualTo(200);
        assertThat(read.body()).contains("\"amount\"").doesNotContain("errors");
        assertThat(write.status()).isEqualTo(403);
        assertThat(run(OWNERS).body()).doesNotContain("cy");
        assertThat(auditLines()).noneMatch(line -> line.startsWith("admin_data_write "));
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
                AUTHORIZATION, "Bearer eyJhbGciOiJub25lIn0.eyJyb2xlIjoic2VydmljZSJ9.");

        assertThat(answer.body()).doesNotContain(ANN_NOTE);
        assertThat(run(NOTES, VIEW_AS, USER, "X-Excalibase-Role", SERVICE).body()).doesNotContain(ANN_NOTE);
    }

    private int ordersOf(String owner) {
        try (var connection = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
             var count = connection.prepareStatement("select count(*) from public.orders where owner = ?")) {
            count.setString(1, owner);
            try (var rows = count.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a service write that asks for a trial or a cap is refused and saves nothing; a read with it is answered")
    void aServiceWriteThatAsksForATrialIsRefused() {
        String write = "mutation { createPublicOrders(input: { owner: \"trial-eve\", amount: 5 }) { id } }";
        for (String preference : List.of("tx=rollback", "max-affected=1")) {
            HttpAnswer answer = run(write, "Prefer", preference);

            assertThat(answer.status()).as(preference + " " + answer.body()).isEqualTo(400);
            assertThat(answer.body()).contains("Prefer", "GraphQL mutation", "nothing was run");
            assertThat(ordersOf("trial-eve")).as(preference).isZero();
        }
        HttpAnswer read = run(OWNERS, "Prefer", "tx=rollback");
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.body()).contains("ann").doesNotContain("errors");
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
    @DisplayName("fragments nested past the bound are refused on the admin port too, before any of the work")
    void aLongFragmentChainIsRefused() {
        String chain = IntStream.range(0, 990).mapToObj(i -> "fragment F" + i + " on Query { "
                + (i < 989 ? "...F" + (i + 1) : "__typename") + " }").collect(Collectors.joining(" "));

        HttpAnswer answer = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> run("{ __schema { queryType { name } } ...F0 } " + chain));

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.body()).contains("nest deeper than 100");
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
        assertThat(answer.json().path("roles").findValuesAsText("name")).containsExactlyInAnyOrder("anon", CLERK, OWNER, USER);
        assertThat(answer.body()).doesNotContain("service\"");
    }

    // --- viewing as a role and a user, on the rules the engine serves ---

    @Test
    @DisplayName("view as a role with a user id: an own-rows rule returns only that user's rows")
    void viewAsUserSeesOwnRows() {
        HttpAnswer ann = run(OWN_ROWS, VIEW_AS, OWNER, VIEW_AS_USER, ANN);
        HttpAnswer bob = run(OWN_ROWS, VIEW_AS, OWNER, VIEW_AS_USER, BOB);

        assertThat(ann.status()).isEqualTo(200);
        assertThat(ann.body()).contains(ANN).doesNotContain(BOB).doesNotContain("errors");
        assertThat(bob.body()).contains(BOB).doesNotContain(ANN).doesNotContain("errors");
    }

    @Test
    @DisplayName("view as a role without a user id: an own-rows rule fails with the missing session variable, and no row")
    void viewAsWithoutUserNamesTheMissingVariable() {
        HttpAnswer answer = run(OWN_ROWS, VIEW_AS, OWNER);

        assertThat(answer.body()).contains("no session variable x-excalibase-user-id")
                .doesNotContain("\"" + ANN + "\"").doesNotContain("\"" + BOB + "\"");
    }

    @Test
    @DisplayName("a user id without a role is refused, so it never runs as service")
    void userWithoutRoleRefused() {
        HttpAnswer answer = run(NOTES, VIEW_AS_USER, ANN);

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.body()).contains("view_as_user_needs_role").doesNotContain(ANN_NOTE);
    }

    @Test
    @DisplayName("a write as a role and a user is refused, and the audit line names both")
    void viewAsUserIsReadOnlyAndAudited() {
        HttpAnswer refused = run(INSERT, VIEW_AS, OWNER, VIEW_AS_USER, ANN);

        assertThat(refused.status()).isEqualTo(403);
        assertThat(run(OWNERS).body()).doesNotContain("cy");
        assertThat(String.join("\n", auditLines())).contains("admin_data_refused", "role=owner", "user=\"ann\"")
                .doesNotContain("hush-value-77");
    }

    @Test
    @DisplayName("an end user's token on the public port cannot pick the user id with the view-as headers")
    void endUserTokenCannotSetTheUser() {
        String token = AdminTestEngine.endUserToken(BOB, OWNER);

        HttpAnswer answer = http.graphql("/" + PROJECT + "/graphql", OWN_ROWS, AUTHORIZATION, "Bearer " + token,
                VIEW_AS, OWNER, VIEW_AS_USER, ANN);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).contains(BOB).doesNotContain(ANN);
    }

    @Test
    @DisplayName("an end user's token on the admin port is refused, user id or not")
    void endUserTokenRefusedOnAdminPort() {
        String token = AdminTestEngine.endUserToken(BOB, OWNER);

        HttpAnswer answer = admin.graphql(DATA, OWN_ROWS, AUTHORIZATION, "Bearer " + token, VIEW_AS, OWNER,
                VIEW_AS_USER, ANN);

        assertThat(answer.status()).isEqualTo(401);
        assertThat(answer.body()).doesNotContain(ANN);
    }

    // --- testing a draft as a role ---

    @Test
    @DisplayName("a draft runs as the role with the user id given: only that user's rows come back")
    void draftRunsAsRoleWithUser() {
        HttpAnswer ann = runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER, VIEW_AS_USER, "ann");
        HttpAnswer bob = runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER, VIEW_AS_USER, "bob");

        assertThat(ann.status()).isEqualTo(200);
        assertThat(ann.body()).contains("ann").doesNotContain("bob").doesNotContain("errors");
        assertThat(bob.body()).contains("bob").doesNotContain("ann").doesNotContain("errors");
    }

    @Test
    @DisplayName("testing a draft leaves what the engine serves as it was")
    void draftChangesNothingServed() {
        runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER, VIEW_AS_USER, "ann");

        HttpAnswer served = run("{ publicOrders { id amount } }", VIEW_AS, USER);
        assertThat(served.body()).contains("10").contains("20");
        assertThat(run(OWNERS).body()).contains("ann").contains("bob");
    }

    @Test
    @DisplayName("a role only the draft names can be tested, and only with the draft")
    void draftNamesARole() {
        assertThat(runDraft(OWN_ROWS, DRAFT, VIEW_AS, AUDITOR).body()).contains("ann").contains("bob");
        assertThat(run(OWN_ROWS, VIEW_AS, AUDITOR).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("a rule that needs the user, with no user id given, fails and shows no row")
    void draftWithoutUserFails() {
        HttpAnswer answer = runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER);

        assertThat(answer.body()).contains("errors").doesNotContain("ann").doesNotContain("bob");
    }

    @Test
    @DisplayName("a draft the parser refuses is a 422 with the parser's words, and runs nothing")
    void invalidDraftRefused() {
        String broken = DRAFT.replace("select:", "selct:");

        HttpAnswer answer = runDraft(OWN_ROWS, broken, VIEW_AS, USER, VIEW_AS_USER, "ann");

        assertThat(answer.status()).isEqualTo(422);
        assertThat(answer.body()).contains("invalid_draft").contains("selct").doesNotContain("bob");
    }

    @Test
    @DisplayName("a draft for another project is refused")
    void draftForAnotherProjectRefused() {
        HttpAnswer answer = runDraft(OWN_ROWS, DRAFT.replace("proj-admin", "other"), VIEW_AS, USER, VIEW_AS_USER, "ann");

        assertThat(answer.status()).isEqualTo(422);
        assertThat(answer.body()).doesNotContain("bob");
    }

    @Test
    @DisplayName("a draft needs a role to run as: service is never governed by it")
    void draftNeedsRole() {
        assertThat(runDraft(OWN_ROWS, DRAFT).status()).isEqualTo(400);
        assertThat(runDraft(OWN_ROWS, DRAFT, VIEW_AS, SERVICE).status()).isEqualTo(400);
        assertThat(runDraft(OWN_ROWS, DRAFT).body()).doesNotContain("bob");
    }

    @Test
    @DisplayName("a draft that is not text is a 400")
    void draftMustBeText() {
        HttpAnswer answer = admin.postJson(DATA, Map.of("query", OWN_ROWS, DRAFT_KEY, Map.of("a", 1)), HEADER, SECRET,
                VIEW_AS, USER);

        assertThat(answer.status()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tab\there"})
    @DisplayName("a user id with a control character is refused")
    void userIdWithControlCharactersRefused(String userId) {
        HttpAnswer answer = runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER, VIEW_AS_USER, userId);

        assertThat(answer.status()).isIn(400, 422);
        assertThat(answer.body()).doesNotContain("bob");
    }

    @Test
    @DisplayName("a user id longer than the limit is refused")
    void userIdTooLongRefused() {
        HttpAnswer answer = runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER, VIEW_AS_USER, "a".repeat(129));

        assertThat(answer.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("a client's own claims and session headers do not stand in for the user id")
    void draftIgnoresClientIdentity() {
        HttpAnswer answer = runDraft(OWN_ROWS, DRAFT, VIEW_AS, USER, VIEW_AS_USER, "ann", "X-Excalibase-User-Id", "bob");

        assertThat(answer.body()).contains("ann").doesNotContain("bob");
    }

    @Test
    @DisplayName("a draft run is read-only, as every view as a role is")
    void draftRunIsReadOnly() {
        HttpAnswer refused = runDraft(INSERT, DRAFT, VIEW_AS, USER, VIEW_AS_USER, "ann");

        assertThat(refused.status()).isEqualTo(403);
        assertThat(run(OWNERS).body()).doesNotContain("cy");
    }

    @Test
    @DisplayName("a draft that would let the role write still cannot: the draft engine is read-only too")
    void draftThatGrantsInsertStillRefusesWrites() {
        String draft = DRAFT.replace("role: user\n", "role: user\n    insert: {check: {}, columns: \"*\"}\n");

        HttpAnswer refused = runDraft(INSERT, draft, VIEW_AS, USER, VIEW_AS_USER, "ann");

        assertThat(refused.status()).isEqualTo(403);
        assertThat(run(OWNERS).body()).doesNotContain("cy");
    }

    @Test
    @DisplayName("a draft run needs the admin secret")
    void draftNeedsSecret() {
        HttpAnswer answer = admin.postJson(DATA, Map.of("query", OWN_ROWS, DRAFT_KEY, DRAFT), VIEW_AS, USER);

        assertThat(answer.status()).isEqualTo(401);
    }

    @Test
    @DisplayName("a draft larger than a document may be is refused")
    void hugeDraftRefused() {
        HttpAnswer answer = runDraft(OWN_ROWS, DRAFT + "# " + "x".repeat(1_100_000), VIEW_AS, USER, VIEW_AS_USER, "ann");

        assertThat(answer.status()).isEqualTo(422);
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
