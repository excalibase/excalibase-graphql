package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;
import io.github.excalibase.cache.TTLCache;
import io.github.excalibase.http.ControlPlaneRead;
import io.github.excalibase.schema.TenantEngineNotServedException;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

public class DynamicDataSourceManager {

  private static final Logger log = LoggerFactory.getLogger(DynamicDataSourceManager.class);
  // Pools are rebuilt from a fresh vault record at this age at the latest, which is
  // how renewed client certificates (and a rotated CA) reach new connections.
  private static final Duration MAX_POOL_AGE = Duration.ofHours(1);
  private final VaultCredentialService vaultService;
  private final Function<VaultCredentials, DataSource> dataSourceFactory;
  // An aged-out pool is closed this long after leaving the cache, so the queries running on it finish:
  // longer than the read timeout, which bounds each of them.
  private static final Duration RETIRE_GRACE = Duration.ofSeconds(90);
  // An open pool's project is asked after at the vault this often. A suspension is announced on NATS and evicts at
  // once; this is the fallback for an announcement that never arrived, so a lost one costs a minute, not the pool's hour.
  private static final Duration STATUS_TTL = Duration.ofMinutes(1);
  // While the vault cannot be reached the last good pool is served this long since its last good check; an answer
  // about the project (404, 409, 423) never is.
  private static final Duration MAX_STALE = Duration.ofMinutes(10);
  // A project on a database this build does not carry stays refused this long, with no vault call and no pool.
  private static final Duration REFUSAL_TTL = Duration.ofMinutes(1);
  private final TTLCache<String, TenantDatabase> cache;
  private final TTLCache<String, TenantEngineNotServedException> refusals = new TTLCache<>(REFUSAL_TTL);
  private final Consumer<String> engineCheck;
  private final Set<HikariDataSource> retiring = ConcurrentHashMap.newKeySet();
  private final ScheduledExecutorService retirer = Executors.newSingleThreadScheduledExecutor(task -> {
    Thread thread = new Thread(task, "tenant-pool-retirer");
    thread.setDaemon(true);
    return thread;
  });
  private final Duration retireGrace;
  private final Clock clock;
  private final Duration statusTtl;
  private final Map<String, Checked> checks = new ConcurrentHashMap<>();
  private final Map<String, StatusCheck> statusChecks = new ConcurrentHashMap<>();
  // Set once at startup where provisioning can wake a project's serverless database; null otherwise.
  private final AtomicReference<SleepingDatabases> sleeping = new AtomicReference<>();
  private final AtomicReference<Consumer<String>> unavailableListener = new AtomicReference<>(projectId -> { });
  private final List<Consumer<DocumentRelease>> documentListeners = new CopyOnWriteArrayList<>();
  // Raised by a NATS reconnect: every check made before it is due again, whatever its age.
  private final AtomicLong recheckGeneration = new AtomicLong();

  /**
   * A document project's record left the cache: whatever was built from exactly this record must close, at once when
   * {@code now} (a suspension), else after its grace period. A suspension is told twice, so listeners are idempotent.
   */
  public record DocumentRelease(String projectId, VaultCredentials credentials, boolean now) {}

  /** What the vault last said about a project, and when: the record its pool was built from. */
  private record Checked(VaultCredentials credentials, Instant at, long generation) {}

  /** A check on its way, and the reconnect generation it was started in. */
  private record StatusCheck(ControlPlaneRead<Void> read, long generation) {}

  /** Production constructor — pools built by {@code dataSourceFactory}, rebuilt at most hourly. */
  public DynamicDataSourceManager(VaultCredentialService vaultService, TenantDataSourceFactory dataSourceFactory,
                                  int ttlMinutes) {
    this(vaultService, dataSourceFactory, maxPoolAge(ttlMinutes));
  }

  /** Test constructor — injectable factory for mock datasources. */
  public DynamicDataSourceManager(VaultCredentialService vaultService,
                                  Function<VaultCredentials, DataSource> dataSourceFactory) {
    this(vaultService, dataSourceFactory, maxPoolAge(30));
  }

  DynamicDataSourceManager(VaultCredentialService vaultService,
                           Function<VaultCredentials, DataSource> dataSourceFactory,
                           Duration poolAge) {
    this(vaultService, dataSourceFactory, poolAge, RETIRE_GRACE);
  }

