package io.github.excalibase.rls;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public class VariableResolver {

    private final UserContext context;
    private final Instant nowSnapshot;
    private final LocalDate todaySnapshot;

    public VariableResolver(UserContext context) {
        this.context = context;
        this.nowSnapshot = Instant.now();
        this.todaySnapshot = LocalDate.now(ZoneOffset.UTC);
    }

    public Object resolve(String value, FieldType fieldType) {
        if (value == null) return null;
        if (isVariable(value)) return resolveVariable(unwrap(value), fieldType);
        return cast(value, fieldType);
    }

    /** What a comparison with one value takes: a claim that is a list or an object is unknown, as SQL NULL is. */
    public Object resolveOne(String value, FieldType fieldType) {
        Object resolved = resolve(value, fieldType);
        if (ClaimShape.isOneValue(resolved)) return resolved;
        return null;
    }

    /** True when {@code value} names a claim that is an object or a list. */
    public boolean misshapen(String value) {
        return !ClaimShape.isOneValue(context.resolveVariable(unwrap(value)));
    }

    public Collection<Object> resolveList(String value, FieldType fieldType) {
        if (value == null) return List.of();
        if (isVariable(value)) {
            Object resolved = resolveVariable(unwrap(value), fieldType);
            if (resolved instanceof Collection<?> col) {
                List<Object> out = new ArrayList<>(col.size());
                for (Object o : col) out.add(ClaimShape.isOneValue(o) ? o : null);
                return out;
            }
            // An unset identity is SQL NULL: IN (NULL) never matches, it must not throw.
            return Collections.singletonList(ClaimShape.isOneValue(resolved) ? resolved : null);
        }
        return Arrays.stream(value.split(","))
            .map(String::trim)
            .map(v -> cast(v, fieldType))
            .toList();
    }

    private static boolean isVariable(String value) {
        return value.startsWith("{{") && value.endsWith("}}");
    }

    private static String unwrap(String value) {
        return value.substring(2, value.length() - 2).trim();
    }

    private Object resolveVariable(String name, FieldType fieldType) {
        return switch (name) {
            case "currentUserId" -> identityValue(context.userId(), fieldType);
            case "currentTenantId" -> identityValue(context.tenantId(), fieldType);
            case "currentUserRoles" -> context.roles();
            case "currentUserGroupIds" -> context.groupIds();
            case "now" -> nowSnapshot;
            case "today" -> todaySnapshot;
            default -> {
                if (name.startsWith("daysAgo:")) {
                    int days = Integer.parseInt(name.substring("daysAgo:".length()));
                    yield nowSnapshot.minus(days, ChronoUnit.DAYS);
                }
                // Arbitrary session/JWT claim exposed by the UserContext (e.g.
                // {{region}}, {{plan}}). A string claim is cast to the rule's
                // declared field type so it binds correctly in SQL; already-typed
                // claims (Number/Boolean from JSON) pass through unchanged, except
                // that a number for a true/false field reads as its text does (1 is true).
                Object custom = context.resolveVariable(name);
                if (custom instanceof Number number && fieldType == FieldType.BOOLEAN) yield cast(number.toString(), fieldType);
                if (custom != null) yield custom instanceof String s ? cast(s, fieldType) : custom;
                throw new IllegalArgumentException("Unknown variable: {{" + name + "}}");
            }
        };
    }

    /**
     * Identity claims (userId/tenantId) bind per the rule's declared fieldType,
     * so a UUID schema keeps UUID typing while string/integer ids work too.
     */
    private static Object identityValue(String raw, FieldType fieldType) {
        return raw == null ? null : cast(raw, fieldType);
    }

    private static Object cast(String value, FieldType fieldType) {
        return switch (fieldType) {
            case STRING -> value;
            case UUID -> UUID.fromString(value);
            case INTEGER -> Integer.parseInt(value);
            case LONG -> Long.parseLong(value);
            case BOOLEAN -> BooleanWords.parse(value);
            case DOUBLE -> Double.parseDouble(value);
            case DECIMAL -> new BigDecimal(value);
            case DATE -> LocalDate.parse(value);
            case DATETIME -> parseDatetime(value);
        };
    }

    private static Instant parseDatetime(String s) {
        // Accept both ISO_INSTANT (Instant.toString → "...Z") and naive
        // LocalDateTime ("yyyy-MM-ddTHH:mm:ss[.fff]"); coerce to Instant.
        try {
            return Instant.parse(s);
        } catch (java.time.format.DateTimeParseException _) {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        }
    }
}
