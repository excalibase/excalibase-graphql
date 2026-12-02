package io.github.excalibase.mongodb;

import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.rls.Assignment;
import io.github.excalibase.rls.ColumnPolicy;
import io.github.excalibase.rls.LogicOperator;
import io.github.excalibase.rls.MaskMode;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.RuleOperator;
import io.github.excalibase.rls.UserContext;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.excalibase.mongodb.Fixtures.caller;
import static io.github.excalibase.mongodb.Fixtures.rule;
import static org.assertj.core.api.Assertions.assertThat;

class DocumentChangeFilterTest {

    private static final String ALICE_ID = "65a000000000000000000001";
    private static final String BOB_ID = "65a000000000000000000002";
    private static final String OLD = "old";
    private static final String NEW = "new";

    private static MongoQueryEngine engine(List<Policy> policies, List<ColumnPolicy> masks) {
        Catalog catalog = Fixtures.catalog();
        return new MongoQueryEngine(catalog, new RowSecurity(catalog, policies), new ColumnSecurity(catalog, masks),
                new WriteSecurity(catalog, WriteRules.NONE), new FakeRunner(), MongoCapabilities.STANDARD,
                new MongoQueryEngine.Limits(30, 100));
    }

    private static MongoQueryEngine ownOrders() {
        Policy own = Fixtures.policy(PolicyEffect.ALLOW, rule("owner", RuleOperator.EQ, "{{currentUserId}}"));
        return engine(List.of(own), List.of(mask(MaskMode.HIDE, "secret"), mask(MaskMode.NULL, "status")));
    }

    private static ColumnPolicy mask(MaskMode mode, String... columns) {
        return new ColumnPolicy("c-" + mode, "c", "orders", Set.of(columns), Operation.ALL, mode, null, null, 0, true,
                List.of(Assignment.all()));
    }

    private static ChangeFilter filterFor(MongoQueryEngine engine, UserContext caller) {
        return engine.changes("orders", caller).orElseThrow();
    }

    /** A document as the watcher publishes it: canonical extended JSON, read the way the handlers read a change. */
    private static Map<String, Object> image(String id, String owner) {
        Map<String, Object> image = new LinkedHashMap<>();
        image.put("_id", Map.of("$oid", id));
        image.put("owner", owner);
        image.put("status", "open");
        image.put("total", Map.of("$numberInt", "10"));
        image.put("placedAt", Map.of("$date", Map.of("$numberLong", "1767225600000")));
        image.put("secret", "s3cret");
        image.put("undeclared", "never sent");
        return image;
    }

    private static Optional<Map<String, Object>> render(ChangeFilter filter, String type, Map<String, Object> data) {
        return filter.render(type, data, (sql, params) -> {
            throw new AssertionError("a document change never asks the database");
        });
    }

    @Test
    void anInsertTheCallerMayReadIsDeliveredAsAQueryReadsIt() {
        Map<String, Object> delivered = render(filterFor(ownOrders(), caller("alice")), "INSERT", image(ALICE_ID, "alice"))
                .orElseThrow();

        assertThat(delivered).containsEntry("id", ALICE_ID).containsEntry("owner", "alice").containsEntry("total", 10)
                .containsEntry("placedAt", "2026-01-01T00:00:00Z").containsEntry("status", null)
                .doesNotContainKeys("secret", "undeclared", "_id");
    }

    @Test
    void anInsertOutsideTheCallersRuleIsNotDelivered() {
        assertThat(render(filterFor(ownOrders(), caller("alice")), "INSERT", image(BOB_ID, "bob"))).isEmpty();
    }

    @Test
    void anUpdateThatMovesADocumentOutOfScopeDeliversOnlyTheOldImage() {
        Map<String, Object> update = Map.of(OLD, image(ALICE_ID, "alice"), NEW, image(ALICE_ID, "bob"));

        Map<String, Object> delivered = render(filterFor(ownOrders(), caller("alice")), "UPDATE", update).orElseThrow();

        assertThat(delivered).containsOnlyKeys(OLD);
        assertThat(asMap(delivered.get(OLD))).containsEntry("owner", "alice");
    }

    @Test
    void anUpdateThatMovesADocumentIntoScopeDeliversOnlyTheNewImage() {
        Map<String, Object> update = Map.of(OLD, image(ALICE_ID, "bob"), NEW, image(ALICE_ID, "alice"));

        Map<String, Object> delivered = render(filterFor(ownOrders(), caller("alice")), "UPDATE", update).orElseThrow();

        assertThat(delivered).containsOnlyKeys(NEW);
    }

    @Test
    void anUpdateWhollyOutsideTheRuleIsNotDelivered() {
        Map<String, Object> update = Map.of(OLD, image(BOB_ID, "bob"), NEW, image(BOB_ID, "bob"));

        assertThat(render(filterFor(ownOrders(), caller("alice")), "UPDATE", update)).isEmpty();
    }

    @Test
    void aDeleteIsJudgedByTheImageOfTheRemovedDocument() {
        ChangeFilter alice = filterFor(ownOrders(), caller("alice"));

        assertThat(render(alice, "DELETE", image(ALICE_ID, "alice"))).isPresent();
        assertThat(render(alice, "DELETE", image(BOB_ID, "bob"))).isEmpty();
    }

    @Test
    void anythingButAnInsertUpdateOrDeleteIsNotDelivered() {
        ChangeFilter alice = filterFor(ownOrders(), caller("alice"));

        assertThat(render(alice, "TRUNCATE", image(ALICE_ID, "alice"))).isEmpty();
        assertThat(render(alice, null, image(ALICE_ID, "alice"))).isEmpty();
        assertThat(render(alice, "UPDATE", image(ALICE_ID, "alice"))).as("an update without its images").isEmpty();
    }

    @Test
    void anImageThatIsNotExtendedJsonIsNotDelivered() {
        Map<String, Object> broken = image(ALICE_ID, "alice");
        broken.put("total", Map.of("$numberInt", "not a number"));

        assertThat(render(filterFor(ownOrders(), caller("alice")), "INSERT", broken)).isEmpty();
    }

    @Test
    void aCollectionTheCallerCannotReadHasNoSubscription() {
        Policy admins = new Policy("p", "p", "orders", PolicyEffect.ALLOW, Operation.ALL, LogicOperator.AND, 0, true,
                List.of(rule("status", RuleOperator.EQ, "open")), List.of(Assignment.role("admin")));

        assertThat(engine(List.of(admins), List.of()).changes("orders", caller("alice"))).isEmpty();
        assertThat(ownOrders().changes("customers", caller("alice"))).isEmpty();
    }

    @Test
    void theServiceRoleIsJudgedByNoRuleButSeesOnlyDeclaredFields() {
        UserContext service = new UserContext() {
            @Override public String userId() { return null; }
            @Override public String tenantId() { return null; }
            @Override public Set<String> roles() { return Set.of(); }
            @Override public Set<String> groupIds() { return Set.of(); }
            @Override public boolean bypassesPermissions() { return true; }
        };

        Map<String, Object> delivered = render(filterFor(ownOrders(), service), "INSERT", image(BOB_ID, "bob")).orElseThrow();

        assertThat(delivered).containsEntry("secret", "s3cret").containsEntry("status", "open").doesNotContainKey("undeclared");
    }

    @Test
    void aRuleThatNeedsAClaimTheCallerLacksMatchesNothing() {
        assertThat(render(filterFor(ownOrders(), caller(null)), "INSERT", image(ALICE_ID, "alice"))).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
