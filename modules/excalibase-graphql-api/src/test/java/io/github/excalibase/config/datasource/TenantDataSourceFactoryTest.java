package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariConfig;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.TenantTlsCredentials;
import io.github.excalibase.service.VaultCredentials;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TenantDataSourceFactoryTest {

  private static TestPki pki;

  @TempDir
  Path root;

  @BeforeAll
  static void generatePki(@TempDir Path pkiDir) throws Exception {
    pki = TestPki.generate(pkiDir, "excalibase_app");
  }

  private static VaultCredentials vaultRecord(TenantTlsCredentials tls) {
    return new VaultCredentials("db.svc.cluster.local", "5432", "app", "excalibase_app", "pw", tls);
  }

  private static VaultCredentials mysqlRecord(String serverCa) {
    return new VaultCredentials("db.svc.cluster.local", "3306", "app", "excalibase_app", "pw",
        null, DatabaseEngine.MYSQL, serverCa, null);
  }

  @Test
  @DisplayName("verify-full refuses a record without client certificate material, before any pool exists")
  void verifyFullRefusesPasswordOnlyRecord() throws IOException {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.VERIFY_FULL, 2, root);

    VaultCredentials passwordOnly = vaultRecord(null);

    TenantTlsException refused = assertThrows(TenantTlsException.class, () -> factory.apply(passwordOnly));

    assertEquals("Tenant database record lacks sslcert, sslkey, sslrootcert required by "
        + "app.tenant-db.sslmode=verify-full", refused.getMessage());
    assertEmpty(root);
  }

  @Test
  @DisplayName("verify-full refuses a record missing only the root certificate")
  void verifyFullRefusesPartialRecord() throws IOException {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.VERIFY_FULL, 2, root);
    TenantTlsCredentials noRoot = new TenantTlsCredentials(pki.clientCertificate, pki.clientKey, null);
    VaultCredentials partial = vaultRecord(noRoot);

    TenantTlsException refused = assertThrows(TenantTlsException.class, () -> factory.apply(partial));

    assertEquals("Tenant database record lacks sslrootcert required by app.tenant-db.sslmode=verify-full",
        refused.getMessage());
    assertEmpty(root);
  }

  @Test
  @DisplayName("verify-full points pgjdbc at the written certificate, key and root")
  void verifyFullConnectionProperties() {
    TenantTlsCredentials tls = new TenantTlsCredentials(pki.clientCertificate, pki.clientKey, pki.caCertificate);
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.VERIFY_FULL, 2, root);

    try (TenantTlsFiles files = TenantTlsFiles.write(root, tls)) {
      Properties props = factory.postgresConfig(vaultRecord(tls), files).getDataSourceProperties();

      assertEquals("verify-full", props.getProperty("sslmode"));
      assertEquals(files.clientCertificate().toString(), props.getProperty("sslcert"));
      assertEquals(files.privateKey().toString(), props.getProperty("sslkey"));
      assertEquals(files.rootCertificate().toString(), props.getProperty("sslrootcert"));
    }
  }

  @Test
  @DisplayName("disable connects with the password as before and needs no certificate")
  void disableUsesPasswordOnly() {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.DISABLE, 2, root);

    HikariConfig config = factory.postgresConfig(vaultRecord(null), null);

    assertEquals("disable", config.getDataSourceProperties().getProperty("sslmode"));
    assertFalse(config.getDataSourceProperties().containsKey("sslcert"));
    assertEquals("pw", config.getPassword());
    assertEquals("jdbc:postgresql://db.svc.cluster.local:5432/app", config.getJdbcUrl());
  }

  @ParameterizedTest
  @EnumSource(TenantDbSslMode.class)
  @DisplayName("a MySQL pool verifies the server against the record's CA alone, whatever the Postgres sslmode")
  void mysqlVerifiesServerAgainstRecordCa(TenantDbSslMode sslMode) {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(sslMode, 2, root);

    try (TenantTrustStore trustStore = TenantTrustStore.write(root, pki.caCertificate)) {
      HikariConfig config = factory.mysqlConfig(mysqlRecord(pki.caCertificate), trustStore);
      Properties props = config.getDataSourceProperties();

      assertEquals("jdbc:mysql://db.svc.cluster.local:3306/app", config.getJdbcUrl());
      assertEquals("VERIFY_IDENTITY", props.getProperty("sslMode"));
      assertEquals(trustStore.file().toUri().toString(), props.getProperty("trustCertificateKeyStoreUrl"));
      assertEquals("PKCS12", props.getProperty("trustCertificateKeyStoreType"));
      assertEquals(trustStore.password(), props.getProperty("trustCertificateKeyStorePassword"));
      assertEquals("false", props.getProperty("fallbackToSystemTrustStore"));
      assertFalse(props.containsKey("sslmode"));
      assertFalse(props.containsKey("sslcert"));
      assertEquals("pw", config.getPassword());
      assertEquals("SET SESSION max_execution_time = 54000, time_zone = '+00:00'", config.getConnectionInitSql());
    }
  }

  @ParameterizedTest
  @EnumSource(TenantDbSslMode.class)
  @DisplayName("a MySQL record without a usable sslrootcert gets no pool, whatever the Postgres sslmode")
  void mysqlRecordWithoutRootIsRefused(TenantDbSslMode sslMode) throws IOException {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(sslMode, 2, root);
    String garbage = "-----BEGIN CERTIFICATE-----\nbm90IGEgY2VydA==\n-----END CERTIFICATE-----\n";

    for (String unusable : new String[] {null, " ", "not pem", garbage}) {
      VaultCredentials record = mysqlRecord(unusable);
      TenantTlsException refused = assertThrows(TenantTlsException.class, () -> factory.apply(record));
      assertTrue(refused.getMessage().contains("sslrootcert"), refused.getMessage());
    }
    assertEmpty(root);
  }

  @Test
  @DisplayName("verify-full asks a MySQL record for no client certificate: MySQL logins use passwords over TLS")
  void verifyFullMysqlRecordNeedsNoCertificate() {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.VERIFY_FULL, 2, root);

    assertFalse(factory.needsCertificates(mysqlRecord(pki.caCertificate)));
    assertTrue(factory.needsCertificates(vaultRecord(null)));
  }

  @Test
  @DisplayName("the default factory keeps its material in a private per-process directory it removes on close")
  void privateRootIsRemovedOnClose() {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.VERIFY_FULL, 2);
    Path privateRoot = factory.root();
    assertTrue(Files.isDirectory(privateRoot));

    factory.close();

    assertFalse(Files.exists(privateRoot));
  }

  @Test
  @DisplayName("a Postgres pool bounds connect, login and every read so a server that stops answering fails the request")
  void postgresPoolBoundsConnectAndReads() {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.DISABLE, 2, root,
        TenantDataSourceFactory.DEFAULT_READ_TIMEOUT);

    HikariConfig config = factory.postgresConfig(vaultRecord(null), null);
    Properties props = config.getDataSourceProperties();

    assertEquals(Duration.ofSeconds(60), TenantDataSourceFactory.DEFAULT_READ_TIMEOUT);
    assertEquals("60", props.getProperty("socketTimeout"));
    assertEquals("10", props.getProperty("connectTimeout"));
    assertEquals("10", props.getProperty("loginTimeout"));
    assertEquals(10_000, config.getConnectionTimeout());
    assertEquals(2_000, config.getValidationTimeout());
  }

  @Test
  @DisplayName("a MySQL pool bounds connect and every read, in milliseconds as Connector/J expects")
  void mysqlPoolBoundsConnectAndReads() {
    TenantDataSourceFactory factory = new TenantDataSourceFactory(TenantDbSslMode.DISABLE, 2, root,
        Duration.ofSeconds(45));

    try (TenantTrustStore trustStore = TenantTrustStore.write(root, pki.caCertificate)) {
      HikariConfig config = factory.mysqlConfig(mysqlRecord(pki.caCertificate), trustStore);
      Properties props = config.getDataSourceProperties();

      assertEquals("45000", props.getProperty("socketTimeout"));
      assertEquals("10000", props.getProperty("connectTimeout"));
      assertEquals(2_000, config.getValidationTimeout());
    }
  }

  @Test
  @DisplayName("a read cap under one second is refused rather than rounded to none")
  void readCapUnderOneSecondIsRefused() {
    Duration tooShort = Duration.ofMillis(500);
    assertThrows(IllegalArgumentException.class,
        () -> new TenantDataSourceFactory(TenantDbSslMode.DISABLE, 2, root, tooShort));
  }

  @Test
  @DisplayName("every pool bounds the bytes of one answer: 8 MiB on Postgres, 12 MiB on MySQL, or what is set")
  void poolsBoundTheAnswerSize() {
    TenantDataSourceFactory defaults = new TenantDataSourceFactory(TenantDbSslMode.DISABLE, 2, root);
    TenantDataSourceFactory set = new TenantDataSourceFactory(TenantDbSslMode.DISABLE, 2,
        TenantDataSourceFactory.DEFAULT_READ_TIMEOUT, new AnswerLimits(1_000, 2_000));

    try (TenantTrustStore trustStore = TenantTrustStore.write(root, pki.caCertificate)) {
      assertEquals("8388608", defaults.postgresConfig(vaultRecord(null), null)
          .getDataSourceProperties().getProperty("maxResultBuffer"));
      assertEquals("12582912", defaults.mysqlConfig(mysqlRecord(pki.caCertificate), trustStore)
          .getDataSourceProperties().getProperty("maxAllowedPacket"));
      assertEquals("1000", set.postgresConfig(vaultRecord(null), null)
          .getDataSourceProperties().getProperty("maxResultBuffer"));
      assertEquals("2000", set.mysqlConfig(mysqlRecord(pki.caCertificate), trustStore)
          .getDataSourceProperties().getProperty("maxAllowedPacket"));
    }
  }

  @Test
  @DisplayName("a limit that is not positive stops the start")
  void answerLimitMustBePositive() {
    assertThrows(IllegalArgumentException.class, () -> new AnswerLimits(0, 1));
    assertThrows(IllegalArgumentException.class, () -> new AnswerLimits(1, 0));
  }

  private static void assertEmpty(Path dir) throws IOException {
    try (Stream<Path> entries = Files.list(dir)) {
      assertEquals(0, entries.count());
    }
  }
}
