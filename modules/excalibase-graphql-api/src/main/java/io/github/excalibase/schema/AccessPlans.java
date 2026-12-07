package io.github.excalibase.schema;

import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.access.ChangeFilter;
import io.github.excalibase.access.ProbeRunner;
import io.github.excalibase.cdc.TableRef;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.security.Principal;

import io.micronaut.core.propagation.MutablePropagatedContext;
import java.util.Optional;
import java.util.Set;

/**
 * Where the request filter and the realtime handlers get a role's access plan. They see the plan and
 * what comes from it, never the permission source.
 */
public interface AccessPlans {

    /**
     * The plan of the request's project (from its path) for the role {@code principal} runs as. The engine it
     * resolves is put on {@code request}'s context, so the handler is served that same engine on whatever thread
     * it runs, and nothing outlives the request.
     */
    AccessPlan planFor(Principal principal, MutablePropagatedContext request);

    /**
     * As {@link #planFor}, for a role of {@code draft}, a permission document that is not the one served: the engine
     * is built from it for this request alone and nothing is cached or kept.
     *
     * @throws SurfaceNotServedException the database is one that enforces permissions in its own engine
     */
    AccessPlan planForDraft(Principal principal, DocumentValidation.Draft draft, MutablePropagatedContext request);

    /**
     * The roles a viewer may be shown the project as: {@code anon} and each role the permission document names,
     * sorted, never {@code service}.
     *
     * @throws io.github.excalibase.permissions.PermissionsUnavailableException the document cannot be read
     */
    Set<String> viewableRoles(String projectId);

    /**
     * What a realtime subscription on {@code subscriptionKey} ({@code schema_table}, or a bare table in
     * the project's default schema) may deliver, or empty when the role cannot select that table.
     */
    Optional<RealtimeAccess> realtime(String orgSlug, String projectId, Principal principal, String subscriptionKey);

    /**
     * True when the database is a document database: a subscription names its collection exactly as declared, where a
     * SQL table is named by the snake_case of its GraphQL field.
     */
    default boolean documentMode() {
        return false;
    }

    /**
     * True when {@code projectId} is served as documents: the configured database is a document database, or in a
     * multi-tenant engine this project's own record names one. Its subscription names its collection exactly as declared.
     */
    default boolean documentProject(String projectId) {
        return documentMode();
    }

    /**
     * @param table the table key changes are judged against
     * @param view  the role's view of the schema, whose column types shape what is delivered
     * @param documents true when the subscription follows a collection's documents, false for a table's rows
     */
    record RealtimeAccess(String table, ChangeFilter filter, ProbeRunner probes, SchemaInfo view,
                          long permissionsVersion, boolean documents) {

        /**
         * The (schema, table) pair behind {@link #table}. The role's view knows each table's schema, which is how a
         * dotted schema and a dotted table that join alike stay apart; with no schema on record the first dot splits.
         */
        public TableRef tableRef() {
            String schema = view == null ? null : view.getTableSchema(table);
            if (schema != null && table.startsWith(schema + ".")) {
                return new TableRef(schema, table.substring(schema.length() + 1));
            }
            return TableRef.parse(table);
        }
    }
}