  DynamicDataSourceManager(VaultCredentialService vaultService,
                           Function<VaultCredentials, DataSource> dataSourceFactory,
                           Duration poolAge, Duration retireGrace) {
    this(vaultService, dataSourceFactory, poolAge, retireGrace, TenantEngineCheck.installed());
  }

  /** {@code engineCheck} throws {@link IllegalArgumentException} for an engine type this build does not serve. */
  DynamicDataSourceManager(VaultCredentialService vaultService,
                           Function<VaultCredentials, DataSource> dataSourceFactory,
                           Duration poolAge, Duration retireGrace, Consumer<String> engineCheck) {
    this(vaultService, dataSourceFactory, poolAge, retireGrace, engineCheck, Clock.systemUTC(), STATUS_TTL);
  }

  /** {@code statusTtl} is how often an open pool's project is asked after again; a test moves {@code clock}. */
  public DynamicDataSourceManager(VaultCredentialService vaultService,
                           Function<VaultCredentials, DataSource> dataSourceFactory,
                           Duration poolAge, Duration retireGrace, Consumer<String> engineCheck,
                           Clock clock, Duration statusTtl) {
    this.clock = clock;
    this.statusTtl = statusTtl;
    this.engineCheck = engineCheck;
    this.vaultService = vaultService;
    this.dataSourceFactory = dataSourceFactory;
    this.retireGrace = retireGrace;
    this.cache = new TTLCache<>(poolAge, this::retire);
  }

