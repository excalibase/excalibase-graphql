package io.github.excalibase.config.datasource;

import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.schema.TenantEngineNotServedException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;

/** A project on a document database is cached and judged like any other, but opens no pool. */
@ExtendWith(MockitoExtension.class)
class DocumentTenantManagerTest {

  private static final String ORG = "acme";
  private static final String DOC_PROJECT = "doc-app";
  private static final String SQL_PROJECT = "sql-app";
  private static final String OTHER_DOC_PROJECT = "doc-app-2";
  private static final String COLLECTIONS = "[{\"name\":\"orders\"}]";
  private static final String GATEWAY = "gw.ns.svc";
  private static final String GATEWAY_PORT = "10260";
  private static final String LOGIN = "engine";
  private static final String GATEWAY_CA = "CA-PEM";
  private static final String DOCUMENTDB = "documentdb";
  private static final VaultCredentials DOCUMENT = new VaultCredentials(GATEWAY, GATEWAY_PORT, "app", LOGIN, "pw",
      null, DatabaseEngine.DOCUMENTDB, GATEWAY_CA, COLLECTIONS);
  private static final VaultCredentials SQL = new VaultCredentials("h", "5432", "app", "u", "p");

  @Mock
  private VaultCredentialService vault;
  @Mock
  private DataSource sqlPool;

  private final AtomicInteger poolsBuilt = new AtomicInteger();
  private DynamicDataSourceManager manager;

  @BeforeEach
  void setUp() {
    manager = managerWith(type -> { });
  }

  @AfterEach
  void tearDown() {
    manager.destroy();
  }

  private DynamicDataSourceManager managerWith(Consumer<String> check) {
    return new DynamicDataSourceManager(vault, creds -> {
      poolsBuilt.incrementAndGet();
      return sqlPool;
    }, Duration.ofMinutes(30), Duration.ofMillis(10), check, Clock.systemUTC(), Duration.ofMinutes(1));
  }

