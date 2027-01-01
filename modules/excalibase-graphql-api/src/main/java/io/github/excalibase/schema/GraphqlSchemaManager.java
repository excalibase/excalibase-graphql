package io.github.excalibase.schema;

import io.github.excalibase.DialectFeature;
import io.github.excalibase.SqlDialect;
import io.github.excalibase.cache.TTLCache;
import io.github.excalibase.cdc.NatsCDCService;
import io.github.excalibase.compiler.SqlCompiler;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.TenantContext;
import io.github.excalibase.config.datasource.RequestDatabase;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.access.ProbeRunner;
import io.github.excalibase.permissions.compile.PermissionDialect;
import io.github.excalibase.permissions.PermissionProvider;
import io.github.excalibase.document.DocumentEngines;
import io.github.excalibase.document.TenantDocumentGateway;
import io.github.excalibase.metadata.DocumentValidation;
import io.github.excalibase.permissions.PermissionSet;
import io.github.excalibase.permissions.PermissionsUnavailableException;
import io.github.excalibase.permissions.RolePermissions;
import io.github.excalibase.rls.ProjectCacheEvictor;
import io.github.excalibase.security.Principal;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.spi.MutationExecutor;
import io.github.excalibase.spi.PlatformSql;
import io.github.excalibase.spi.QueryEngineFactory;
import io.github.excalibase.spi.SchemaLoader;
import io.github.excalibase.spi.SqlEngine;
import io.github.excalibase.spi.SqlEngineFactory;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Value;
import io.github.excalibase.config.JwtEnabledSetting;
import jakarta.inject.Inject;
import io.micronaut.core.annotation.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reflects each project's database once and serves every role an engine built from it and the role's
 * access plan (docs/features/permissions.md §7). This is the one place a plan is built: the compiler,
 * introspection, the request guards and realtime all take theirs from the {@link EngineState} made here.
 */
@Context
public class GraphqlSchemaManager implements SchemaProvider, AccessPlans, ProjectCacheEvictor {

    private static final Logger log = LoggerFactory.getLogger(GraphqlSchemaManager.class);

    /** Default query-depth limit applied when {@code app.max-query-depth} is unset. */
    public static final int DEFAULT_MAX_QUERY_DEPTH = 15;

    private static final String NOT_SERVED_SUFFIX = " databases yet";
    private static final String MYSQL = "mysql";
    private static final String PUBLIC_SCHEMA = "public";
    private static final String DOCUMENTDB = "documentdb";
    private static final String NO_MYSQL_CHANGES = ChangeStreamUnavailableException.CODE
            + ": live updates are not available for MySQL yet; ask the REST API regularly instead.";
    private static final int FINGERPRINT_TIMEOUT_SECONDS = 5;
    private static final int RELOAD_TIMEOUT_SECONDS = 60;

    private final JdbcTemplate jdbcTemplate;
    private final int maxRows;
    private final boolean capNestedLists;
    private final String databaseType;
    private final boolean documentMode;
    private final int maxQueryDepth;
    private final ReservedSchemas reservedSchemas;
    private final DynamicDataSourceManager dataSourceManager;
    private final PermissionProvider permissionProvider;
    private final boolean jwtEnabled;
    private DocumentEngines documents;
    private TenantDocumentGateway tenantDocuments;

    /**
     * One role's engine on one project.
     *
     * @param permissionsVersion the permission document it was built from, or {@link #NO_DOCUMENT}
     */
    public record EngineState(SqlCompiler compiler, IntrospectionHandler introspectionHandler,
                              MutationExecutor mutationExecutor, AccessPlan plan, String defaultSchema,
                              ProbeRunner probes, long permissionsVersion) {}

    /**
     * One project's database as reflected, shared by the engines of all its roles.
     *
     * @param databaseType the engine the database runs, as {@link SqlEngineFactory} names it
     */
    record Reflection(SchemaInfo schema, String defaultSchema, String databaseType, SqlEngine engine,
                      MutationExecutor mutationExecutor, ProbeRunner probes) {}

    /** The role is part of the key because the schema is: each role is served its own. */
    record EngineKey(String projectId, String role) {}

    /** An engine and the reflection it was built from: it is served only while that reflection is the current one. */
    private record Built(Reflection from, EngineState state) {}

    static final long NO_DOCUMENT = -1;

    /** A document change is judged in memory: nothing is ever asked of a database. */
    private static final ProbeRunner NO_PROBES = (sql, params) -> false;

    private final ChangeStreamChecks changeStreamChecks = new ChangeStreamChecks(Instant::now);
    private final AtomicReference<EngineState> engineState = new AtomicReference<>();
    private final AtomicReference<Reflection> defaultReflection = new AtomicReference<>();
    /** The catalog fingerprint taken just before the default database was last reflected; null when unknown. */
    private final AtomicReference<String> reflectedFingerprint = new AtomicReference<>();
    /** Odd while the default reflection is being replaced, and higher after each replacement; see {@link #publish}. */
    private final AtomicLong generation = new AtomicLong();
    private final TTLCache<String, Reflection> reflections;
    private final TTLCache<EngineKey, Built> tenantEngineStates;

