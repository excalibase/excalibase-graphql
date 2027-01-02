package io.github.excalibase.postgres;

import graphql.language.Argument;
import graphql.language.Field;
import graphql.language.ObjectValue;
import io.github.excalibase.compiler.ForeignWrites;
import io.github.excalibase.compiler.IntArguments;
import io.github.excalibase.compiler.MutationBuilder;
import io.github.excalibase.compiler.MutationSequence;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.security.RlsOp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.github.excalibase.compiler.SqlKeywords.*;
import static io.github.excalibase.schema.GraphqlConstants.*;

/**
 * {@code update…Collection} and {@code deleteFrom…Collection}: up to {@code atMost} rows picked by a filter.
 * The picked rows are locked, so one another request is changing is waited for and judged as it then is.
 * A table with a primary key is picked by it in one statement; one without takes a locking statement first.
 * A view, and a table whose rows the database login may not lock before a delete, pick by tableoid and ctid
 * unlocked; a view has no tableoid, so one that shows a ctid column refuses the write.
 */
final class PostgresCollectionWrites {

    /** An update takes the lock the UPDATE itself takes, so inserting a row that references this one is not held up. */
    private static final String UPDATE_LOCK = " FOR NO KEY UPDATE";
    private static final String DELETE_LOCK = " FOR UPDATE";

    private final MutationBuilder shared;
    private final Map<String, Object> params;
    private final Map<String, Object> variables;

    PostgresCollectionWrites(MutationBuilder shared, Map<String, Object> params, Map<String, Object> variables) {
        this.shared = shared;
        this.params = params;
        this.variables = variables;
    }

    /** The field's write; empty when the field is no Collection write. */
    Optional<MutationSequence.Step> compile(Field field, String fieldName) {
        if (!fieldName.endsWith(COLLECTION_SUFFIX)) return Optional.empty();
        boolean update = fieldName.startsWith(UPDATE_PREFIX);
        String prefix = update ? UPDATE_PREFIX : DELETE_FROM_PREFIX;
        if (!fieldName.startsWith(prefix)) return Optional.empty();
        String table = shared.resolveMutationTable(
                fieldName.substring(prefix.length(), fieldName.length() - COLLECTION_SUFFIX.length()), fieldName);
        if (table == null) return Optional.empty();
        String responseKey = field.getAlias() != null ? field.getAlias() : fieldName;
        return Optional.ofNullable(update ? update(field, table, responseKey) : delete(field, table, responseKey));
    }

    private MutationSequence.Step update(Field field, String table, String responseKey) {
        Argument set = shared.findArg(field, ARG_SET);
        if (set == null) return null;
        MutationBuilder.UpdateParts parts = shared.updateParts(field, table,
                shared.extractObjectFields(set.getValue(), variables), P_UC_SET, params, true);
        Pick pick = pick(field, table, RlsOp.UPDATE, P_UC_AT_MOST);
        return step(responseKey, pick, !shared.schemaInfo().isView(table), UPDATE_LOCK, where -> {
            String sql = shared.dialect().cteUpdate(parts.alias(), shared.qualifiedTable(table),
                    joinCols(parts.setClauses()), where + places(table, parts.alias()), parts.objectSql());
            return PostgresMutationCompiler.guardedResult(sql, parts.alias(), table,
                    List.of(new WriteChecks.WrittenRows(parts.alias(), table, List.of(RlsOp.UPDATE))), params, shared);
        });
    }

    private MutationSequence.Step delete(Field field, String table, String responseKey) {
        String alias = shared.dialect().randAlias();
        String objectSql = shared.queryBuilder().buildObject(field.getSelectionSet(), table, alias, params);
        Pick pick = pick(field, table, RlsOp.DELETE, P_DC_AT_MOST);
        SchemaInfo schema = shared.schemaInfo();
        boolean locks = !schema.isView(table) && schema.locksBeforeDelete(table);
        return step(responseKey, pick, locks, DELETE_LOCK,
                where -> shared.dialect().cteDelete(alias, shared.qualifiedTable(table), where + places(table, alias), objectSql));
    }

    private String places(String table, String ref) {
        return ForeignWrites.guard(shared.schemaInfo(), table, shared.qualifiedTable(table), ref, params);
    }

    /** The rows asked for: of which table, under which condition, at most how many. */
    private record Pick(String table, String inner, String filter, String limitParam) {
    }

    /** The statement writing the rows a {@code WHERE} names. */
    @FunctionalInterface
    private interface Write {
        String sql(String where);
    }

    private MutationSequence.Step step(String responseKey, Pick pick, boolean locks, String lock, Write write) {
        String table = shared.qualifiedTable(pick.table());
        if (!locks) {
            return statement(responseKey,
                    write.sql(ctidSubquery(table, pick.inner(), pick.filter(), pick.limitParam())));
        }
        SchemaInfo schema = shared.schemaInfo();
        if (schema.hasPrimaryKey(pick.table())) {
            List<String> keys = schema.getPrimaryKeys(pick.table()).stream()
                    .map(shared.dialect()::quoteIdentifier).toList();
            return statement(responseKey, write.sql(
                    lockedKeySubquery(keys, table, pick.inner(), pick.filter(), pick.limitParam(), lock)));
        }
        String rows = namedParam(P_LOCKED_ROWS, params.size());
        params.put(rows, null);
        return new MutationSequence.LockedWrite(responseKey,
                lockRowPlaces(table, pick.inner(), pick.filter(), pick.limitParam(), lock), rows,
                write.sql(lockedPlaces(rows)));
    }

    private static MutationSequence.Step statement(String responseKey, String sql) {
        return new MutationSequence.Statement(responseKey, sql);
    }

    private Pick pick(Field field, String table, RlsOp op, String limitPrefix) {
        String inner = shared.dialect().quoteIdentifier(INNER_ALIAS);
        List<String> conditions = new ArrayList<>();
        Argument filterArg = shared.findArg(field, ARG_FILTER);
        ObjectValue filter = filterArg == null ? null : shared.filterBuilder().whereObject(filterArg, op);
        if (filter != null) {
            shared.filterBuilder().buildFilterConditions(filter, inner, params, conditions, table, op);
        }
        // The permission filter applies to bulk-by-filter mutations too, on the inner alias.
        shared.filterBuilder().appendRlsConditions(conditions, table, inner, params, op);
        int atMost = atMost(field);
        String limitParam = namedParam(limitPrefix, params.size());
        params.put(limitParam, atMost);
        return new Pick(table, inner, conditions.isEmpty() ? "" : WHERE + String.join(AND, conditions), limitParam);
    }

    private int atMost(Field field) {
        Argument argument = shared.findArg(field, ARG_AT_MOST);
        if (argument == null) return 1;
        Integer atMost = IntArguments.read(ARG_AT_MOST,
                MutationBuilder.extractValue(argument.getValue(), variables));
        return atMost != null ? atMost : 1;
    }
}
