package io.github.excalibase.config.ws;

import io.github.excalibase.cors.ProjectCorsConfigurationSource;
import io.github.excalibase.security.SecurityConstants;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A socket opened on a db- path belongs to the database's internal key, the project every other layer routes by. */
class WsHandshakeCanonicalIdTest {

    private static final String KEY = "proj-abc";
    private static final String ORIGIN = "https://app.example.com";

    @Test
    @DisplayName("the session project and the origin check use the checked key, not the db- segment")
    void sessionBelongsToTheKey() {
        List<String> askedForOrigins = new ArrayList<>();
        ProjectCorsConfigurationSource source = new ProjectCorsConfigurationSource(project -> {
            askedForOrigins.add(project);
            return List.of(ORIGIN);
        }, ProjectCorsConfigurationSource.configFor(List.of()));
        MutableHttpRequest<?> upgrade = HttpRequest.GET("/db-abc/api/v1/realtime")
                .header("Host", "api.excalibase.io").header("Upgrade", "websocket").header("Origin", ORIGIN);
        upgrade.getAttributes().put(SecurityConstants.PROJECT_ATTR, KEY);

        assertThat(new WsHandshakeFilter(source, null).filter(upgrade)).isNull();

        Map<String, Object> attributes = RealtimeWsEndpoint.attributes(upgrade);
        assertThat(attributes).containsEntry(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, KEY);
        assertThat(askedForOrigins).containsExactly(KEY);
    }
}