  /** A pool that left the cache stops being handed out; it is closed after the grace period, not under a running query. */
  private void retire(TenantDatabase database) {
    tellReleased(database, false);
    if (database.pool() instanceof HikariDataSource hikari && retiring.add(hikari)) {
      retirer.schedule(() -> close(hikari, "closed_expired_datasource"), retireGrace.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  private void tellReleased(TenantDatabase database, boolean now) {
    if (database.isDocument()) {
      DocumentRelease release = new DocumentRelease(database.projectId(), database.document(), now);
      documentListeners.forEach(listener -> tell(listener, release));
    }
  }

  /** One failing listener must not keep the others, or the eviction that called it, from running. */
  private static void tell(Consumer<DocumentRelease> listener, DocumentRelease release) {
    try {
      listener.accept(release);
    } catch (RuntimeException e) {
      log.warn("document_release_listener_failed tenant={}: {}", release.projectId(), e.getMessage());
    }
  }

  private void close(HikariDataSource hikari, String event) {
    if (retiring.remove(hikari) || !hikari.isClosed()) {
      hikari.close();
      log.info("{} pool={}", event, hikari.getPoolName());
    }
  }

  /**
   * Cache key is the opaque {@code projectId} — globally unique, so no composition with
   * {@code orgSlug} needed. {@code orgSlug} is still required to address the vault path
   * {@code projects/{orgSlug}/{projectId}/credentials/...}.
   */
  public DataSource getDataSource(String orgSlug, String projectId) {
    return getDatabase(orgSlug, projectId).dataSource();
  }

  public TenantDatabase getDatabase(String orgSlug, String projectId) {
    TenantEngineNotServedException refused = refusals.get(projectId);
    if (refused != null) {
      throw refused;
    }
    TenantDatabase held = cache.get(projectId);
    if (held != null && statusDue(projectId)) {
      held = recheck(orgSlug, projectId);
    }
    if (held != null) {
      return held;
    }
    try {
      return cache.computeIfAbsent(projectId, key -> {
        SleepingDatabases waking = sleeping.get();
        if (waking != null) {
          waking.refuseWhileWaking(projectId);
        }
        VaultCredentials creds = vaultService.fetchCredentials(orgSlug, projectId);
        requireServed(projectId, creds);
        TenantDatabase opened = open(projectId, creds);
        checks.put(projectId, new Checked(creds, clock.instant(), recheckGeneration.get()));
        return opened;
      });
    } catch (TenantEngineNotServedException e) {
      refusals.put(projectId, e);
      throw e;
    }
  }

  /**
   * Called when a status check finds the project gone, paused or without a database: whatever else streams for it
   * (open sockets are fed by change-data-capture, which never asks the vault) must stop too.
   */
  public void onProjectUnavailable(Consumer<String> listener) {
    unavailableListener.set(listener);
  }

  /**
   * Lets a pool that cannot open, and a connection that is refused, have the project's serverless database woken
   * through provisioning, so the engine reaches a sleeping database as the waker's clients do.
   */
  public void useSleepingDatabases(SleepingDatabases databases) {
    sleeping.set(databases);
  }

  /** Where the project's pool dials, from the record it was built from; empty when it has none or the record is not a dialled address. */
  public Optional<DialTarget> dialTarget(String projectId) {
    Checked checked = checks.get(projectId);
    if (checked == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(new DialTarget(checked.credentials().host(), Integer.parseInt(checked.credentials().port())));
    } catch (NumberFormatException _) {
      return Optional.empty();
    }
  }

  /** The wake of serverless databases the engine uses for connections it routes itself; null when there is none. */
  public SleepingDatabases sleepingDatabases() {
    return sleeping.get();
  }

  /** How long a replaced pool or engine keeps serving the requests already running on it before it is closed. */
  public Duration retireGrace() {
    return retireGrace;
  }

  /** Called whenever a document project's record leaves the cache, for any reason; any number of listeners. */
  public void onDocumentReleased(Consumer<DocumentRelease> listener) {
    documentListeners.add(listener);
  }

  int statusChecksInFlight() {
    return statusChecks.size();
  }

  private boolean statusDue(String projectId) {
    Checked last = checks.get(projectId);
    return last == null
        || last.generation() < recheckGeneration.get()
        || !clock.instant().isBefore(last.at().plus(statusTtl));
  }

  /**
   * Asks the vault again about a project whose pool is open. Unchanged: the pool stays, nothing is rebuilt. Changed:
   * the old pool is retired with the grace period and null comes back, so a new one is built. An answer about the
   * project (404 suspended, 423 paused, 409 no database) evicts the pool and refuses. A vault that cannot be reached
   * keeps the last good pool for up to {@link #MAX_STALE} since its last good check, and while the pool is that
   * recent no request waits long for a vault that says nothing: it is served, and the answer is applied when it comes.
   */
  private TenantDatabase recheck(String orgSlug, String projectId) {
    StatusCheck check = statusChecks.compute(projectId, (key, running) -> {
      if (running != null && running.generation() >= recheckGeneration.get()) {
        return running;
      }
      return statusDue(projectId) ? startCheck(orgSlug, projectId) : null;
    });
    if (check != null && (!recentlyChecked(projectId) || !check.read().unanswered())) {
      check.read().await();
    }
    return cache.get(projectId);
  }

  private StatusCheck startCheck(String orgSlug, String projectId) {
    StatusCheck check = new StatusCheck(new ControlPlaneRead<>(), recheckGeneration.get());
    check.read().start(() -> {
      apply(orgSlug, projectId, check);
      return null;
    }, () -> statusChecks.remove(projectId, check));
    return check;
  }

  /** An eviction drops the check, so a record read before it is not filed against what is built after it. */
  private void apply(String orgSlug, String projectId, StatusCheck check) {
    VaultCredentials fresh;
    try {
      fresh = vaultService.fetchCredentials(orgSlug, projectId);
    } catch (UnknownProjectException | ProjectPausedException | ProjectWithoutDatabaseException answer) {
      evictNow(projectId);
      unavailableListener.get().accept(projectId);
      throw answer;
    } catch (RuntimeException unreachable) {
      keepWhileUnreachable(projectId, unreachable);
      return;
    }
    AtomicBoolean changed = new AtomicBoolean();
    statusChecks.computeIfPresent(projectId, (key, current) -> {
      if (current == check) {
        Checked last = checks.get(projectId);
        if (last != null && last.credentials().equals(fresh)) {
          checks.put(projectId, new Checked(fresh, clock.instant(), check.generation()));
        } else {
          changed.set(true);
        }
      }
      return current;
    });
    if (changed.get()) {
      log.info("tenant_record_changed tenant={}: building a new pool, the old one is retired", projectId);
      evict(projectId);
    }
  }

  /** Whether the last good check is recent enough for the pool to be served through an outage. */
  private boolean recentlyChecked(String projectId) {
    Checked last = checks.get(projectId);
    return last != null && clock.instant().isBefore(last.at().plus(MAX_STALE));
  }

  private void keepWhileUnreachable(String projectId, RuntimeException failure) {
    if (recentlyChecked(projectId)) {
      log.warn("tenant_status_unavailable tenant={}: keeping the last good pool: {}", projectId, failure.getMessage());
      return;
    }
    evict(projectId);
    throw failure;
  }

  /** A SQL project gets a pool; a document project only its record, its engine is built from it elsewhere. */
  private TenantDatabase open(String projectId, VaultCredentials creds) {
    if (creds.engine().isDocument()) {
      log.info("cached_document_record tenant={} engine={} host={} database={}", projectId, creds.engine().type(),
          creds.host(), creds.database());
      return TenantDatabase.ofDocument(projectId, creds);
    }
    log.atInfo().setMessage("created_datasource tenant={} engine={} url={}").addArgument(projectId)
        .addArgument(creds.engine().type()).addArgument(creds::jdbcUrl).log();
    return new TenantDatabase(openPool(projectId, creds), creds.engine());
  }

  /** A pool is opened with its first connection, so a database that is not there fails here, in words naming no host. */
  private DataSource openPool(String projectId, VaultCredentials creds) {
    try {
      return dataSourceFactory.apply(creds);
    } catch (HikariPool.PoolInitializationException e) {
      log.warn("tenant_database_unreachable tenant={} engine={}: {}", projectId, creds.engine().type(), e.getMessage());
      return openAfterWake(projectId, creds, e);
    }
  }

  /** The first connection was refused: a serverless database that slept is woken and tried once more. */
  private DataSource openAfterWake(String projectId, VaultCredentials creds, HikariPool.PoolInitializationException refused) {
    SleepingDatabases databases = sleeping.get();
    if (databases == null || databases.afterConnectFailure(projectId) != SleepingDatabases.Next.RETRY) {
      throw new TenantDatabaseUnreachableException(projectId, refused);
    }
    try {
      return dataSourceFactory.apply(creds);
    } catch (HikariPool.PoolInitializationException again) {
      log.warn("tenant_database_unreachable_after_wake tenant={} engine={}: {}", projectId, creds.engine().type(), again.getMessage());
      throw new TenantDatabaseUnreachableException(projectId, again);
    }
  }

  /** Judged before any pool exists: a build without the engine's driver would fail to build one, in words naming no image. */
  private void requireServed(String projectId, VaultCredentials creds) {
    try {
      engineCheck.accept(creds.engine().type());
    } catch (IllegalArgumentException e) {
      log.warn("tenant_engine_not_served tenant={} engine={}: {}", projectId, creds.engine().type(), e.getMessage());
      throw new TenantEngineNotServedException(projectId, e);
    }
  }

  /**
   * Forgets a project's pool and its refusal: the pool leaves the cache at once and is closed after the grace period,
   * so a query running on it finishes. For a change that does not make the project unservable, such as a rotated
   * credential. The next request reads the vault again.
   */
  public void evict(String cacheKey) {
    refusals.remove(cacheKey);
    statusChecks.remove(cacheKey);
    checks.remove(cacheKey);
    cache.remove(cacheKey);
  }

  /**
   * As {@link #evict}, and the pool is closed now, on the retirer's thread: the NATS dispatcher that calls this must
   * not wait for connections to drain. For a suspension, whose project must stop serving at once (EXC-845).
   */
  public void evictNow(String cacheKey) {
    refusals.remove(cacheKey);
    statusChecks.remove(cacheKey);
    checks.remove(cacheKey);
    TenantDatabase removed = cache.remove(cacheKey);
    if (removed == null) {
      return;
    }
    tellReleased(removed, true);
    if (removed.pool() instanceof HikariDataSource hikari) {
      retirer.execute(() -> close(hikari, "evicted_datasource"));
    }
  }

  /**
   * Marks every project for a vault check on its next request, and forgets the refusals. No pool is closed: a lost
   * NATS connection may have missed a suspension, and the check finds it, while a project that did not change keeps
   * its open pool.
   */
  public void recheckAll() {
    refusals.clear();
    recheckGeneration.incrementAndGet();
  }

  static Duration maxPoolAge(int ttlMinutes) {
    Duration configured = Duration.ofMinutes(ttlMinutes);
    return configured.compareTo(MAX_POOL_AGE) > 0 ? MAX_POOL_AGE : configured;
  }

  public boolean isCached(String cacheKey) {
    return cache.get(cacheKey) != null;
  }

  public void destroy() {
    cache.clear();
    statusChecks.clear();
    checks.clear();
    cache.shutdown();
    refusals.shutdown();
    retirer.shutdownNow();
    List.copyOf(retiring).forEach(pool -> close(pool, "closed_retiring_datasource"));
    if (dataSourceFactory instanceof TenantDataSourceFactory tenantFactory) {
      tenantFactory.close();
    }
    log.info("tenant_datasource_manager_destroyed");
  }
}