    @Inject
    public GraphqlSchemaManager(
            JdbcTemplate jdbcTemplate,
            @Value("${app.max-rows:30}") int maxRows,
            @Value("${app.database-type:postgres}") String databaseType,
            @Value("${app.max-query-depth:15}") int maxQueryDepth,
            @Value("${app.cache.schema-ttl-minutes:30}") int schemaTtlMinutes,
            @Value("${app.reserved-schemas:}") String reservedSchemasConfig,
            @Nullable NatsCDCService natsCDCService,
            @Nullable DynamicDataSourceManager dataSourceManager,
            @Nullable PermissionProvider permissionProvider,
            JwtEnabledSetting jwtEnabledSetting,
            @Value("${app.cap-nested-lists:false}") boolean capNestedLists) {
        this(jdbcTemplate, maxRows, databaseType, maxQueryDepth, schemaTtlMinutes, reservedSchemasConfig,
                natsCDCService, dataSourceManager, permissionProvider, jwtEnabledSetting.enabled(), capNestedLists);
    }

    /** For code that already holds the parsed setting; the engine itself is built with {@link JwtEnabledSetting}. */
    GraphqlSchemaManager(
            JdbcTemplate jdbcTemplate,
            int maxRows,
            String databaseType,
            int maxQueryDepth,
            int schemaTtlMinutes,
            String reservedSchemasConfig,
            NatsCDCService natsCDCService,
            DynamicDataSourceManager dataSourceManager,
            PermissionProvider permissionProvider,
            boolean jwtEnabled) {
        this(jdbcTemplate, maxRows, databaseType, maxQueryDepth, schemaTtlMinutes, reservedSchemasConfig,
                natsCDCService, dataSourceManager, permissionProvider, jwtEnabled, false);
    }

    GraphqlSchemaManager(
            JdbcTemplate jdbcTemplate,
            int maxRows,
            String databaseType,
            int maxQueryDepth,
            int schemaTtlMinutes,
            String reservedSchemasConfig,
            NatsCDCService natsCDCService,
            DynamicDataSourceManager dataSourceManager,
            PermissionProvider permissionProvider,
            boolean jwtEnabled,
            boolean capNestedLists) {
        this.capNestedLists = capNestedLists;
        this.jdbcTemplate = jdbcTemplate;
        this.maxRows = maxRows;
        this.databaseType = databaseType;
        this.documentMode = QueryEngineFactory.serves(databaseType);
        this.maxQueryDepth = maxQueryDepth;
        this.reservedSchemas = ReservedSchemas.fromConfig(reservedSchemasConfig);
        this.dataSourceManager = dataSourceManager;
        this.permissionProvider = permissionProvider;
        this.jwtEnabled = jwtEnabled;
        this.reflections = new TTLCache<>(Duration.ofMinutes(schemaTtlMinutes));
        this.tenantEngineStates = new TTLCache<>(Duration.ofMinutes(schemaTtlMinutes));
        requireSupportedPermissions();
        if (natsCDCService != null) {
            natsCDCService.setSchemaReloadCallback(this::reload);
        }
    }

    /**
     * The same pool with a bound on each query, so a stuck catalog lock cannot hang the caller for good. A
     * template with no data source of its own is used as it is.
     */
    private JdbcTemplate bounded(int timeoutSeconds) {
        DataSource dataSource = jdbcTemplate.getDataSource();
        if (dataSource == null) {
            return jdbcTemplate;
        }
        JdbcTemplate bounded = new JdbcTemplate(dataSource);
        bounded.setQueryTimeout(timeoutSeconds);
        return bounded;
    }

    /**
     * Permissions compile to the database's own SQL (Postgres and MySQL), so a database the compiler does
     * not speak is refused at startup rather than served unfiltered. Without a source, authentication on
     * means only the service role reaches tables.
     */
    private void requireSupportedPermissions() {
        if (documentMode()) {
            return; // a document database enforces the permission document itself, not as SQL
        }
        boolean sourced = permissionProvider != null && permissionProvider.configured();
        if (jwtEnabled && sourced) {
            try {
                SqlEngineFactory.create(databaseType).dialect().permissionDialect();
            } catch (IllegalArgumentException | UnsupportedOperationException e) {
                throw new IllegalStateException("Permissions cannot be compiled for database type " + databaseType
                        + ", so app.security.rls.policy-url cannot be used with it", e);
            }
        }
        if (jwtEnabled && !sourced) {
            log.warn("permissions_source_missing: app.security.rls.policy-url is blank, so only the service "
                    + "role is served tables; every other role gets an empty schema");
        }
    }

    /** Set when the configured database is a document database: realtime is judged by its engine. */
    @Inject
    public void serveDocuments(@Nullable DocumentEngines engines) {
        this.documents = engines;
    }

