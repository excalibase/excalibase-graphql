package io.github.excalibase.config.ws;

import io.github.excalibase.config.ws.WsSession.CloseStatus;
import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.permissions.PermissionCachePolicy;
import io.github.excalibase.permissions.PermissionVersions;
import io.github.excalibase.permissions.ProvisioningPermissionProvider;
import io.github.excalibase.security.TokenFileSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A permission change whose event was lost: the sweep over the projects with open sockets reads each one's document
 * from the control plane and closes the sockets opened under an older one, also when nothing was cached before.
 */
class OpenSocketPermissionRecheckTest {

    private static final String PROJECT = "p1";

    private FakeControlPlane controlPlane;
    private WsRuntime runtime;
    private OpenSocketStatusSweeper sweeper;

    private static String document(int version) {
        return "{\"projectId\":\"" + PROJECT + "\",\"version\":" + version
                + ",\"tables\":[],\"functions\":[],\"functionPermissions\":[]}";
    }

    @BeforeEach
    void wire() throws IOException {
        controlPlane = new FakeControlPlane();
        ProvisioningPermissionProvider provider = new ProvisioningPermissionProvider(controlPlane.url(),
                new TokenFileSource(null, "svc"), new PermissionCachePolicy(30_000, 300_000, 1_000),
                new SimpleMeterRegistry());
        runtime = WsRuntime.inline();
        sweeper = new OpenSocketStatusSweeper(runtime, projectId -> { },
                new PermissionVersions(provider)::current);
    }

    @AfterEach
    void stop() {
        runtime.stop();
        controlPlane.close();
    }

    private WsSession subscribedUnder(long version) {
        WsSession session = mock(WsSession.class);
        when(session.getId()).thenReturn("s-" + System.nanoTime());
        when(session.isOpen()).thenReturn(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, PROJECT);
        attributes.put(WsRuntime.SESSION_CLIENT_KEY, "1.1.1.1");
        when(session.getAttributes()).thenReturn(attributes);
        runtime.admit(session);
        assertThat(runtime.openedUnder(session, version, runtime.permissionGeneration(session))).isTrue();
        return session;
    }

    @Test
    @DisplayName("with nothing cached and no event, a socket opened under an older document closes at the next sweep")
    void aSocketUnderAnOlderDocumentClosesWithNothingCached() throws IOException {
        WsSession subscribed = subscribedUnder(1);
        controlPlane.answers(200, document(2));

        sweeper.sweep();

        verify(subscribed).close(WsClose.PERMISSIONS_CHANGED);
    }

    @Test
    @DisplayName("a control plane that never answers closes nothing, and the sweep goes on within the read's time limit")
    void aSilentControlPlaneClosesNothingAndTheSweepGoesOn() throws IOException {
        WsSession subscribed = subscribedUnder(1);
        controlPlane.silent();

        long start = System.nanoTime();
        sweeper.sweep();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        verify(subscribed, never()).close(any(CloseStatus.class));
        assertThat(took).as("one sweep over one project").isLessThan(Duration.ofSeconds(12));
    }
}
