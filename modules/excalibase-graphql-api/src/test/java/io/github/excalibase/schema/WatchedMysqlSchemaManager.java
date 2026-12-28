package io.github.excalibase.schema;

import io.github.excalibase.cdc.NatsCDCService;
import io.github.excalibase.config.JwtEnabledSetting;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.permissions.PermissionProvider;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The schema manager as it will behave once a change watcher runs for MySQL projects. A test that names
 * {@value #PROPERTY} gets it, to run what lies behind the refusal; no build of the engine holds this class.
 */
@Context
@Replaces(GraphqlSchemaManager.class)
@Requires(property = WatchedMysqlSchemaManager.PROPERTY, value = "true")
public class WatchedMysqlSchemaManager extends GraphqlSchemaManager {

    public static final String PROPERTY = "test.mysql-change-watcher";

    @Inject
    @SuppressWarnings("PMD.ExcessiveParameterList") // the constructor it replaces, parameter for parameter
    public WatchedMysqlSchemaManager(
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
        super(jdbcTemplate, maxRows, databaseType, maxQueryDepth, schemaTtlMinutes, reservedSchemasConfig,
                natsCDCService, dataSourceManager, permissionProvider, jwtEnabledSetting, capNestedLists);
    }

    @Override
    boolean changeWatcherRuns(String type) {
        return true;
    }
}
