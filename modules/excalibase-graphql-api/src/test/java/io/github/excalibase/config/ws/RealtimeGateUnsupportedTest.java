package io.github.excalibase.config.ws;

import io.github.excalibase.config.datasource.DatabaseWakingException;
import io.github.excalibase.config.datasource.TenantDatabaseUnreachableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.ChangeStreamUnavailableException;
import io.github.excalibase.schema.SubscriptionsUnsupportedException;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;
import io.github.excalibase.service.VaultCredentialException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A database without a change stream refuses the subscription at the WebSocket, naming itself. */
class RealtimeGateUnsupportedTest {

    @Test
    void aDatabaseWithoutSubscriptionsRefusesThem() {
        AccessPlans plans = mock(AccessPlans.class);
        when(plans.realtime(any(), any(), any(), any()))
                .thenThrow(new SubscriptionsUnsupportedException("MySQL does not support subscriptions"));
        WsSession session = mock(WsSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "proj_mysql01");
        when(session.getAttributes()).thenReturn(attributes);

        RealtimeGate.Opening opening = RealtimeGate.open(plans, session, "orders", true);

        assertThat(opening.delivery()).isNull();
        assertThat(opening.refusal()).isEqualTo("MySQL does not support subscriptions");
        assertThat(opening.unavailable()).isFalse();
    }

    @Test
    void aServerWhoseBinlogCarriesNoRowsRefusesTheSubscriptionAndKeepsTheReasonsToItself() {
        AccessPlans plans = mock(AccessPlans.class);
        when(plans.realtime(any(), any(), any(), any())).thenThrow(new ChangeStreamUnavailableException(
                List.of("binlog_format must be ROW, or the binlog holds no row to deliver")));
        WsSession session = mock(WsSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "proj_mysql01");
        when(session.getAttributes()).thenReturn(attributes);

        RealtimeGate.Opening opening = RealtimeGate.open(plans, session, "orders", true);

        assertThat(opening.delivery()).isNull();
        assertThat(opening.refusal()).isEqualTo("realtime_unavailable");
        assertThat(opening.unavailable()).isFalse();
    }

    /**
     * The control plane gave no answer or no longer knows the project or its database, or the database took no
     * connection: the socket closes, whatever the database is, and the next sign-in says more.
     */
    @Test
    void aDatabaseThatCannotBeReadIsUnavailableForNow() {
        for (RuntimeException failure : List.of(new VaultCredentialException("no answer from the control plane"),
                new UnknownProjectException("proj_mysql01"), new ProjectWithoutDatabaseException("proj_mysql01"),
                new TenantDatabaseUnreachableException("proj_mysql01", new IllegalStateException("refused")))) {
            AccessPlans plans = mock(AccessPlans.class);
            when(plans.realtime(any(), any(), any(), any())).thenThrow(failure);
            WsSession session = mock(WsSession.class);
            Map<String, Object> attributes = new HashMap<>();
            attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "proj_mysql01");
            when(session.getAttributes()).thenReturn(attributes);

            RealtimeGate.Opening opening = RealtimeGate.open(plans, session, "orders", true);

            assertThat(opening.refusal()).isEqualTo("project_unavailable");
            assertThat(opening.unavailable()).isTrue();
        }
    }

    @Test
    void aPausedProjectIsUnavailableWithItsOwnCode() {
        AccessPlans plans = mock(AccessPlans.class);
        when(plans.realtime(any(), any(), any(), any())).thenThrow(new ProjectPausedException("proj_nap01"));
        WsSession session = mock(WsSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "proj_nap01");
        when(session.getAttributes()).thenReturn(attributes);

        RealtimeGate.Opening opening = RealtimeGate.open(plans, session, "orders", true);

        assertThat(opening.refusal()).isEqualTo("project_paused");
        assertThat(opening.unavailable()).isTrue();
    }

    @Test
    void aDatabaseBeingWokenIsUnavailableWithItsOwnCode() {
        AccessPlans plans = mock(AccessPlans.class);
        when(plans.realtime(any(), any(), any(), any())).thenThrow(new DatabaseWakingException("proj_nap01"));
        WsSession session = mock(WsSession.class);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, "proj_nap01");
        when(session.getAttributes()).thenReturn(attributes);

        RealtimeGate.Opening opening = RealtimeGate.open(plans, session, "orders", true);

        assertThat(opening.refusal()).isEqualTo("database_waking");
        assertThat(opening.unavailable()).isTrue();
    }
}
