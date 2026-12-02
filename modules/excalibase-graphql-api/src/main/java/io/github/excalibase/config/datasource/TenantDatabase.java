package io.github.excalibase.config.datasource;

import io.github.excalibase.schema.SurfaceNotServedException;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;

import javax.sql.DataSource;

/**
 * A project's database as its vault record names it. A SQL project has a connection pool; a document project has none,
 * only its project id and record, which the document engines are built from.
 */
public record TenantDatabase(DataSource pool, DatabaseEngine engine, String projectId, VaultCredentials document) {

  public TenantDatabase(DataSource pool, DatabaseEngine engine) {
    this(pool, engine, null, null);
  }

  public static TenantDatabase ofDocument(String projectId, VaultCredentials credentials) {
    return new TenantDatabase(null, credentials.engine(), projectId, credentials);
  }

  public boolean isDocument() {
    return document != null;
  }

  /** The SQL pool; a document project has none, so every SQL path refuses it here, with a typed answer. */
  public DataSource dataSource() {
    if (isDocument()) {
      throw new SurfaceNotServedException("A SQL surface is not served for a " + engine.type() + " database");
    }
    return pool;
  }
}