    /** Set when the engine is multi-tenant: a project whose record names a document database is judged by its own engine. */
    @Inject
    public void serveTenantDocuments(@Nullable TenantDocumentGateway gateway) {
        this.tenantDocuments = gateway;
    }

    @Override
    public boolean documentProject(String projectId) {
        if (documentMode()) {
            return true;
        }
        try {
            return documentEngineOf(null, projectId) != null;
        } catch (RuntimeException _) {
            return false; // the subscription itself is then refused, in its own words
        }
    }

    /** True when the configured database is a document database: it has no SQL schema, plan or compiler. */
    @Override
    public boolean documentMode() {
        return documentMode;
    }

    /** Reflects the configured database at start. One that cannot be read is served as an empty schema. */
    @PostConstruct
    public void init() {
        if (documentMode()) {
            log.info("Document database ({}): no SQL schema is reflected", databaseType);
            return;
        }
        SqlEngine engine = SqlEngineFactory.create(databaseType);
        // Taken before the load, so DDL that lands while it runs is seen by the next poll.
        String fingerprintBeforeLoad = fingerprintOrNull(engine);
        try {
            publish(loadDefault(engine), fingerprintBeforeLoad);
        } catch (Exception e) {
            log.warn("Failed to load database schema — starting with empty schema", e);
            // No fingerprint, so the next poll tries again.
            publish(new Reflection(new SchemaInfo(), PUBLIC_SCHEMA, databaseType, engine,
                    SqlEngineFactory.createMutationExecutor(databaseType), probesOn(jdbcTemplate)), null);
        }
    }

    /** The configured database as it is now; throws when it cannot be read. */
    Reflection loadDefault(SqlEngine engine) {
        SchemaInfo schemaInfo = new SchemaInfo();
        JdbcTemplate reading = bounded(RELOAD_TIMEOUT_SECONDS);
        List<String> schemaList = discoverSchemas(reading, databaseType);
        loadMultiSchema(schemaInfo, schemaList, engine.schemaLoader(), reading);
        return new Reflection(schemaInfo, defaultSchemaOf(databaseType, schemaList, schemaInfo), databaseType, engine,
                SqlEngineFactory.createMutationExecutor(databaseType), probesOn(jdbcTemplate));
    }

    /** A seam for tests: runs after the new reflection is set and before the caches are emptied. */
    void betweenReflectionAndCacheClear() {
        // nothing in production
    }

    /** A seam for tests: runs after the caches are emptied and before the generation is even again. */
    void afterCacheClear() {
        // nothing in production
    }

    /**
     * Makes {@code reflection} the one served. Requests without a project get the configured database
     * whole: there is no project to hold permissions for. Every project-scoped request is built per role.
     * The generation is odd while this runs and moves on when it is done (a sequence lock), so a request that
     * began before, or during, the publish can tell when it is done that what it cached may be stale. There is
     * one writer at a time, which {@code synchronized} keeps true: the sequence lock needs it.
     */
    synchronized void publish(Reflection reflection, String fingerprint) {
        EngineState state = assemble(reflection, AccessPlan.allAccess(
                reflection.engine().dialect().permissionDialect(), reflection.schema()), NO_DOCUMENT);
        generation.incrementAndGet();   // odd: a publish is under way
        defaultReflection.set(reflection);
        reflectedFingerprint.set(fingerprint);
        engineState.set(state);
        betweenReflectionAndCacheClear();
        reflections.clear();
        changeStreamChecks.forgetAll();
        tenantEngineStates.clear();
        afterCacheClear();
        generation.incrementAndGet();   // even again: the caches hold nothing of the old reflection
    }

    /**
     * The single place an {@link EngineState} is assembled. The compiler and the introspection handler
     * are both built from the plan's view, so what the role cannot reach has no field anywhere.
     */
    EngineState assemble(Reflection reflection, AccessPlan plan, long permissionsVersion) {
        SchemaInfo view = plan.view();
        SqlCompiler compiler = new SqlCompiler(view, reflection.defaultSchema(), maxRows,
                reflection.engine().dialect(), reflection.engine().mutationCompiler(), maxQueryDepth, plan.access(),
                plan.functions(), capNestedLists);
        IntrospectionHandler handler = null;
        try {
            handler = new IntrospectionHandler(view, plan.access(), plan.functions(),
                    reflection.engine().mutationCompiler().supportsNestedInserts(),
                    reflection.engine().dialect().filterCapabilities(), offeredFeatures(reflection));
        } catch (Exception e) {
            log.warn("IntrospectionHandler failed to build schema", e);
        }
        return new EngineState(compiler, handler, reflection.mutationExecutor(), plan, reflection.defaultSchema(),
                reflection.probes(), permissionsVersion);
    }

    /**
     * False for a MySQL database that came from a control plane: no change watcher runs for one yet, so no change of
     * it ever arrives. The configured database is the operator's own, watched as they set it up. Package visible so a
     * test of what lies behind the refusal can stand a watcher in.
     */
    boolean changeWatcherRuns(String type) {
        return dataSourceManager == null || !MYSQL.equals(type);
    }

