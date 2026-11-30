package io.github.excalibase.mongodb;

import io.github.excalibase.permissions.BoolExp;
import io.github.excalibase.permissions.BoolExp.ColumnCompare;
import io.github.excalibase.permissions.ColumnSet;
import io.github.excalibase.permissions.ComparisonOperator;
import io.github.excalibase.permissions.DeletePermission;
import io.github.excalibase.permissions.Literal;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PresetValue;
import io.github.excalibase.permissions.SessionVariable;
import io.github.excalibase.permissions.TablePermissions;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.PolicyEffect;
import io.github.excalibase.rls.Rule;
import io.github.excalibase.rls.RuleOperator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.github.excalibase.mongodb.WriteDocuments.document;
import static io.github.excalibase.mongodb.WriteDocuments.insert;
import static io.github.excalibase.mongodb.WriteDocuments.ownedByCaller;
import static io.github.excalibase.mongodb.WriteDocuments.select;
import static io.github.excalibase.mongodb.WriteDocuments.table;
import static io.github.excalibase.mongodb.WriteDocuments.update;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What an insert, update or delete permission becomes, and which ones are refused when the document loads. */
class PermissionTranslatorWriteTest {

    private static final String DB = "app";
    private static final String USER = "user";
    private static final String OWNER_VARIABLE = "x-excalibase-user-id";
    private static final String STATUS = "status";
    private static final String TOTAL = "total";

    private static PermissionTranslator.Translation translate(TablePermissions... tables) {
        return PermissionTranslator.translate(document(tables), DB, Fixtures.catalog());
    }

    private static WriteGrant grant(PermissionTranslator.Translation translation, Operation operation) {
        return translation.writes().grants().stream().filter(grant -> grant.operation() == operation).findFirst().orElseThrow();
    }

    private static Map<String, PresetValue> presets(String field, PresetValue value) {
        return Map.of(field, value);
    }

    private static void refused(TablePermissions permission, String reason) {
        assertThatThrownBy(() -> translate(permission)).isInstanceOf(IllegalStateException.class).hasMessageContaining(reason);
    }

    @Test
    void anInsertBecomesAGrantWithItsColumnsAndPresets() {
        var permission = table(DB, USER, select(BoolExp.TRUE),
                insert(BoolExp.TRUE, ColumnSet.of(List.of(WriteDocuments.OWNER, STATUS)),
                        presets(TOTAL, new Literal(7L))), null, null);

        WriteGrant grant = grant(translate(permission), Operation.INSERT);

        assertThat(grant.collection()).isEqualTo("orders");
        assertThat(grant.role()).isEqualTo(USER);
        assertThat(grant.columns()).containsExactlyInAnyOrder(WriteDocuments.OWNER, STATUS);
        assertThat(grant.presets()).containsExactly(Map.entry(TOTAL, "7"));
    }

    @Test
    void aStarMeansEveryDeclaredFieldAndTheIdOnInsertButNeverOnUpdate() {
        var permission = table(DB, USER, select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.ALL, Map.of()),
                update(BoolExp.TRUE, BoolExp.TRUE, ColumnSet.ALL, Map.of()), null);
        var translation = translate(permission);

