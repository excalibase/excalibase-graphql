package io.github.excalibase.document;

import io.github.excalibase.metadata.DocumentCollections;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.security.PermissionErrors;
import io.github.excalibase.spi.DocumentCollection;
import io.github.excalibase.spi.DocumentRestRequest;
import io.github.excalibase.spi.DocumentRestResponse;
import io.github.excalibase.spi.QueryEngine;
import io.github.excalibase.spi.QueryEngineFactory;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The engine of a document database (MongoDB, DocumentDB), built from the permission document the project is served
 * under. A new document version builds a new engine and closes the old one, so a rule change takes effect on the
 * next request and a rule that cannot be enforced is refused, never skipped. Every role is judged by the document;
 * the service role (a verified secret-key token, nothing else) is the one the engine does not judge, and it still
 * reaches only the declared collections and fields. The engine serves its own project only; a request for another
 * one is refused.
 */
@Context
@Requires(property = "app.database-type", pattern = "(?i)mongodb|documentdb")
public class DocumentEngines implements DocumentGateway, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DocumentEngines.class);
    private static final String REFUSED_LOG = "document_permissions_refused: {}";
    private static final Duration RETIRE_GRACE = Duration.ofSeconds(90);

    private record Built(long version, QueryEngine engine) {
    }

    private final String databaseType;
    private final Map<String, Object> connection;
    private final PermissionProvider permissions;
    private final String projectId;
    private final String database;
    private final AtomicReference<Built> current = new AtomicReference<>();
    private final Duration grace;
    private final Set<QueryEngine> retiring = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService closer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "document-engine-closer");
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    public DocumentEngines(@Value("${app.database-type}") String databaseType,
                           @Value("${app.mongodb.uri:}") String uri,
                           @Value("${app.mongodb.database:}") String database,
                           @Value("${app.mongodb.collections-file:}") String collectionsFile,
                           @Value("${app.mongodb.max-time-ms:5000}") long maxTimeMs,
                           @Value("${app.max-rows:30}") int maxRows,
                           @Value("${app.project-id:}") String projectId,
                           @Nullable PermissionProvider permissions) {
        this(databaseType, uri, database, collectionsFile, maxTimeMs, maxRows, projectId, permissions, RETIRE_GRACE);
    }

    /** @param grace how long a replaced engine keeps serving the requests already running on it */
    DocumentEngines(String databaseType, String uri, String database, String collectionsFile, long maxTimeMs,
                    int maxRows, String projectId, PermissionProvider permissions, Duration grace) {
        if (permissions == null || !permissions.configured()) {
            throw new IllegalStateException("A " + databaseType + " database is served only under a permission document: "
                    + "set app.security.jwt-enabled and a metadata source (METADATA_SOURCE), there is no open mode");
        }
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalStateException("A " + databaseType + " database needs app.project-id (APP_PROJECT_ID)");
        }
        this.databaseType = databaseType;
        this.permissions = permissions;
        this.projectId = projectId;
        this.database = database;
        Map<String, Object> settings = new HashMap<>();
        settings.put("uri", uri);
        settings.put("database", database);
        settings.put("collections", DocumentCollections.read(collectionsFile));
        settings.put("maxTimeMs", maxTimeMs);
        settings.put("maxRows", (long) maxRows);
        this.connection = Map.copyOf(settings);
        this.grace = grace;
    }

    /** Builds the engine for the document now served, so an invalid document stops the start rather than the first request. */
    @PostConstruct
    void start() {
        try {
            if (!engineFor(projectId).healthy()) {
                log.warn("document_database_unreachable: the database does not answer a ping; /health reports it down");
            }
        } catch (PermissionsUnavailableException _) {
            log.warn("document_permissions_not_loaded_yet: the first request builds the engine");
        }
    }

    /**
     * Answers one GraphQL request as {@code principal} on this deployment's own project.
     *
     * @throws UnknownProjectException {@code project} is not the project this deployment serves
     * @throws PermissionsUnavailableException the document cannot be read, or holds a rule that cannot be enforced
     */
    @Override
    public Map<String, Object> execute(String project, String query, Map<String, Object> variables, Principal principal) {
        if (!projectId.equals(project)) {
            throw new UnknownProjectException(String.valueOf(project));
        }
        QueryEngine engine;
        try {
            engine = engineFor(projectId);
        } catch (IllegalStateException refused) {
            log.error(REFUSED_LOG, refused.getMessage());
            throw new PermissionsUnavailableException("The permission document cannot be enforced", refused);
        }
        return engine.execute(query, variables, new RequestCaller(principal, projectId));
    }

    /**
     * Answers one REST call as {@code principal} on this deployment's own project, from the same engine, the same
     * permission document and the same caller as GraphQL. A project it does not serve is 404 and permissions it cannot
     * enforce are 503, both as answers; the engine's own refusals come back as the engine says them.
     */
    @Override
    public DocumentRestResponse handle(String project, DocumentRestRequest request, Principal principal) {
        return answer(project, principal, (engine, caller) -> engine.rest(request, caller));
    }

    /** The OpenAPI document of what {@code principal} may reach, from the same engine and the same caller as REST. */
    @Override
    public DocumentRestResponse openApi(String project, Principal principal) {
        return answer(project, principal, (engine, caller) -> new DocumentRestResponse(200, engine.openApi(caller)));
    }

    /** One project's deployment answers every call: another project's with 404, never by SQL. */
    @Override
    public boolean serves(String project) {
        return true;
    }

    /** @throws UnknownProjectException {@code project} is not the project this deployment serves */
    @Override
    public String database(String project) {
        if (!projectId.equals(project)) {
            throw new UnknownProjectException(String.valueOf(project));
        }
        return database;
    }

    /**
     * The collections this deployment serves, for the console.
     *
     * @throws UnknownProjectException {@code project} is not the project this deployment serves
     * @throws PermissionsUnavailableException the engine cannot be built from the permission document
     */
    @Override
    public List<DocumentCollection> collections(String project) {
        if (!projectId.equals(project)) {
            throw new UnknownProjectException(String.valueOf(project));
        }
        try {
            return engineFor(projectId).collections();
        } catch (IllegalStateException refused) {
            log.error(REFUSED_LOG, refused.getMessage());
            throw new PermissionsUnavailableException("The permission document cannot be enforced", refused);
        }
    }

    @FunctionalInterface
    private interface RestCall {
        DocumentRestResponse run(QueryEngine engine, RequestCaller caller);
    }

    private DocumentRestResponse answer(String project, Principal principal, RestCall call) {
        if (!projectId.equals(project)) {
            return new DocumentRestResponse(404, PermissionErrors.restBody("project_not_found", "Project not found"));
        }
        QueryEngine engine;
        try {
            engine = engineFor(projectId);
        } catch (PermissionsUnavailableException | IllegalStateException refused) {
            log.error(REFUSED_LOG, refused.getMessage());
            return new DocumentRestResponse(503, PermissionErrors.restBody(PermissionsUnavailableException.CODE, "Permissions unavailable"));
        }
        return call.run(engine, new RequestCaller(principal == null ? Principal.anonymous() : principal, projectId));
    }

    /** Whether the database answers now; false when no engine could be built yet (permissions not loaded, a refused rule). */
    public boolean healthy() {
        try {
            return engineFor(projectId).healthy();
        } catch (RuntimeException e) {
            log.warn("document_health: no engine to ask ({})", e.getClass().getSimpleName());
            return false;
        }
    }

    private QueryEngine engineFor(String project) {
        PermissionSet document = permissions.permissionsFor(project);
        Built held = current.get();
        if (held != null && held.version() == document.version()) {
            return held.engine();
        }
        synchronized (this) {
            held = current.get();
            if (held != null && held.version() == document.version()) {
                return held.engine();
            }
            Map<String, Object> settings = new HashMap<>(connection);
            settings.put("permissions", document);
            QueryEngine built = QueryEngineFactory.create(databaseType, settings);
            current.set(new Built(document.version(), built));
            if (held != null) {
                retire(held.engine());
            }
            log.info("document_engine_built type={} permissions_version={}", databaseType, document.version());
            return built;
        }
    }

    /** A replaced engine may be serving a request right now: it is closed after the grace period, not under it. */
    private void retire(QueryEngine replaced) {
        retiring.add(replaced);
        closer.schedule(() -> closeRetired(replaced), grace.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void closeRetired(QueryEngine replaced) {
        if (retiring.remove(replaced)) {
            replaced.close();
        }
    }

    @PreDestroy
    @Override
    public void close() {
        closer.shutdownNow();
        List.copyOf(retiring).forEach(this::closeRetired);
        Built held = current.getAndSet(null);
        if (held != null) {
            held.engine().close();
        }
    }
}
