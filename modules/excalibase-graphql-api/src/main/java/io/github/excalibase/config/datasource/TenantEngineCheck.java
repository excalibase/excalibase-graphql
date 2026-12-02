package io.github.excalibase.config.datasource;

import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.spi.QueryEngineFactory;
import io.github.excalibase.spi.SqlEngineFactory;

import java.util.function.Consumer;
import java.util.function.Predicate;

/** Judges whether this build serves a project's engine: a document engine by its query-engine plugin, any other by its SQL one. */
final class TenantEngineCheck {

  private TenantEngineCheck() {}

  /** The check for the plugins on the classpath. */
  static Consumer<String> installed() {
    return of(QueryEngineFactory::serves, SqlEngineFactory::requireServed);
  }

  static Consumer<String> of(Predicate<String> documentServed, Consumer<String> sqlCheck) {
    return type -> {
      if (DatabaseEngine.documentOf(type) == null) {
        sqlCheck.accept(type);
      } else if (!documentServed.test(type)) {
        throw new IllegalArgumentException("Database type " + type
            + " is not served by this build: use the image that carries the document engine");
      }
    };
  }
}