        assertThat(grant(translation, Operation.INSERT).columns()).contains("id", WriteDocuments.OWNER, "secret");
        assertThat(grant(translation, Operation.UPDATE).columns()).contains(WriteDocuments.OWNER, "secret").doesNotContain("id");
    }

    @Test
    void aSessionVariablePresetBecomesAClaim() {
        var permission = table(DB, USER, select(BoolExp.TRUE),
                insert(BoolExp.TRUE, ColumnSet.ALL, presets(WriteDocuments.OWNER, new SessionVariable(OWNER_VARIABLE))), null, null);

        assertThat(grant(translate(permission), Operation.INSERT).presets())
                .containsExactly(Map.entry(WriteDocuments.OWNER, "{{" + OWNER_VARIABLE + "}}"));
    }

    @Test
    void theInsertCheckAndTheUpdateCheckAreKeptApartFromTheRowFilters() {
        var permission = table(DB, USER, select(ownedByCaller()),
                insert(ownedByCaller(), ColumnSet.ALL, Map.of()),
                update(ownedByCaller(), new ColumnCompare(STATUS, ComparisonOperator.NEQ, new Literal("shipped")),
                        ColumnSet.ALL, Map.of()),
                new DeletePermission(ownedByCaller()));

        var translation = translate(permission);

        assertThat(translation.writes().insertChecks()).singleElement().satisfies(check -> {
            assertThat(check.operations()).containsExactly(Operation.INSERT);
            assertThat(check.rules()).extracting(Rule::field).containsExactly(WriteDocuments.OWNER);
        });
        assertThat(translation.writes().updateChecks()).singleElement().satisfies(check -> {
            assertThat(check.operations()).containsExactly(Operation.UPDATE);
            assertThat(check.rules()).extracting(Rule::operator).containsExactly(RuleOperator.NEQ);
        });
        assertThat(translation.policies()).extracting(Policy::operations)
                .contains(Set.of(Operation.SELECT), Set.of(Operation.UPDATE), Set.of(Operation.DELETE))
                .doesNotContain(Set.of(Operation.INSERT));
        assertThat(translation.policies()).allMatch(policy -> policy.effect() == PolicyEffect.ALLOW);
    }

    @Test
    void anUpdateFilterThatMatchesNothingIsStillAPolicyThatMatchesNothing() {
        var permission = table(DB, USER, select(BoolExp.TRUE),
                null, update(new BoolExp.Or(List.of()), BoolExp.TRUE, ColumnSet.ALL, Map.of()), null);

        var translation = translate(permission);

        assertThat(translation.policies()).filteredOn(policy -> policy.appliesTo(Operation.UPDATE)).singleElement()
                .satisfies(policy -> assertThat(policy.rules()).extracting(Rule::operator)
                        .containsExactly(RuleOperator.IS_NULL, RuleOperator.IS_NOT_NULL));
    }

    @Test
    void aDeleteIsAGrantWithNoColumns() {
        var permission = table(DB, USER, select(BoolExp.TRUE), null, null, new DeletePermission(BoolExp.TRUE));

        WriteGrant grant = grant(translate(permission), Operation.DELETE);

        assertThat(grant.columns()).isEmpty();
        assertThat(grant.presets()).isEmpty();
    }

    @Test
    void aNotInACheckIsRefusedLikeOneInAFilter() {
        refused(table(DB, USER, select(BoolExp.TRUE), insert(new BoolExp.Not(ownedByCaller()), ColumnSet.ALL, Map.of()), null, null),
                "_not");
        refused(table(DB, USER, select(BoolExp.TRUE), null,
                update(BoolExp.TRUE, new BoolExp.Not(ownedByCaller()), ColumnSet.ALL, Map.of()), null), "_not");
        refused(table(DB, USER, select(BoolExp.TRUE), null, null, new DeletePermission(new BoolExp.Not(ownedByCaller()))), "_not");
    }

    @Test
    void aColumnTheCollectionDoesNotDeclareIsRefused() {
        refused(table(DB, USER, select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.of(List.of("nope")), Map.of()), null, null),
                "not declared");
    }

    @Test
    void theIdOfAStoredDocumentCannotBeAnUpdateColumn() {
        refused(table(DB, USER, select(BoolExp.TRUE), null,
                update(BoolExp.TRUE, BoolExp.TRUE, ColumnSet.of(List.of("id", STATUS)), Map.of()), null), "cannot be updated");
    }

    @Test
    void aPresetOnTheIdOrAnUndeclaredFieldIsRefused() {
        refused(table(DB, USER, select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.ALL, presets("id", new Literal("x"))), null, null),
                "preset");
        refused(table(DB, USER, select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.ALL, presets("nope", new Literal("x"))), null, null),
                "preset");
    }

    @Test
    void aPresetOfTheWrongTypeOrThatLooksLikeAClaimIsRefused() {
        refused(table(DB, USER, select(BoolExp.TRUE), insert(BoolExp.TRUE, ColumnSet.ALL, presets(TOTAL, new Literal("seven"))), null, null),
                "not a INT");
        refused(table(DB, USER, select(BoolExp.TRUE),
                insert(BoolExp.TRUE, ColumnSet.ALL, presets(STATUS, new Literal("{{currentUserId}}"))), null, null), "claim");
        refused(table(DB, USER, select(BoolExp.TRUE),
                insert(BoolExp.TRUE, ColumnSet.ALL, presets("placedAt", new Literal("not a date"))), null, null), "not a valid");
    }

    @Test
    void aWriteOnACollectionThatIsNotDeclaredIsRefused() {
        var other = new TablePermissions(DB + ".ghosts", USER, Optional.empty(),
                Optional.of(insert(BoolExp.TRUE, ColumnSet.ALL, Map.of())), Optional.empty(),
                Optional.empty());

        assertThatThrownBy(() -> translate(other)).isInstanceOf(IllegalStateException.class).hasMessageContaining("ghosts");
    }

    @Test
    void aDocumentWithNoWritesHasNoGrantsAndNoChecks() {
        var translation = translate(table(DB, USER, select(BoolExp.TRUE), null, null, null));

        assertThat(translation.writes().grants()).isEmpty();
        assertThat(translation.writes().insertChecks()).isEmpty();
        assertThat(translation.writes().updateChecks()).isEmpty();
    }

    @Test
    void aPermissionSetIsTheOnlySourceOfGrants() {
        PermissionSet empty = document();

        assertThat(PermissionTranslator.translate(empty, DB, Fixtures.catalog()).writes().grants()).isEmpty();
    }
}
