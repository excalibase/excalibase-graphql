package io.github.excalibase.config.datasource;

import io.github.excalibase.schema.TenantEngineNotServedException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentialService;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DynamicDataSourceManagerTest {

  @Mock
  private VaultCredentialService vaultService;

  @Mock
  private DataSource mockDataSource;

  @Mock
  private DataSource mockDataSourceB;

  private DynamicDataSourceManager manager;

  private static final VaultCredentials CREDS = new VaultCredentials(
      "localhost", "5432", "app_db", "excalibase_app", "secret"
  );

  @BeforeEach
  void setUp() {
    // Use mock factory that returns mock datasources instead of real HikariDataSource
    manager = new DynamicDataSourceManager(vaultService, creds -> mockDataSource);
  }

  @Test
  @DisplayName("getDataSource fetches credentials from vault on cache miss")
  void getDataSource_cacheMiss_fetchesFromVault() {
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);

    DataSource ds = manager.getDataSource("duc-corp", "app-a");

    assertNotNull(ds);
    verify(vaultService, times(1)).fetchCredentials("duc-corp", "app-a");
  }

  @Test
  @DisplayName("a project's database carries the engine its vault record names")
  void getDatabase_carriesTheRecordEngine() {
    when(vaultService.fetchCredentials("duc-corp", "app-m")).thenReturn(new VaultCredentials(
        "localhost", "3306", "app_db", "excalibase_app", "secret", null, DatabaseEngine.MYSQL));
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);

    TenantDatabase mysql = manager.getDatabase("duc-corp", "app-m");
    TenantDatabase postgres = manager.getDatabase("duc-corp", "app-a");

    assertEquals(DatabaseEngine.MYSQL, mysql.engine());
    assertSame(mockDataSource, mysql.dataSource());
    assertEquals(DatabaseEngine.POSTGRES, postgres.engine());
  }

  @Test
  @DisplayName("getDataSource returns cached datasource on cache hit")
  void getDataSource_cacheHit_doesNotFetchAgain() {
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);

    DataSource first = manager.getDataSource("duc-corp", "app-a");
    DataSource second = manager.getDataSource("duc-corp", "app-a");

    assertSame(first, second);
    verify(vaultService, times(1)).fetchCredentials("duc-corp", "app-a");
  }

  @Test
  @DisplayName("getDataSource creates separate datasources for different tenants")
  void getDataSource_differentTenants_separateDataSources() {
    var credsB = new VaultCredentials("localhost", "5433", "app_b", "excalibase_app", "other");
    // Use a factory that returns different datasources based on credentials
    var managerMulti = new DynamicDataSourceManager(vaultService, creds ->
        creds.database().equals("app_db") ? mockDataSource : mockDataSourceB);

    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);
    when(vaultService.fetchCredentials("duc-corp", "app-b")).thenReturn(credsB);

    DataSource dsA = managerMulti.getDataSource("duc-corp", "app-a");
    DataSource dsB = managerMulti.getDataSource("duc-corp", "app-b");

    assertNotSame(dsA, dsB);
    verify(vaultService).fetchCredentials("duc-corp", "app-a");
    verify(vaultService).fetchCredentials("duc-corp", "app-b");
  }

  @Test
  @DisplayName("evict removes cached datasource by projectId")
  void evict_removesCachedEntry() {
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);

    manager.getDataSource("duc-corp", "app-a");
    manager.evict("app-a");
    manager.getDataSource("duc-corp", "app-a");

    verify(vaultService, times(2)).fetchCredentials("duc-corp", "app-a");
  }

  @Test
  @DisplayName("evictAll forgets every project, so each is read from the vault again")
  void evictAll_removesEveryCachedEntry() {
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);
    when(vaultService.fetchCredentials("duc-corp", "app-b")).thenReturn(CREDS);
    manager.getDataSource("duc-corp", "app-a");
    manager.getDataSource("duc-corp", "app-b");

    manager.evictAll();

    assertFalse(manager.isCached("app-a"));
    assertFalse(manager.isCached("app-b"));
    manager.getDataSource("duc-corp", "app-a");
    verify(vaultService, times(2)).fetchCredentials("duc-corp", "app-a");
  }

  @Test
  @DisplayName("evict also forgets a refusal, so a project served again is not refused for a minute")
  void evict_forgetsTheRefusal() {
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);
    AtomicInteger checks = new AtomicInteger();
    DynamicDataSourceManager refusing = new DynamicDataSourceManager(vaultService, creds -> mockDataSource,
        Duration.ofMinutes(30), Duration.ofSeconds(90), type -> {
          if (checks.incrementAndGet() == 1) {
            throw new IllegalArgumentException("engine not carried by this build");
          }
        });
    assertThrows(TenantEngineNotServedException.class, () -> refusing.getDataSource("duc-corp", "app-a"));
    assertThrows(TenantEngineNotServedException.class, () -> refusing.getDataSource("duc-corp", "app-a"));
    assertEquals(1, checks.get(), "the refusal is remembered");

    refusing.evict("app-a");

    assertNotNull(refusing.getDataSource("duc-corp", "app-a"));
  }

  @Test
  @DisplayName("getDataSource keys cache by projectId alone (globally unique opaque ref)")
  void getDataSource_keysCacheByProjectIdOnly() {
    when(vaultService.fetchCredentials("org-x", "proj-y")).thenReturn(CREDS);

    manager.getDataSource("org-x", "proj-y");

    assertTrue(manager.isCached("proj-y"));
    assertFalse(manager.isCached("proj-z"));
  }

  @Test
  @DisplayName("destroy clears all cached datasources")
  void destroy_clearsCache() {
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);

    manager.getDataSource("duc-corp", "app-a");
    assertTrue(manager.isCached("app-a"));

    manager.destroy();

    assertFalse(manager.isCached("app-a"));
  }

  @Test
  @DisplayName("pools live at most one hour, so a renewed certificate is picked up within the hour")
  void poolAgeIsCappedAtOneHour() {
    assertEquals(Duration.ofMinutes(30), DynamicDataSourceManager.maxPoolAge(30));
    assertEquals(Duration.ofMinutes(60), DynamicDataSourceManager.maxPoolAge(60));
    assertEquals(Duration.ofMinutes(60), DynamicDataSourceManager.maxPoolAge(240));
  }

  @Test
  @DisplayName("an aged-out pool is rebuilt from a freshly fetched record")
  void agedOutPoolIsRebuiltFromRenewedRecord() {
    var renewed = new VaultCredentials("localhost", "5432", "app_db", "excalibase_app", "renewed");
    List<VaultCredentials> built = new CopyOnWriteArrayList<>();
    var ageing = new DynamicDataSourceManager(vaultService, creds -> {
      built.add(creds);
      return creds == CREDS ? mockDataSource : mockDataSourceB;
    }, Duration.ofMillis(50));
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS, renewed);

    assertSame(mockDataSource, ageing.getDataSource("duc-corp", "app-a"));
    await().atMost(Duration.ofSeconds(5))
        .until(() -> ageing.getDataSource("duc-corp", "app-a") == mockDataSourceB);

    assertEquals(List.of(CREDS, renewed), built);
    verify(vaultService, times(2)).fetchCredentials("duc-corp", "app-a");
  }

  @Test
  @DisplayName("a MySQL CA re-filed in vault reaches the next pool, which trusts the new CA")
  void agedOutMysqlPoolTrustsRefiledCa() {
    var original = new VaultCredentials("localhost", "3306", "app_db", "excalibase_app", "secret", null,
        DatabaseEngine.MYSQL, "OLD-CA-PEM");
    var refiled = new VaultCredentials("localhost", "3306", "app_db", "excalibase_app", "secret", null,
        DatabaseEngine.MYSQL, "NEW-CA-PEM");
    List<String> trustedCas = new CopyOnWriteArrayList<>();
    var ageing = new DynamicDataSourceManager(vaultService, creds -> {
      trustedCas.add(creds.serverCa());
      return creds == original ? mockDataSource : mockDataSourceB;
    }, Duration.ofMillis(50));
    when(vaultService.fetchCredentials("duc-corp", "app-m")).thenReturn(original, refiled);

    assertSame(mockDataSource, ageing.getDataSource("duc-corp", "app-m"));
    await().atMost(Duration.ofSeconds(5))
        .until(() -> ageing.getDataSource("duc-corp", "app-m") == mockDataSourceB);

    assertEquals(List.of("OLD-CA-PEM", "NEW-CA-PEM"), trustedCas);
  }

  @Test
  @DisplayName("an aged-out pool is closed after a grace period, not under the queries still running on it")
  void agedOutPoolIsClosedAfterTheGracePeriod() {
    var config = new com.zaxxer.hikari.HikariConfig();
    config.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/none");
    config.setUsername("u");
    config.setPassword("p");
    config.setInitializationFailTimeout(-1);
    var retiring = new com.zaxxer.hikari.HikariDataSource(config);
    var ageing = new DynamicDataSourceManager(vaultService,
        creds -> creds == CREDS ? retiring : mockDataSourceB, Duration.ofMillis(50), Duration.ofSeconds(1));
    var renewed = new VaultCredentials("localhost", "5432", "app_db", "excalibase_app", "renewed");
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS, renewed);

    ageing.getDataSource("duc-corp", "app-a");
    await().atMost(Duration.ofSeconds(5)).until(() -> ageing.getDataSource("duc-corp", "app-a") == mockDataSourceB);

    assertFalse(retiring.isClosed(), "closed while queries may still be running on it");
    await().atMost(Duration.ofSeconds(5)).until(retiring::isClosed);
    ageing.destroy();
  }

  @Test
  @DisplayName("a project on an engine this build does not carry is refused before a pool is built, and the refusal is cached")
  void getDatabase_unservedEngine_isRefusedBeforeAPoolAndCached() {
    var pools = new AtomicInteger();
    var slim = new DynamicDataSourceManager(vaultService, creds -> {
      pools.incrementAndGet();
      return mockDataSource;
    }, Duration.ofMinutes(30), Duration.ofSeconds(90), type -> {
      if (type.equals("mysql")) {
        throw new IllegalArgumentException("This engine build serves only postgres, not mysql. Use the mysql image");
      }
    });
    when(vaultService.fetchCredentials("duc-corp", "app-m")).thenReturn(new VaultCredentials(
        "localhost", "3306", "app_db", "excalibase_app", "secret", null, DatabaseEngine.MYSQL));

    var first = assertThrows(TenantEngineNotServedException.class, () -> slim.getDatabase("duc-corp", "app-m"));
    assertThrows(TenantEngineNotServedException.class, () -> slim.getDatabase("duc-corp", "app-m"));

    assertEquals(0, pools.get(), "no pool is built for an engine the build cannot serve");
    verify(vaultService, times(1)).fetchCredentials("duc-corp", "app-m");
    assertFalse(first.getMessage().contains("image"), "the client message carries no image or internal detail");
    assertFalse(first.getMessage().contains("jdbc"), "the client message carries no connection detail");
    slim.destroy();
  }

  @Test
  @DisplayName("a project on a served engine still gets its pool when another project was refused")
  void getDatabase_servedEngine_unaffectedByARefusedProject() {
    var slim = new DynamicDataSourceManager(vaultService, creds -> mockDataSource, Duration.ofMinutes(30),
        Duration.ofSeconds(90), type -> {
          if (type.equals("mysql")) {
            throw new IllegalArgumentException("not served");
          }
        });
    when(vaultService.fetchCredentials("duc-corp", "app-m")).thenReturn(new VaultCredentials(
        "localhost", "3306", "app_db", "excalibase_app", "secret", null, DatabaseEngine.MYSQL));
    when(vaultService.fetchCredentials("duc-corp", "app-a")).thenReturn(CREDS);

    assertThrows(TenantEngineNotServedException.class, () -> slim.getDatabase("duc-corp", "app-m"));

    assertSame(mockDataSource, slim.getDatabase("duc-corp", "app-a").dataSource());
    slim.destroy();
  }
}
