package io.github.excalibase.document;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.excalibase.config.datasource.AnswerLimits;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.DynamicDataSourceManager.DocumentRelease;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.config.datasource.TenantDatabaseUnreachableException;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.security.KnownProjects;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentials;
import io.github.excalibase.spi.QueryEngine;
import io.github.excalibase.rls.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * One document engine per project of a multi-tenant engine, keyed by the exact project id. An engine is built only
 * from that project's vault record (address, login, CA, collections) and that project's permission document, through
 * an allowlist of settings; it is rebuilt when either changes and closed when the record leaves the manager's cache:
 * at once for a suspension, after a grace period otherwise, so a request running on it finishes.
 */
public final class TenantDocumentEngines implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TenantDocumentEngines.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int BUILD_ATTEMPTS = 3;

    /** The request limits every tenant engine is built with. */
    public record Limits(long maxTimeMs, int maxRows, long maxAnswerBytes) {
        public Limits(long maxTimeMs, int maxRows) {
            this(maxTimeMs, maxRows, AnswerLimits.DEFAULT_BYTES);
        }

    }

    /** Builds a query engine of {@code type} from settings; production passes {@code QueryEngineFactory::create}. */
    @FunctionalInterface
    public interface EngineBuilder {
        QueryEngine build(String type, Map<String, Object> settings);
    }

    /** An engine and exactly what it was built from. Identity, not value: each build is its own entry. */
    private static final class Entry {
        private final String projectId;
        private final TenantDatabase database;
        private final long permissionsVersion;
        private final QueryEngine engine;
        private final AtomicBoolean closed = new AtomicBoolean();

        Entry(String projectId, TenantDatabase database, long permissionsVersion, QueryEngine engine) {
            this.projectId = projectId;
            this.database = database;
            this.permissionsVersion = permissionsVersion;
            this.engine = engine;
        }

        boolean builtFrom(TenantDatabase current, PermissionSet document) {
            return database == current && permissionsVersion == document.version();
        }

        boolean builtFrom(String project, VaultCredentials credentials) {
            return projectId.equals(project) && database.document().equals(credentials);
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                engine.close();
            }
        }
    }

    private final DynamicDataSourceManager databases;
    private final PermissionProvider permissions;
    private final EngineBuilder builder;
    private final Function<String, SSLContext> trust;
    private final Limits limits;
    private final Duration grace;
    private final Map<String, Entry> current = new ConcurrentHashMap<>();
    private final Map<Entry, ScheduledFuture<?>> retiring = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final ScheduledExecutorService closer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "tenant-document-engine-closer");
        thread.setDaemon(true);
        return thread;
    });

    /** @param trust the trust in exactly a record's CA PEM, see {@code TenantTrust.sslContext} */
    public TenantDocumentEngines(DynamicDataSourceManager databases, PermissionProvider permissions,
                                 EngineBuilder builder, Function<String, SSLContext> trust, Limits limits,
                                 Duration grace) {
        this.databases = databases;
        this.permissions = permissions;
        this.builder = builder;
        this.trust = trust;
        this.limits = limits;
        this.grace = grace;
        databases.onDocumentReleased(this::released);
    }

    /**
     * The engine of exactly {@code projectId}, built if its record or permissions changed since the last one.
     *
     * @throws UnknownProjectException the id cannot be a project, or the vault does not know it
     * @throws SurfaceNotServedException the project's database is not a document database
     * @throws PermissionsUnavailableException its permission document cannot be had, or names another project
     * @throws TenantDatabaseUnreachableException its engine cannot be built; the message names no host
     */
    public QueryEngine engineFor(String projectId) {
        return engineFor(projectId, null);
    }

    /**
     * As {@link #engineFor(String)}, from {@code decided}, the record the request was decided on, when there is one: the
     * project is not looked up again, and an engine is built only while that record is still the project's own.
     */
    public QueryEngine engineFor(String projectId, TenantDatabase decided) {
        return entryFor(projectId, decided).engine;
    }

    /**
     * What {@code caller} may receive of the changes to {@code collection} of exactly {@code projectId}, from that
     * project's engine: published under that project's own database name, never another project's.
     */
    public Optional<DocumentEngines.Changes> changes(String projectId, TenantDatabase decided, String collection,
                                                     UserContext caller) {
        Entry entry = entryFor(projectId, decided);
        return entry.engine.changes(collection, caller).map(filter -> new DocumentEngines.Changes(
                entry.database.document().database() + "." + collection, filter, entry.permissionsVersion));
    }

    private Entry entryFor(String projectId, TenantDatabase decided) {
        if (projectId == null || !KnownProjects.PROJECT_ID.matcher(projectId).matches()) {
            throw new UnknownProjectException(String.valueOf(projectId));
        }
        for (int attempt = 0; attempt < BUILD_ATTEMPTS; attempt++) {
            TenantDatabase database = decided == null ? documentDatabase(projectId) : decidedDocument(projectId, decided);
            PermissionSet document = permissionsOf(projectId);
            Entry held = current.get(projectId);
            if (held != null && held.builtFrom(database, document)) {
                return held;
            }
            Entry made = buildUnderLock(projectId, database, document);
            if (made != null) {
                return made;
            }
            if (decided != null) {
                break; // the decided record is fixed: building again from it can only be discarded again
            }
        }
        throw new TenantDatabaseUnreachableException(projectId,
                new IllegalStateException("the record changed while it was built"));
    }

    private TenantDatabase documentDatabase(String projectId) {
        TenantDatabase database = databases.getDatabase(null, projectId);
        if (!database.isDocument()) {
            throw new SurfaceNotServedException("Documents are not served for a " + database.engine().type() + " database");
        }
        return database;
    }

    private static TenantDatabase decidedDocument(String projectId, TenantDatabase decided) {
        if (!decided.isDocument()) {
            throw new SurfaceNotServedException("Documents are not served for a " + decided.engine().type() + " database");
        }
        if (!projectId.equals(decided.projectId())) {
            throw new UnknownProjectException(projectId);
        }
        return decided;
    }

    private PermissionSet permissionsOf(String projectId) {
        PermissionSet document = permissions.permissionsFor(projectId);
        if (document == null || !projectId.equals(document.projectId())) {
            throw new PermissionsUnavailableException("The permission document served is not this project's");
        }
        return document;
    }

    /** Null when the record was replaced while building: the engine built from it is closed and never served. */
    private Entry buildUnderLock(String projectId, TenantDatabase database, PermissionSet document) {
        ReentrantLock lock = locks.computeIfAbsent(projectId, key -> new ReentrantLock());
        lock.lock();
        try {
            Entry held = current.get(projectId);
            if (held != null && held.builtFrom(database, document)) {
                return held;
            }
            Entry made = new Entry(projectId, database, document.version(), build(projectId, database, document));
            // Published before the check: a release either finds it in current or lands first and fails the check.
            Entry replaced = current.put(projectId, made);
            if (replaced != null) {
                retire(replaced);
            }
            return stillCurrent(projectId, database, made) ? made : null;
        } finally {
            lock.unlock();
        }
    }

    private boolean stillCurrent(String projectId, TenantDatabase database, Entry made) {
        try {
            if (databases.getDatabase(null, projectId) == database) {
                return true;
            }
        } catch (RuntimeException gone) {
            discard(projectId, made);
            throw gone;
        }
        discard(projectId, made);
        log.info("tenant_document_engine_discarded tenant={}: the record changed while it was built", projectId);
        return false;
    }

    private void discard(String projectId, Entry made) {
        current.remove(projectId, made);
        made.close();
    }

    private QueryEngine build(String projectId, TenantDatabase database, PermissionSet document) {
        try {
            QueryEngine engine = builder.build(database.engine().type(), settings(database, document));
            log.info("tenant_document_engine_built tenant={} engine={} permissions_version={}", projectId,
                    database.engine().type(), document.version());
            return engine;
        } catch (RuntimeException e) {
            log.warn("tenant_document_engine_failed tenant={}: {}", projectId, e.getMessage());
            throw new TenantDatabaseUnreachableException(projectId, e);
        }
    }

    /** Only named fields of the project's own record and permissions: no URI and no hand-written rule can get in. */
    private Map<String, Object> settings(TenantDatabase database, PermissionSet document) {
        VaultCredentials credentials = database.document();
        DocumentEngines.requireUndotted(credentials.database());
        Map<String, Object> settings = new HashMap<>();
        settings.put("host", credentials.host());
        settings.put("port", credentials.port());
        settings.put("username", credentials.username());
        settings.put("password", credentials.password());
        settings.put("database", credentials.database());
        settings.put("collections", collections(credentials.collections()));
        settings.put("sslContext", trust.apply(credentials.serverCa()));
        settings.put("permissions", document);
        settings.put("maxTimeMs", limits.maxTimeMs());
        settings.put("maxRows", (long) limits.maxRows());
        settings.put("maxAnswerBytes", limits.maxAnswerBytes());
        return settings;
    }

    private static List<Map<String, Object>> collections(String declared) {
        try {
            return JSON.readValue(declared, new TypeReference<>() { });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The declared collections are not a JSON list", e);
        }
    }

    /** A record left the manager's cache: the engine built from exactly it closes, and no other. Idempotent. */
    private void released(DocumentRelease release) {
        Entry held = current.get(release.projectId());
        if (held != null && held.builtFrom(release.projectId(), release.credentials())
                && current.remove(release.projectId(), held)) {
            retire(held);
        }
        if (release.now()) {
            List.copyOf(retiring.keySet()).stream()
                    .filter(entry -> entry.builtFrom(release.projectId(), release.credentials()))
                    .forEach(this::closeNow);
        }
    }

    private void retire(Entry entry) {
        retiring.put(entry, closer.schedule(() -> closeNow(entry), grace.toMillis(), TimeUnit.MILLISECONDS));
        if (entry.closed.get()) {
            retiring.remove(entry);
        }
    }

    private void closeNow(Entry entry) {
        ScheduledFuture<?> scheduled = retiring.remove(entry);
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        entry.close();
    }

    @Override
    public void close() {
        closer.shutdownNow();
        List.copyOf(retiring.keySet()).forEach(this::closeNow);
        current.values().forEach(Entry::close);
        current.clear();
    }
}
