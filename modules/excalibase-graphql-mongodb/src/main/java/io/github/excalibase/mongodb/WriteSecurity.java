package io.github.excalibase.mongodb;

import io.github.excalibase.rls.ClaimShape;
import io.github.excalibase.rls.Operation;
import io.github.excalibase.rls.Policy;
import io.github.excalibase.rls.ResourceMatcher;
import io.github.excalibase.rls.RowMatcher;
import io.github.excalibase.rls.UserContext;
import io.github.excalibase.rls.VariableResolver;

import io.github.excalibase.security.Principal;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides what one caller may write. The grant says which operations and columns exist for the role, the checks
 * judge the document a write would leave behind, and the service role skips both: it may write every declared
 * field of every declared collection, nothing else.
 *
 * <p>A caller whose roles match more than one grant of the same operation gets none of them: two grants could
 * disagree on columns or presets, and picking one would be a guess.
 */
final class WriteSecurity {

    private final List<WriteGrant> grants;
    private final RowMatcher insertChecks;
    private final RowMatcher updateChecks;
    private final WriteRules rules;

    WriteSecurity(Catalog catalog, WriteRules rules) {
        this.grants = rules.grants();
        this.rules = rules;
        RowSecurity.validateAll(catalog, rules.insertChecks());
        RowSecurity.validateAll(catalog, rules.updateChecks());
        this.insertChecks = new RowMatcher(rules.insertChecks());
        this.updateChecks = new RowMatcher(rules.updateChecks());
    }

    /** The grant the caller holds for the operation, or empty: a caller without one has no such mutation at all. */
    Optional<WriteGrant> grant(CollectionDef def, UserContext caller, Operation operation) {
        if (caller.bypassesPermissions()) {
            return Optional.of(everything(def, operation));
        }
        Set<String> roles = caller.roles() == null ? Set.of() : caller.roles();
        List<WriteGrant> matching = grants.stream()
                .filter(grant -> grant.collection().equals(def.name()) && grant.operation() == operation
                        && roles.contains(grant.role()))
                .toList();
        return matching.size() == 1 ? Optional.of(matching.getFirst()) : Optional.empty();
    }

    private static WriteGrant everything(CollectionDef def, Operation operation) {
        Set<String> columns = new LinkedHashSet<>(def.fields().keySet());
        if (operation == Operation.INSERT) {
            columns.add(CollectionDef.ID_FIELD);
        }
        return new WriteGrant(def.name(), "service", operation, columns, Map.of());
    }

    /** The values the grant's presets fill in, typed as the field stores them. */
    Map<String, Object> presets(CollectionDef def, WriteGrant grant, UserContext caller) {
        VariableResolver resolver = new VariableResolver(caller);
        Map<String, Object> values = new LinkedHashMap<>();
        grant.presets().forEach((field, text) -> {
            FieldKind kind = def.kindOf(field);
            Object resolved = RowSecurity.claimed(text, () -> resolver.resolve(text, kind.ruleType()));
            values.put(field, preset(kind, field, text, ClaimShape.isOneValue(resolved) ? resolved : Principal.text(resolved)));
        });
        return values;
    }

    /** A claim that cannot be the declared type is the server's problem: the caller cannot fix it. */
    private static Object preset(FieldKind kind, String field, String text, Object resolved) {
        try {
            return ValueCodec.toBson(kind, resolved, field);
        } catch (RequestException e) {
            if (RowSecurity.isClaim(text)) {
                throw RowSecurity.invalidClaim(text);
            }
            throw new IllegalStateException("A claim cannot be applied to the preset on \"" + field + "\": " + e.getMessage(), e);
        }
    }

    private static List<Policy> checksOf(List<Policy> checks, CollectionDef def, UserContext caller) {
        return checks.stream().filter(check -> ResourceMatcher.matches(check.resource(), def.name())
                && check.assignments().stream().anyMatch(a -> caller.roles().contains(a.targetId()))).toList();
    }

    boolean insertAllowed(CollectionDef def, UserContext caller, Map<String, Object> image) {
        if (!caller.bypassesPermissions()) {
            RowSecurity.warnShapes(checksOf(rules.insertChecks(), def, caller), new VariableResolver(caller));
        }
        return caller.bypassesPermissions() || insertChecks.matches(def.name(), image, caller, Operation.INSERT);
    }

    boolean updateAllowed(CollectionDef def, UserContext caller, Map<String, Object> image) {
        if (!caller.bypassesPermissions()) {
            RowSecurity.warnShapes(checksOf(rules.updateChecks(), def, caller), new VariableResolver(caller));
        }
        return caller.bypassesPermissions() || updateChecks.matches(def.name(), image, caller, Operation.UPDATE);
    }
}
