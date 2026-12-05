package io.github.excalibase.config;

import io.github.excalibase.security.CachedDatabaseIds;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.security.ClientLookups;
import io.github.excalibase.security.DatabaseIdLookupException;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.KnownProjects;
import io.github.excalibase.security.LookupLimiter;
import io.github.excalibase.security.ProjectLookupThrottledException;
import io.github.excalibase.security.UnknownProjectCache;
import io.micronaut.context.ApplicationContext;
import io.github.excalibase.security.TokenFileSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** {@code app.canonical-db-ids} is a switch, off by default: off, a db- id is an id like any other. */
class DatabaseIdsWiringTest {

    private static final TokenFileSource TOKEN = new TokenFileSource(null, "t");
    private static final String PROVISIONING = "http://provisioning/api";

    private static DatabaseIds wired(boolean enabled, String provisioningUrl) {
        return new AppConfig().databaseIds(enabled, provisioningUrl, TOKEN, new LookupLimiter(50, System::nanoTime),
                ClientLookups.perSecond(10, 100), 100);
    }

    @Test
    @DisplayName("off: db- ids pass through untouched and no platform call is possible")
    void offLeavesIdsAlone() {
        DatabaseIds ids = wired(false, PROVISIONING);

        assertThat(ids.keyOf("db-abc", "10.0.0.1")).isEqualTo("db-abc");
        assertThat(ids).isNotInstanceOf(CachedDatabaseIds.class);
    }

    @Test
    @DisplayName("on: db- ids are resolved by the platform")
    void onResolves() {
        assertThat(wired(true, PROVISIONING)).isInstanceOf(CachedDatabaseIds.class);
    }

    @Test
    @DisplayName("on with nothing to resolve them with, the deployment refuses to start")
    void onWithoutProvisioningRefusesToStart() {
        assertThatThrownBy(() -> wired(true, "")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.canonical-db-ids");
    }

    @Test
    @DisplayName("db- and proj- lookups spend one allowance, not one each")
    void dbAndProjLookupsShareTheirAllowance() {
        long[] nanos = {0};
        LookupLimiter shared = new LookupLimiter(1, () -> nanos[0]);
        ClientLookups clients = new ClientLookups(100, 100, () -> nanos[0]);
        AppConfig config = new AppConfig();
        DatabaseIds ids = config.databaseIds(true, "http://127.0.0.1:1/api", TOKEN, shared, clients, 100);
        DynamicDataSourceManager manager = mock(DynamicDataSourceManager.class);
        KnownProjects projects = config.knownProjects("", "http://127.0.0.1:1/api", manager,
                new UnknownProjectCache(10, Duration.ofSeconds(30), () -> nanos[0]), shared, clients);

        assertThatThrownBy(() -> ids.keyOf("db-a", "c")).isInstanceOf(DatabaseIdLookupException.class);
        assertThatThrownBy(() -> ids.keyOf("db-b", "c")).isInstanceOf(DatabaseIdLookupException.class);

        assertThatThrownBy(() -> projects.require("proj-x", "c")).isInstanceOf(ProjectLookupThrottledException.class);
    }

    private static Map<String, Object> engineProperties(Map<String, Object> extra) {
        Map<String, Object> properties = new HashMap<>(Map.of(
                "spring.datasource.url", "jdbc:postgresql://localhost:59999/nonexistent",
                "spring.datasource.username", "fake", "spring.datasource.password", "fake",
                "app.project-id", "test-proj", "app.nats.enabled", "false", "micronaut.server.port", "-1",
                "endpoints.all.port", "-1", "app.security.auth.hmac-secret", "test-hmac-secret-0123456789abcdef0123456789",
                "app.canonical-db-ids", "true"));
        properties.putAll(extra);
        return properties;
    }

    @Test
    @DisplayName("on with nothing to resolve them with, the context does not start")
    void contextRefusesToStart() {
        Map<String, Object> properties = engineProperties(Map.of());

        assertThatThrownBy(() -> ApplicationContext.run(properties).close())
                .hasStackTraceContaining("app.canonical-db-ids");
    }

    @Test
    @DisplayName("the same with authentication off, where nothing else needs the ids: the switch itself starts eagerly")
    void contextRefusesToStartWithAuthenticationOff() {
        Map<String, Object> properties = engineProperties(Map.of(
                "app.security.jwt-enabled", "false", "app.security.insecure-dev-mode", "true"));

        assertThatThrownBy(() -> ApplicationContext.run(properties).close())
                .hasStackTraceContaining("app.canonical-db-ids");
    }
}