    /** What the schema offers: the database's own features, less live updates where no change would arrive. */
    private Set<DialectFeature> offeredFeatures(Reflection reflection) {
        Set<DialectFeature> features = reflection.engine().dialect().features();
        if (changeWatcherRuns(reflection.databaseType())) {
            return features;
        }
        return features.stream().filter(feature -> feature != DialectFeature.SUBSCRIPTIONS)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Judged before a table is looked up: every subscription gets the same answer, whatever it names.
     *
     * @throws SubscriptionsUnsupportedException no change of this project's database would ever arrive
     */
    private void requireChangeWatcher(String orgSlug, String projectId) {
        if (dataSourceManager != null
                && !changeWatcherRuns(dataSourceManager.getDatabase(orgSlug, projectId).engine().type())) {
            throw new SubscriptionsUnsupportedException(NO_MYSQL_CHANGES);
        }
    }

    /**
     * Returns the default EngineState (for requests that carry no project). In multi-tenant-only mode
     * (no spring.datasource.url) there is none.
     */
    public EngineState getEngineState() {
        return engineState.get();
    }

    /**
     * Resolve EngineState for the current request. The project comes from {@link TenantContext} — the
     * URL path, already checked against the projects this deployment serves — and never from the
     * token. The role is the one the request runs as. The engine the authentication filter resolved for
     * this request, if it is on the request's context, is the one served.
     */
    public EngineState resolveEngineState(Principal principal) {
        String projectId = TenantContext.getTenantId();
        Optional<ResolvedEngine> resolved = PropagatedContext.getOrEmpty().find(ResolvedEngine.class);
        if (resolved.isPresent() && resolved.get().serves(principal, projectId)) {
            return resolved.get().state();
        }
        String orgSlug = TenantContext.getOrgSlug();
        if (orgSlug == null && principal != null && principal.claims() != null) {
            orgSlug = principal.claims().orgSlug();
        }
        return resolveEngineState(orgSlug, projectId, principal);
    }

    /**
     * The engine one caller is served on {@code projectId}: built from the project's reflection and the
     * role's plan, and rebuilt when the project's permission document moves to a new version.
     *
     * @throws io.github.excalibase.permissions.PermissionsUnavailableException the permissions cannot be read
     */
    public EngineState resolveEngineState(String orgSlug, String projectId, Principal principal) {
        if (projectId == null) {
            return engineState.get();
        }
        long seen = generation.get();
        EngineState state = engineFor(orgSlug, projectId, principal);
        if ((seen & 1) != 0 || generation.get() != seen) {
            // The default reflection was replaced while, or just before, this request was building on the old one.
            evict(projectId);
        }
        return state;
    }

    private EngineState engineFor(String orgSlug, String projectId, Principal principal) {
        String role = engineRole(principal);
        Reflection reflection = reflections.computeIfAbsent(projectId, key -> reflect(orgSlug, projectId));
        EngineKey key = new EngineKey(projectId, role);
        PermissionSet permissions = permissionsOf(projectId, role);
        long version = permissions == null ? NO_DOCUMENT : permissions.version();
        Built cached = tenantEngineStates.get(key);
        if (cached != null && cached.from() == reflection && cached.state().permissionsVersion() == version) {
            return cached.state();
        }
        EngineState built = build(reflection, projectId, role, permissions);
        tenantEngineStates.put(key, new Built(reflection, built));
        return built;
    }

    private PermissionSet permissionsOf(String projectId, String role) {
        if (!permissionsSourced()) {
            return null;
        }
        return Principal.SERVICE.equals(role) ? servicePermissions(projectId) : permissionProvider.permissionsFor(projectId);
    }

    /**
     * {@code service} needs the document only for the project's tracked functions. When it cannot be
     * read, service is still served every table, and no function: nothing counts as tracked.
     */
    private PermissionSet servicePermissions(String projectId) {
        try {
            return permissionProvider.permissionsFor(projectId);
        } catch (PermissionsUnavailableException e) {
            log.warn("service_functions_unavailable project={}: serving tables only", projectId);
            return null;
        }
    }

    /**
     * {@code service} is served every table and every valid tracked function. Without a permission
     * source, every other role is served nothing — unless authentication is off, where the whole
     * schema is served — and no function is tracked.
     */
    private EngineState build(Reflection reflection, String projectId, String role, PermissionSet document) {
        PermissionDialect dialect = permissionDialect(reflection, projectId, role);
        PermissionSet permissions = document == null ? null : document.excluding(reservedSchemas::isReservedObject);
        AccessPlan plan;
        if (Principal.SERVICE.equals(role)) {
            plan = AccessPlan.allAccess(dialect, reflection.schema(),
                    permissions == null ? List.of() : permissions.functions());
        } else if (permissions == null) {
            plan = AccessPlan.forRole(dialect, reflection.schema(),
                    new RolePermissions(role, Map.of(), List.of(), Set.of()));
        } else {
            plan = AccessPlan.forRole(dialect, reflection.schema(), permissions.forRole(role));
        }
        EngineState state = assemble(reflection, plan, permissions == null ? NO_DOCUMENT : permissions.version());
        log.info("built_engine project={} role={} tables={} served_tables={} functions={}", projectId, role,
                reflection.schema().getTableNames().size(), plan.view().getTableNames().size(),
                plan.functions().all().size());
        return state;
    }

    /** The SQL this project's permissions compile to; a database the compiler does not speak serves no role. */
    private PermissionDialect permissionDialect(Reflection reflection, String projectId, String role) {
        try {
            return reflection.engine().dialect().permissionDialect();
        } catch (UnsupportedOperationException _) {
            log.warn("permissions_not_enforceable project={} role={} engine={}", projectId, role,
                    reflection.databaseType());
            throw new PermissionsUnavailableException("Permissions cannot be enforced on a "
                    + reflection.databaseType() + " project");
        }
    }

    private boolean permissionsSourced() {
        return permissionProvider != null && permissionProvider.configured();
    }

    /**
     * The role an engine is built for. With authentication off there is no principal and the whole
     * schema is served; with it on, a missing principal is a bug, and guessing a role would hide it.
     */
    private String engineRole(Principal principal) {
        if (!jwtEnabled) {
            return Principal.SERVICE;
        }
        if (principal == null) {
            throw new IllegalStateException("No principal for a request on a deployment where permissions apply");
        }
        return principal.role();
    }

    /**
     * With tenant routing wired a project is served from its own database only; otherwise this is
     * single-database mode, where the one project the configured database serves has already been
     * matched to the path.
     */
    Reflection reflect(String orgSlug, String projectId) {
        return dataSourceManager != null ? reflectTenant(orgSlug, projectId) : defaultReflection.get();
    }

    @Override
    public Set<String> viewableRoles(String projectId) {
        Set<String> roles = new TreeSet<>();
        roles.add(Principal.ANON);
        if (permissionsSourced()) {
            PermissionSet document = permissionProvider.permissionsFor(projectId);
            document.tables().forEach(rule -> roles.add(rule.role()));
            document.functionPermissions().forEach(grant -> roles.add(grant.role()));
        }
        roles.removeIf(role -> !Principal.isValidRoleName(role) || Principal.SERVICE.equals(role));
        return roles;
    }

    @Override
    public AccessPlan planFor(Principal principal, MutablePropagatedContext request) {
        if (documentMode() || decidedAsDocuments(request)) {
            return null; // the document engine enforces permissions itself, on every request
        }
        EngineState state = resolveEngineState(principal);
        if (state != null && principal != null) {
            request.add(new ResolvedEngine(principal, TenantContext.getTenantId(), state));
        }
        return state == null ? null : state.plan();
    }

    private static boolean decidedAsDocuments(MutablePropagatedContext request) {
        return RequestDatabase.decided(request.getContext(), String.valueOf(TenantContext.getTenantId()))
                .map(TenantDatabase::isDocument).orElse(false);
    }

    @Override
    public AccessPlan planForDraft(Principal principal, DocumentValidation.Draft draft, MutablePropagatedContext request) {
        String projectId = TenantContext.getTenantId();
        refuseDocumentProject(TenantContext.getOrgSlug(), projectId, "Testing a draft");
        // The draft engine is never cached; the shared reflection is cached by TTLCache, which drops a value whose key was cleared while it was built.
        Reflection reflection = reflections.computeIfAbsent(projectId, key -> reflect(TenantContext.getOrgSlug(), projectId));
        EngineState state = build(reflection, projectId, principal.role(), draft.permissions());
        request.add(new ResolvedEngine(principal, projectId, state));
        return state.plan();
    }

    @Override
    public Optional<RealtimeAccess> realtime(String orgSlug, String projectId, Principal principal,
                                             String subscriptionKey) {
        if (documentMode()) {
            return documentRealtime(projectId, principal, subscriptionKey);
        }
        String documentEngine = documentEngineOf(orgSlug, projectId);
        if (documentEngine != null) {
            return tenantDocumentRealtime(projectId, principal, subscriptionKey, documentEngine);
        }
        requireChangeWatcher(orgSlug, projectId);
        EngineState state = resolveEngineState(orgSlug, projectId, principal);
        if (state == null) {
            return Optional.empty();
        }
        SqlDialect dialect = state.compiler().dialect();
        if (!dialect.supports(DialectFeature.SUBSCRIPTIONS)) {
            throw new SubscriptionsUnsupportedException(dialect.databaseName() + " does not support subscriptions");
        }
        Optional<RealtimeAccess> access = tableFor(state, subscriptionKey).filter(table -> !reservedSchemas.isReservedObject(table)).flatMap(table ->
                state.plan().changes(table, sessionVariables(principal, projectId))
                        .map(filter -> new RealtimeAccess(table, filter, state.probes(), state.plan().view(),
                                state.permissionsVersion(), false)));
        // Asked only once the caller has a table they may follow, so a guess at a name costs the database nothing.
        access.ifPresent(granted -> changeStreamChecks.require(projectId, dialect, state.probes()));
        // The catalog can be minutes old and turning live updates on announces nothing: ask again before refusing.
        access.filter(granted -> granted.view().isLiveOff(granted.table())).ifPresent(granted -> {
            boolean sends;
            try {
                sends = dialect.sendsChanges(granted.tableRef().schema(), granted.tableRef().table(), state.probes());
            } catch (DataAccessException e) {
                throw new SchemaUnavailableException("could not ask whether the table sends changes", e);
            }
            if (!sends) {
                throw new SubscriptionsUnsupportedException(SubscriptionsUnsupportedException.LIVE_OFF + subscriptionKey);
            }
        });
        return access;
    }

    /**
     * A collection named exactly as declared, bare or as {@code database.collection}: a document database has no
     * default schema and its names are not snake_cased. The engine refuses another project and an unreadable collection.
     */
    private Optional<RealtimeAccess> documentRealtime(String projectId, Principal principal, String subscriptionKey) {
        // changes come from DocumentDB's own tables through the watcher; a real MongoDB server has no source here
        if (documents == null || !DOCUMENTDB.equalsIgnoreCase(databaseType)) {
            throw new SurfaceNotServedException("Realtime is not served for " + databaseType + NOT_SERVED_SUFFIX);
        }
        String served;
        try {
            served = documents.database(projectId);
        } catch (UnknownProjectException _) {
            return Optional.empty();
        }
        return documents.changes(projectId, collectionOf(served, subscriptionKey), principal).map(GraphqlSchemaManager::access);
    }

    /** A project of a multi-tenant engine whose record names a document database: its own engine and its own database. */
    private Optional<RealtimeAccess> tenantDocumentRealtime(String projectId, Principal principal,
                                                            String subscriptionKey, String engine) {
        if (tenantDocuments == null || !DOCUMENTDB.equalsIgnoreCase(engine)) {
            throw new SurfaceNotServedException("Realtime is not served for " + engine + NOT_SERVED_SUFFIX);
        }
        String served = tenantDocuments.database(projectId);
        return tenantDocuments.changes(projectId, collectionOf(served, subscriptionKey), principal)
                .map(GraphqlSchemaManager::access);
    }

    private static String collectionOf(String database, String subscriptionKey) {
        String databasePrefix = database + ".";
        return subscriptionKey != null && subscriptionKey.startsWith(databasePrefix)
                ? subscriptionKey.substring(databasePrefix.length()) : subscriptionKey;
    }

    private static RealtimeAccess access(DocumentEngines.Changes changes) {
        return new RealtimeAccess(changes.sinkKey(), changes.filter(), NO_PROBES, new SchemaInfo(),
                changes.permissionsVersion(), true);
    }

    private static Map<String, String> sessionVariables(Principal principal, String projectId) {
        return principal == null ? Map.of() : principal.sessionVariables(projectId);
    }

    /**
     * Refuses {@code surface} for a document database: the configured one, or this project's own, named by its engine.
     * The project's kind is the one its request was decided on, else its record; nothing SQL is run to find out.
     */
    private void refuseDocumentProject(String orgSlug, String projectId, String surface) {
        String engine = documentMode() ? databaseType : documentEngineOf(orgSlug, projectId);
        if (engine != null) {
            throw new SurfaceNotServedException(surface + " is not served for " + engine + NOT_SERVED_SUFFIX);
        }
    }

    /** The engine of a document project, or null for a SQL one (or one with no project or no tenant routing). */
    private String documentEngineOf(String orgSlug, String projectId) {
        if (dataSourceManager == null || projectId == null) {
            return null;
        }
        TenantDatabase database = RequestDatabase.decided(projectId)
                .orElseGet(() -> dataSourceManager.getDatabase(orgSlug, projectId));
        return database.isDocument() ? database.engine().type() : null;
    }

    /** {@code schema_table}, {@code schema.table}, or a bare table of the default schema, among the served tables. */
    static Optional<String> tableFor(EngineState state, String subscriptionKey) {
        SchemaInfo view = state.plan().view();
        String qualified = state.defaultSchema() + "." + subscriptionKey;
        if (view.hasTable(subscriptionKey) || view.hasTable(qualified)) {
            return Optional.of(view.hasTable(subscriptionKey) ? subscriptionKey : qualified);
        }
        return view.getTableNames().stream()
                .filter(table -> table.replace('.', '_').equals(subscriptionKey))
                .findFirst();
    }

    /**
     * Drops every cached engine of {@code projectId}, all roles included, and its reflection: a
     * permission or schema change reshapes the schema of some roles, and guessing which would leave a
     * stale, over-wide one behind.
     */
    public void evict(String projectId) {
        if (projectId == null) {
            return;
        }
        reflections.remove(projectId);
        changeStreamChecks.forget(projectId);
        tenantEngineStates.removeIf(key -> projectId.equals(key.projectId()));
    }

    /** As {@link #evict}, for every project. */
    public void evictAll() {
        reflections.clear();
        tenantEngineStates.clear();
    }

    @Override
    public boolean isReserved(String schema) {
        return reservedSchemas.isReserved(schema);
    }

    @Override
    public SchemaInfo resolveSchemaInfo(Principal principal) {
        return requireEngineState(principal).compiler().schemaInfo();
    }

    @Override
    public SqlDialect resolveDialect(Principal principal) {
        return requireEngineState(principal).compiler().dialect();
    }

    @Override
    public TableAccess resolveAccess(Principal principal) {
        return requireEngineState(principal).plan().access();
    }

    @Override
    public ExposedFunctions resolveFunctions(Principal principal) {
        return requireEngineState(principal).plan().functions();
    }

    /**
     * The caller's engine state, or a clear failure. In multi-tenant-only mode
     * there is no default state, so an unscoped request resolves to null; saying
     * so beats a NullPointerException from the dereference that follows.
     */
    private EngineState requireEngineState(Principal principal) {
        refuseDocumentProject(TenantContext.getOrgSlug(), TenantContext.getTenantId(), "This surface");
        EngineState state = resolveEngineState(principal);
        if (state == null) {
            throw new IllegalStateException(
                    "No schema for this request: multi-tenant mode is configured with no default "
                            + "datasource, so the request must carry a project");
        }
        return state;
    }

    @Override
    public String resolveDefaultSchema(Principal principal) {
        return requireEngineState(principal).defaultSchema();
    }

    /**
     * Reflects the configured database again when its catalogs differ from what was last reflected. One
     * catalog query per call; the reload happens only on a change.
     *
     * @return whether the schema was reloaded
     * @throws DataAccessException the database could not be asked; the served schema is left as it is
     * @throws SchemaUnavailableException the change was seen but the database could not be reflected; the
     *         served schema is left as it is and the next call tries again
     */
    public boolean reloadIfSchemaChanged() {
        Reflection reflection = defaultReflection.get();
        if (reflection == null) {
            return false;
        }
        String current = fingerprint(reflection.engine());
        if (current == null || current.equals(reflectedFingerprint.get())) {
            return false;
        }
        log.info("schema_changed: reloading the schema of the configured database");
        reloadOrThrow();
        return true;
    }

    /**
     * EXC-1158: of the table names given, those the engine hides on purpose (an extension owns them), told by the
     * loader that does the hiding. Empty when the database cannot be asked: a rule is then judged as before.
     * A name with no schema is read in the default schema.
     */
    public java.util.Set<String> hiddenTables(java.util.Collection<String> tables) {
        Reflection reflection = defaultReflection.get();
        if (reflection == null || jdbcTemplate == null || tables.isEmpty()) {
            return java.util.Set.of();
        }
        java.util.Map<String, String> qualified = new java.util.LinkedHashMap<>();
        for (String table : tables) {
            qualified.put(table.contains(".") || reflection.defaultSchema() == null
                    ? table : reflection.defaultSchema() + "." + table, table);
        }
        try {
            return reflection.engine().schemaLoader().hiddenTables(bounded(FINGERPRINT_TIMEOUT_SECONDS), qualified.keySet())
                    .stream().map(qualified::get).collect(java.util.stream.Collectors.toUnmodifiableSet());
        } catch (RuntimeException e) {
            log.warn("hidden_tables_check_skipped reason={}", e.getClass().getSimpleName());
            return java.util.Set.of();
        }
    }

    private String fingerprint(SqlEngine engine) {
        if (jdbcTemplate == null) {
            return null;
        }
        return engine.schemaLoader().fingerprint(bounded(FINGERPRINT_TIMEOUT_SECONDS));
    }

    private String fingerprintOrNull(SqlEngine engine) {
        try {
            return fingerprint(engine);
        } catch (DataAccessException e) {
            log.debug("schema_fingerprint_unavailable: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Reflects the configured database again. Called on DDL events from NatsCDCService. A database that
     * cannot be read leaves what is served as it is.
     */
    public void reload() {
        try {
            reloadOrThrow();
        } catch (SchemaUnavailableException e) {
            log.error("Schema reload failed — retaining previous state", e);
        }
    }

    private void reloadOrThrow() {
        SqlEngine engine = SqlEngineFactory.create(databaseType);
        String fingerprintBeforeLoad = fingerprintOrNull(engine);
        try {
            publish(loadDefault(engine), fingerprintBeforeLoad);
            log.info("Schema reloaded");
        } catch (Exception e) {
            // No fingerprint, so the next poll tries again.
            reflectedFingerprint.set(null);
            throw new SchemaUnavailableException("The database could not be reflected", e);
        }
    }

    /**
     * Pick the default schema: on Postgres "public" when it has tables, else the first schema that has tables,
     * falling back to "public". Other engines keep the first schema that has tables.
     */
    static String defaultSchemaOf(String databaseType, List<String> schemas, SchemaInfo schemaInfo) {
        if (("postgres".equalsIgnoreCase(databaseType) || "postgresql".equalsIgnoreCase(databaseType))
                && hasTables(PUBLIC_SCHEMA, schemas, schemaInfo)) {
            return PUBLIC_SCHEMA;
        }
        for (String schema : schemas) {
            for (String tableKey : schemaInfo.getTableNames()) {
                if (tableKey.startsWith(schema + ".")) {
                    return schema;
                }
            }
        }
        return schemas.isEmpty() ? PUBLIC_SCHEMA : schemas.getFirst();
    }

    private static boolean hasTables(String schema, List<String> schemas, SchemaInfo schemaInfo) {
        return schemas.contains(schema) && schemaInfo.getTableNames().stream().anyMatch(t -> t.startsWith(schema + "."));
    }

    /**
     * Auto-discover all non-system schemas. Unlike PostgREST which uses a static
     * db-schemas config, we auto-discover because we serve multiple tenants — each
     * tenant's database may have different schemas. A static list doesn't work
     * in multi-tenant mode. REST clients use Accept-Profile header to select schema.
     * Platform-owned schemas are removed here, at the single discovery layer, so no
     * downstream consumer (type generation, REST, introspection, realtime) can see them.
     */
    List<String> discoverSchemas(JdbcTemplate jdbc) {
        return discoverSchemas(jdbc, databaseType);
    }

    private List<String> discoverSchemas(JdbcTemplate jdbc, String type) {
        List<String> fixed = SqlEngineFactory.fixedSchemas(type);
        if (!fixed.isEmpty()) {
            return fixed; // a file has no catalogue to list: its plugin names the schemas
        }
        String sql = MYSQL.equalsIgnoreCase(type)
                ? PlatformSql.SELECT + "schema_name FROM information_schema.schemata " +
                  "WHERE schema_name NOT IN ('information_schema', 'performance_schema', 'mysql', 'sys') " +
                  "ORDER BY schema_name"
                : PlatformSql.SELECT + "schema_name FROM information_schema.schemata " +
                  "WHERE schema_name NOT LIKE 'pg_%' " +
                  "AND schema_name != 'information_schema' " +
                  "ORDER BY schema_name";
        return reservedSchemas.filter(jdbc.queryForList(sql, String.class));
    }

    /**
     * A project is reflected with the engine its own vault record names; {@code app.database-type} is not
     * consulted. A database that cannot be read fails the request and nothing is cached: an empty schema
     * cached while a restore replaces the database would be served long after it is back (EXC-644).
     */
    Reflection reflectTenant(String orgSlug, String projectId) {
        TenantDatabase database = dataSourceManager.getDatabase(orgSlug, projectId);
        JdbcTemplate tenantJdbc = new JdbcTemplate(database.dataSource());
        String type = database.engine().type();

        SqlEngine engine = SqlEngineFactory.create(type);
        List<String> tenantSchemas;
        SchemaInfo schemaInfo = new SchemaInfo();
        try {
            tenantSchemas = discoverSchemas(tenantJdbc, type);
            loadMultiSchema(schemaInfo, tenantSchemas, engine.schemaLoader(), tenantJdbc);
        } catch (DataAccessException e) {
            log.warn("reflect_tenant_failed tenant={}/{} engine={}: {}", orgSlug, projectId, type, e.getMessage());
            throw new SchemaUnavailableException("The database of " + projectId + " could not be read", e);
        }

        log.info("reflected_tenant tenant={}/{} engine={} tables={}", orgSlug, projectId, type,
                schemaInfo.getTableNames().size());
        return new Reflection(schemaInfo, defaultSchemaOf(type, tenantSchemas, schemaInfo), type, engine,
                SqlEngineFactory.createMutationExecutor(type), tenantProbes(orgSlug, projectId));
    }

    /**
     * Realtime's database probes run on the project's own database, on the pool it has when a probe runs: the schema
     * outlives the pool it was read through, which is retired and closed when it ages out.
     */
    ProbeRunner tenantProbes(String orgSlug, String projectId) {
        return (sql, params) -> Boolean.TRUE.equals(new NamedParameterJdbcTemplate(
                dataSourceManager.getDatabase(orgSlug, projectId).dataSource()).queryForObject(sql, params, Boolean.class));
    }

    /** The configured database's probes. */
    private static ProbeRunner probesOn(JdbcTemplate jdbc) {
        if (jdbc == null) {
            return (sql, params) -> false;
        }
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        return (sql, params) -> Boolean.TRUE.equals(named.queryForObject(sql, params, Boolean.class));
    }

    private void loadMultiSchema(SchemaInfo schemaInfo, List<String> schemaList,
                                 SchemaLoader loader, JdbcTemplate jdbc) {
        new MultiSchemaLoader(reservedSchemas).load(schemaInfo, schemaList, loader, jdbc);
    }
}
