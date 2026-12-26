package io.github.excalibase.document;

import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.RequestDatabase;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.config.datasource.TenantTrust;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.SchemaUnavailableException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.PermissionErrors;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;
import io.github.excalibase.spi.DocumentCollection;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import io.github.excalibase.spi.QueryEngineFactory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The document projects of a multi-tenant engine: a project whose vault record names a document database is answered
 * here, from its own engine, and every other project stays SQL's. Each request is answered for exactly the project its
 * filters checked, from the record they decided it on. Refusals are fixed answers naming no host, login or other project.
 */
@Singleton
@Requires(property = "app.security.multi-tenant.provisioning-url", pattern = ".+")
public class TenantDocumentGateway implements DocumentGateway, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TenantDocumentGateway.class);
    private static final String PROJECT_UNAVAILABLE = "project_unavailable";
    // The types the single-project DocumentEngines serves; matching its condition keeps the two beans apart.
    private static final Pattern ONE_PROJECT_TYPES = Pattern.compile("(?i)mongodb|documentdb");

    private final DynamicDataSourceManager databases;
    private final TenantDocumentEngines engines;

    @Inject
    public TenantDocumentGateway(DynamicDataSourceManager databases, @Nullable PermissionProvider permissions,
                                 @Value("${app.mongodb.max-time-ms:5000}") long maxTimeMs,
                                 @Value("${app.max-rows:30}") int maxRows,
                                 @Value("${app.max-answer-bytes:8388608}") long maxAnswerBytes,
                                 @Value("${app.database-type:postgres}") String databaseType) {
        this(databases, permissions, QueryEngineFactory::create, TenantTrust::sslContext,
                new TenantDocumentEngines.Limits(maxTimeMs, maxRows, maxAnswerBytes), databaseType);
    }

    /** @param databaseType {@code app.database-type}: a document type means one project's deployment, refused here */
    TenantDocumentGateway(DynamicDataSourceManager databases, PermissionProvider permissions,
                          TenantDocumentEngines.EngineBuilder builder, Function<String, SSLContext> trust,
                          TenantDocumentEngines.Limits limits, String databaseType) {
        if (QueryEngineFactory.serves(databaseType) || ONE_PROJECT_TYPES.matcher(String.valueOf(databaseType).strip()).matches()) {
            throw new IllegalStateException("APP_DATABASE_TYPE=" + databaseType + " serves one project and cannot be "
                    + "combined with app.security.multi-tenant.provisioning-url: document databases are per-project "
                    + "there, named by each project's vault record");
        }
        this.databases = databases;
        this.engines = new TenantDocumentEngines(databases, sourced(permissions), builder, trust, limits,
                databases.retireGrace());
    }

    /** Without a permission source no document project is served: there is no open mode. */
    private static PermissionProvider sourced(PermissionProvider permissions) {
        if (permissions != null && permissions.configured()) {
            return permissions;
        }
        return new PermissionProvider() {
            @Override
            public PermissionSet permissionsFor(String projectId) {
                throw new PermissionsUnavailableException("Documents are served only under a permission document");
            }

            @Override
            public void evict(String projectId) {
                // nothing is held
            }
        };
    }

    /**
     * True for a document project, false for a SQL one. A project whose record cannot be read now is answered here too,
     * with the refusal in fixed words, rather than sent on to SQL to fail there.
     */
    @Override
    public boolean serves(String project) {
        try {
            return databaseOf(project).isDocument();
        } catch (RuntimeException _) {
            return true;
        }
    }

    /** The record the request was decided on; a lookup only when no filter decided it (authentication off). */
    private TenantDatabase databaseOf(String project) {
        return RequestDatabase.decided(project).orElseGet(() -> databases.getDatabase(null, project));
    }

    private QueryEngine engineFor(String project) {
        return engines.engineFor(project, RequestDatabase.decided(project).orElse(null));
    }

    @Override
    public Map<String, Object> execute(String project, String query, Map<String, Object> variables, Principal principal) {
        return engineFor(project).execute(query, variables, caller(principal, project));
    }

    @Override
    public DocumentRestResponse handle(String project, DocumentRestRequest request, Principal principal) {
        return answer(project, principal, (engine, caller) -> engine.rest(request, caller));
    }

    @Override
    public DocumentRestResponse openApi(String project, Principal principal) {
        return answer(project, principal, (engine, caller) -> new DocumentRestResponse(200, engine.openApi(caller)));
    }

    /** @throws SurfaceNotServedException {@code project} is a SQL project */
    @Override
    public String database(String project) {
        TenantDatabase database = databaseOf(project);
        if (!database.isDocument()) {
            throw new SurfaceNotServedException("Documents are not served for a " + database.engine().type() + " database");
        }
        return database.document().database();
    }

    /**
     * What {@code principal} may receive of the changes to {@code collection} of this project, from its own engine.
     * Realtime has a source only for DocumentDB (its tables, through the watcher).
     *
     * @throws SurfaceNotServedException the project is a SQL project, or its document engine has no change source
     */
    public Optional<DocumentEngines.Changes> changes(String project, String collection, Principal principal) {
        TenantDatabase database = databaseOf(project);
        if (!database.isDocument() || !"documentdb".equalsIgnoreCase(database.engine().type())) {
            throw new SurfaceNotServedException("Realtime is not served for a " + database.engine().type() + " database");
        }
        return engines.changes(project, RequestDatabase.decided(project).orElse(null), collection, caller(principal, project));
    }

    @Override
    public List<DocumentCollection> collections(String project) {
        return engineFor(project).collections();
    }

    @FunctionalInterface
    private interface RestCall {
        DocumentRestResponse run(QueryEngine engine, RequestCaller caller);
    }

    private DocumentRestResponse answer(String project, Principal principal, RestCall call) {
        QueryEngine engine;
        try {
            engine = engineFor(project);
        } catch (UnknownProjectException _) {
            return refusal(404, "project_not_found", "Project not found");
        } catch (ProjectPausedException e) {
            DocumentRestResponse shut = refusal(503, e.error().code(), e.error().message());
            var retry = e.error().retryAfterSeconds();
            return new DocumentRestResponse(shut.status(), shut.body(), retry.isPresent() ? retry.getAsInt() : null);
        } catch (PermissionsUnavailableException e) {
            log.warn("document_permissions_unavailable tenant={}: {}", project, e.getMessage());
            return refusal(503, PermissionsUnavailableException.CODE, "Permissions unavailable");
        } catch (SurfaceNotServedException _) {
            return refusal(501, SurfaceNotServedException.CODE, "Not served for this project's database");
        } catch (VaultCredentialException | SchemaUnavailableException e) {
            log.warn("document_project_unavailable tenant={}: {}", project, e.getMessage());
            return refusal(503, PROJECT_UNAVAILABLE, "Project unavailable");
        }
        return call.run(engine, caller(principal, project));
    }

    private static RequestCaller caller(Principal principal, String project) {
        return new RequestCaller(principal == null ? Principal.anonymous() : principal, project);
    }

    private static DocumentRestResponse refusal(int status, String code, String message) {
        return new DocumentRestResponse(status, PermissionErrors.restBody(code, message));
    }

    @PreDestroy
    @Override
    public void close() {
        engines.close();
    }
}