  @Test
  @DisplayName("a document project is known and cached with its record and no pool")
  void documentProject_opensNoPool() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);

    TenantDatabase database = manager.getDatabase(ORG, DOC_PROJECT);

    assertEquals(DatabaseEngine.DOCUMENTDB, database.engine());
    assertEquals(DOC_PROJECT, database.projectId());
    assertTrue(database.isDocument());
    assertSame(DOCUMENT, database.document());
    assertNull(database.pool());
    assertEquals(0, poolsBuilt.get());
    assertTrue(manager.isCached(DOC_PROJECT));
  }

  @Test
  @DisplayName("every SQL path refuses a document project with a typed 501, not a null pool")
  void documentProject_sqlPathsFailClosed() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);

    TenantDatabase database = manager.getDatabase(ORG, DOC_PROJECT);

    assertThrows(SurfaceNotServedException.class, () -> manager.getDataSource(ORG, DOC_PROJECT));
    SurfaceNotServedException refused = assertThrows(SurfaceNotServedException.class, database::dataSource);
    assertThat(refused.getMessage()).contains(DOCUMENTDB).doesNotContain(GATEWAY).doesNotContain(DOC_PROJECT);
  }

  @Test
  @DisplayName("evicting, suspending and destroying a document project never touch a pool")
  void documentProject_evictionPathsDoNotThrow() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    when(vault.fetchCredentials(ORG, SQL_PROJECT)).thenReturn(SQL);
    manager.getDatabase(ORG, DOC_PROJECT);
    manager.getDatabase(ORG, SQL_PROJECT);

    manager.evict(DOC_PROJECT);
    manager.getDatabase(ORG, DOC_PROJECT);
    manager.evictNow(DOC_PROJECT);
    assertFalse(manager.isCached(DOC_PROJECT));
    manager.getDatabase(ORG, DOC_PROJECT);
    manager.destroy();
    assertFalse(manager.isCached(DOC_PROJECT));
  }

  @Test
  @DisplayName("a build without the document plugin refuses the project and builds nothing")
  void documentProject_withoutPlugin_isRefused() {
    DynamicDataSourceManager bare = managerWith(type -> {
      throw new IllegalArgumentException("not served: " + type);
    });
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);

    assertThrows(TenantEngineNotServedException.class, () -> bare.getDatabase(ORG, DOC_PROJECT));
    assertThrows(TenantEngineNotServedException.class, () -> bare.getDatabase(ORG, DOC_PROJECT));
    assertEquals(0, poolsBuilt.get());
    bare.destroy();
  }

  @Test
  @DisplayName("the default check serves a document engine only where a document plugin is installed")
  void engineCheck_documentEnginesNeedThePlugin() {
    Consumer<String> withPlugin = TenantEngineCheck.of(type -> true, type -> {
      throw new IllegalArgumentException("sql check must not run for a document engine");
    });
    Consumer<String> withoutPlugin = TenantEngineCheck.of(type -> false, type -> { });

    withPlugin.accept(DOCUMENTDB);
    withPlugin.accept("mongodb");
    assertThrows(IllegalArgumentException.class, () -> withoutPlugin.accept(DOCUMENTDB));
    withoutPlugin.accept("postgres");
  }

  @Test
  @DisplayName("a rotated document record is rebuilt from the vault, not served from the old one")
  void documentProject_rotatedRecord_isReplaced() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
    DynamicDataSourceManager ticking = new DynamicDataSourceManager(vault, creds -> sqlPool, Duration.ofMinutes(30),
        Duration.ofMillis(10), type -> { }, fixedAt(now), Duration.ofMinutes(1));
    VaultCredentials rotated = new VaultCredentials(GATEWAY, GATEWAY_PORT, "app", LOGIN, "new-pw",
        null, DatabaseEngine.DOCUMENTDB, GATEWAY_CA, COLLECTIONS);
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT, rotated);
    assertSame(DOCUMENT, ticking.getDatabase(ORG, DOC_PROJECT).document());

    now.set(now.get().plusSeconds(120));

    assertEquals(rotated, ticking.getDatabase(ORG, DOC_PROJECT).document());
    ticking.destroy();
  }

  private List<DynamicDataSourceManager.DocumentRelease> listen(DynamicDataSourceManager target) {
    List<DynamicDataSourceManager.DocumentRelease> told = new CopyOnWriteArrayList<>();
    target.onDocumentReleased(told::add);
    return told;
  }

  private static DynamicDataSourceManager.DocumentRelease released(VaultCredentials credentials, boolean now) {
    return new DynamicDataSourceManager.DocumentRelease(DOC_PROJECT, credentials, now);
  }

  @Test
  @DisplayName("an evicted document record is told to every listener with its project, to close after the grace period")
  void evict_tellsEveryListenerWithTheProject() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    List<DynamicDataSourceManager.DocumentRelease> first = listen(manager);
    List<DynamicDataSourceManager.DocumentRelease> second = listen(manager);
    manager.getDatabase(ORG, DOC_PROJECT);

    manager.evict(DOC_PROJECT);

    assertThat(first).containsExactly(released(DOCUMENT, false));
    assertThat(second).containsExactly(released(DOCUMENT, false));
  }

  @Test
  @DisplayName("a suspension tells the listeners to stop the project at once")
  void evictNow_tellsTheListenersToCloseAtOnce() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    List<DynamicDataSourceManager.DocumentRelease> told = listen(manager);
    manager.getDatabase(ORG, DOC_PROJECT);

    manager.evictNow(DOC_PROJECT);

    assertThat(told).contains(released(DOCUMENT, true));
  }

  @Test
  @DisplayName("a document record that ages out of the cache is told to the listeners")
  void ttlExpiry_tellsTheListeners() {
    DynamicDataSourceManager shortLived = new DynamicDataSourceManager(vault, creds -> sqlPool, Duration.ofMillis(1),
        Duration.ofMillis(10), type -> { }, Clock.systemUTC(), Duration.ofMinutes(1));
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    List<DynamicDataSourceManager.DocumentRelease> told = listen(shortLived);
    shortLived.getDatabase(ORG, DOC_PROJECT);

    await().atMost(Duration.ofSeconds(5)).until(() -> !shortLived.isCached(DOC_PROJECT));

    assertThat(told).containsExactly(released(DOCUMENT, false));
    shortLived.destroy();
  }

  @Test
  @DisplayName("a rotated record releases the record the old engine was built from, not the new one")
  void rotation_releasesTheOldRecord() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
    DynamicDataSourceManager ticking = new DynamicDataSourceManager(vault, creds -> sqlPool, Duration.ofMinutes(30),
        Duration.ofMillis(10), type -> { }, fixedAt(now), Duration.ofMinutes(1));
    VaultCredentials rotated = new VaultCredentials(GATEWAY, GATEWAY_PORT, "app", LOGIN, "new-pw",
        null, DatabaseEngine.DOCUMENTDB, GATEWAY_CA, COLLECTIONS);
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT, rotated);
    List<DynamicDataSourceManager.DocumentRelease> told = listen(ticking);
    ticking.getDatabase(ORG, DOC_PROJECT);

    now.set(now.get().plusSeconds(120));
    ticking.getDatabase(ORG, DOC_PROJECT);

    assertThat(told).containsExactly(released(DOCUMENT, false));
    ticking.destroy();
  }

  @Test
  @DisplayName("shutting the manager down releases every document record, and a SQL project tells no document listener")
  void destroy_releasesDocumentRecordsOnly() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    when(vault.fetchCredentials(ORG, SQL_PROJECT)).thenReturn(SQL);
    List<DynamicDataSourceManager.DocumentRelease> told = listen(manager);
    manager.getDatabase(ORG, DOC_PROJECT);
    manager.getDatabase(ORG, SQL_PROJECT);

    manager.evictNow(SQL_PROJECT);
    assertThat(told).isEmpty();
    manager.destroy();

    assertThat(told).containsExactly(released(DOCUMENT, false));
  }

  @Test
  @DisplayName("a status check that finds the document project suspended tells the listeners to close at once and refuses")
  void statusCheck_suspendedDocumentProject_closesAtOnce() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
    DynamicDataSourceManager ticking = new DynamicDataSourceManager(vault, creds -> sqlPool, Duration.ofMinutes(30),
        Duration.ofMillis(10), type -> { }, fixedAt(now), Duration.ofMinutes(1));
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT)
        .thenThrow(new UnknownProjectException(DOC_PROJECT));
    List<DynamicDataSourceManager.DocumentRelease> told = listen(ticking);
    ticking.getDatabase(ORG, DOC_PROJECT);

    now.set(now.get().plusSeconds(120));

    assertThrows(UnknownProjectException.class, () -> ticking.getDatabase(ORG, DOC_PROJECT));
    assertThat(told).contains(released(DOCUMENT, true));
    assertFalse(ticking.isCached(DOC_PROJECT));
    ticking.destroy();
  }

  @Test
  @DisplayName("a listener that fails keeps neither the other listeners nor the eviction from running")
  void failingListener_doesNotStopTheOthers() {
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    manager.onDocumentReleased(release -> {
      throw new IllegalStateException("listener broke");
    });
    List<DynamicDataSourceManager.DocumentRelease> told = listen(manager);
    manager.getDatabase(ORG, DOC_PROJECT);

    manager.evictNow(DOC_PROJECT);

    assertThat(told).contains(released(DOCUMENT, true));
    assertFalse(manager.isCached(DOC_PROJECT));
  }

  @Test
  @DisplayName("two document projects keep their own records, and releasing one never releases the other")
  void twoDocumentProjects_neverShareARecord() {
    VaultCredentials other = new VaultCredentials("gw2.ns.svc", GATEWAY_PORT, "other", "engine2", "pw2",
        null, DatabaseEngine.MONGODB, GATEWAY_CA, COLLECTIONS);
    when(vault.fetchCredentials(ORG, DOC_PROJECT)).thenReturn(DOCUMENT);
    when(vault.fetchCredentials(ORG, OTHER_DOC_PROJECT)).thenReturn(other);
    List<DynamicDataSourceManager.DocumentRelease> told = listen(manager);

    assertSame(DOCUMENT, manager.getDatabase(ORG, DOC_PROJECT).document());
    TenantDatabase otherDatabase = manager.getDatabase(ORG, OTHER_DOC_PROJECT);
    assertSame(other, otherDatabase.document());
    assertEquals(OTHER_DOC_PROJECT, otherDatabase.projectId());

    manager.evictNow(DOC_PROJECT);

    assertThat(told).contains(released(DOCUMENT, true))
        .extracting(DynamicDataSourceManager.DocumentRelease::projectId).containsOnly(DOC_PROJECT);
    assertTrue(manager.isCached(OTHER_DOC_PROJECT));
    assertSame(other, manager.getDatabase(ORG, OTHER_DOC_PROJECT).document());
  }

  private static Clock fixedAt(AtomicReference<Instant> now) {
    return new Clock() {
      @Override public ZoneId getZone() { return ZoneOffset.UTC; }
      @Override public Clock withZone(ZoneId zone) { return this; }
      @Override public Instant instant() { return now.get(); }
    };
  }
}
