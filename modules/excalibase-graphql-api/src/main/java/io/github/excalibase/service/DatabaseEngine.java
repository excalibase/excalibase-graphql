package io.github.excalibase.service;

/** The database a project runs on, as its vault record names it. */
public enum DatabaseEngine {
  POSTGRES("postgres", "jdbc:postgresql://"),
  MYSQL("mysql", "jdbc:mysql://"),
  SQLITE("sqlite", "jdbc:sqlite:"),
  MONGODB("mongodb", null),
  DOCUMENTDB("documentdb", null);

  private final String type;
  private final String jdbcPrefix;

  DatabaseEngine(String type, String jdbcPrefix) {
    this.type = type;
    this.jdbcPrefix = jdbcPrefix;
  }

  /** The {@code app.database-type} name the engine's dialect is registered under. */
  public String type() {
    return type;
  }

  /** The engine a JDBC URL's driver speaks; anything neither MySQL nor SQLite is Postgres, the default dialect. */
  public static DatabaseEngine ofJdbcUrl(String url) {
    if (url != null && url.startsWith(MYSQL.jdbcPrefix)) {
      return MYSQL;
    }
    return url != null && url.startsWith(SQLITE.jdbcPrefix) ? SQLITE : POSTGRES;
  }

  /** A document database: reached through a query-engine plugin, with no JDBC url and no pool. */
  public boolean isDocument() {
    return jdbcPrefix == null;
  }

  /** The document engine a vault record's {@code engine} names, or null when it names none. */
  public static DatabaseEngine documentOf(String type) {
    for (DatabaseEngine engine : values()) {
      if (engine.isDocument() && engine.type.equals(type)) {
        return engine;
      }
    }
    return null;
  }

  String jdbcPrefix() {
    return jdbcPrefix;
  }
}
