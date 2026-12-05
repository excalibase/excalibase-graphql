package io.github.excalibase.config;

import io.github.excalibase.security.CachedDatabaseIds;
import io.github.excalibase.security.DatabaseIds;
import io.github.excalibase.security.TokenFileSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code app.canonical-db-ids} is a switch, off by default: off, a db- id is an id like any other. */
class DatabaseIdsWiringTest {

    private static final TokenFileSource TOKEN = new TokenFileSource(null, "t");
    private static final String PROVISIONING = "http://provisioning/api";

    private static DatabaseIds wired(boolean enabled, String provisioningUrl) {
        return new AppConfig().databaseIds(enabled, provisioningUrl, TOKEN, 50, 10, 100, 30, 2);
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
}
