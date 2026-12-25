package io.github.excalibase.config.datasource;

import com.zaxxer.hikari.HikariConfig;
import io.github.excalibase.service.DatabaseEngine;

/**
 * The most bytes one answer may take from a database ({@code app.max-answer-bytes} and, for MySQL,
 * {@code app.max-answer-bytes-mysql}), enforced by the drivers so an answer over it is refused while it is read,
 * not after it is held in memory. Postgres counts the rows of one result; MySQL bounds one packet, which every
 * compiled read is, and the engine adds up the rows a write reads back.
 */
public record AnswerLimits(long bytes, long mysqlBytes) {

  public static final long DEFAULT_BYTES = 8L * 1024 * 1024;
  public static final long DEFAULT_MYSQL_BYTES = 12L * 1024 * 1024;
  public static final AnswerLimits DEFAULTS = new AnswerLimits(DEFAULT_BYTES, DEFAULT_MYSQL_BYTES);

  public AnswerLimits {
    if (bytes < 1 || mysqlBytes < 1 || mysqlBytes > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("app.max-answer-bytes and app.max-answer-bytes-mysql must be positive "
          + "(MySQL at most " + Integer.MAX_VALUE + "), got: " + bytes + " and " + mysqlBytes);
    }
  }

  /** Sets the driver's own bound on a pool's connections. */
  void apply(HikariConfig config, DatabaseEngine engine) {
    if (engine == DatabaseEngine.MYSQL) {
      config.addDataSourceProperty("maxAllowedPacket", String.valueOf(mysqlBytes));
    } else if (engine == DatabaseEngine.POSTGRES) {
      config.addDataSourceProperty("maxResultBuffer", String.valueOf(bytes));
    }
  }
}
