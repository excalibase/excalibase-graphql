package io.github.excalibase.rls;

import io.github.excalibase.permissions.PermissionVersions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.OptionalLong;

/**
 * EXC-845: a suspended project's database pool, its credentials and its refusals are held for as long as thirty
 * minutes. A change to the project's standing evicts them at once; the routine changes (a permission edit, a DDL)
 * must not, or every edit would close the project's pool.
 */
class PolicyChangeStandingTest {

    private static final String PROJECT = "proj-1";
    private static final String SUBJECT = "policies." + PROJECT + ".changed";
    private static final String BUS = "nats://localhost:4222";

    private final ProjectCacheEvictor routine = mock(ProjectCacheEvictor.class);
    private final ProjectCacheEvictor standing = mock(ProjectCacheEvictor.class);

    private final ProjectCacheEvictor closeAtOnce = mock(ProjectCacheEvictor.class);
    private final ProjectSockets sockets = mock(ProjectSockets.class);

    private final PermissionVersions versions = mock(PermissionVersions.class);

    private PolicyChangeSubscriber subscriber() {
        return new PolicyChangeSubscriber(List.of(routine), List.of(standing), List.of(closeAtOnce), versions, sockets,
                new PolicyChangeSubscriber.NatsSettings(false, BUS, "", "", ""), () -> { });
    }

    private static byte[] event(String kind) {
        return ("{\"projectId\":\"" + PROJECT + "\",\"kind\":\"" + kind + "\",\"op\":\"update\"}").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a suspension evicts the standing holders, before the routine ones, and the routine ones too")
    void suspension_evictsTheStandingHoldersFirst() {
        subscriber().evictFor(SUBJECT, event("suspension"));

        InOrder order = inOrder(standing, routine);
        order.verify(standing).evict(PROJECT);
        order.verify(routine).evict(PROJECT);
    }

    @ParameterizedTest(name = "{0} leaves the standing holders alone")
    @ValueSource(strings = {"permission", "function", "project", "schema"})
    void routineKinds_doNotEvictTheStandingHolders(String kind) {
        subscriber().evictFor(SUBJECT, event(kind));

        verify(routine).evict(PROJECT);
        verify(standing, never()).evict(any());
    }

    @Test
    @DisplayName("a credential rotation evicts the pool built from the old credentials")
    void credential_evictsTheStandingHolders() {
        subscriber().evictFor(SUBJECT, event("credential"));

        verify(standing).evict(PROJECT);
    }

    @ParameterizedTest(name = "[{0}] still evicts everything")
    @ValueSource(strings = {"{\"kind\":\"something-new\"}", "{}", "not json", "", "[]", "{\"kind\":null}", "{\"kind\":7}"})
    void anUnknownOrUnreadableKind_failsSafeAndEvictsEverything(String payload) {
        subscriber().evictFor(SUBJECT, payload.getBytes(StandardCharsets.UTF_8));

        verify(standing).evict(PROJECT);
        verify(routine).evict(PROJECT);
    }

    @Test
    @DisplayName("a message with no payload at all evicts everything")
    void noPayload_evictsEverything() {
        subscriber().evictFor(SUBJECT, null);
        subscriber().evictFor(SUBJECT);

        verify(standing, times(2)).evict(PROJECT);
    }

    @Test
    @DisplayName("a malformed subject evicts nothing, whatever the kind")
    void malformedSubject_evictsNothing() {
        subscriber().evictFor("policies.*.changed", event("suspension"));

        verify(standing, never()).evict(any());
        verify(routine, never()).evict(any());
    }

    @Test
    @DisplayName("a holder that fails does not stop the others, and the failure still surfaces")
    void aFailingStandingHolder_doesNotSkipTheRest() {
        doThrow(new IllegalStateException("pool will not close")).when(standing).evict(PROJECT);

        PolicyChangeSubscriber failing = subscriber();
        byte[] suspension = event("suspension");
        assertThatThrownBy(() -> failing.evictFor(SUBJECT, suspension))
                .isInstanceOf(IllegalStateException.class);
        verify(routine).evict(PROJECT);
    }

    @Test
    @DisplayName("a suspension closes the pool at once, then the standing holders, then the routine ones")
    void suspension_closesThePoolAtOnceFirst() {
        subscriber().evictFor(SUBJECT, event("suspension"));

        InOrder order = inOrder(closeAtOnce, standing, routine);
        order.verify(closeAtOnce).evict(PROJECT);
        order.verify(standing).evict(PROJECT);
        order.verify(routine).evict(PROJECT);
    }

    @Test
    @DisplayName("a credential rotation retires the pool with the grace period: nothing closes at once")
    void credential_doesNotCloseAtOnce() {
        subscriber().evictFor(SUBJECT, event("credential"));

        verify(standing).evict(PROJECT);
        verify(closeAtOnce, never()).evict(any());
    }

    @ParameterizedTest(name = "{0} does not close the pool at once")
    @ValueSource(strings = {"permission", "function", "project", "schema"})
    void routineKinds_doNotCloseAtOnce(String kind) {
        subscriber().evictFor(SUBJECT, event(kind));

        verify(closeAtOnce, never()).evict(any());
    }

    @ParameterizedTest(name = "[{0}] closes the pool at once: a kind that cannot be judged is treated as a suspension")
    @ValueSource(strings = {"{\"kind\":\"something-new\"}", "{}", "not json", "", "[]", "{\"kind\":null}", "{\"kind\":7}"})
    void anUnknownKind_closesAtOnce(String payload) {
        subscriber().evictFor(SUBJECT, payload.getBytes(StandardCharsets.UTF_8));

        verify(closeAtOnce).evict(PROJECT);
    }

    @Test
    @DisplayName("an open socket of a suspended project is closed as unavailable, never settled against its permissions")
    void suspension_closesTheProjectsSockets() {
        when(sockets.hasSockets(PROJECT)).thenReturn(true);

        subscriber().evictFor(SUBJECT, event("suspension"));

        verify(sockets).closeProjectUnavailable(PROJECT);
        verify(sockets, never()).permissionsAre(any(), anyLong());
        verify(sockets, never()).closeForPermissionChange(any());
    }

    @Test
    @DisplayName("a suspension closes the sockets even when a holder failed to evict")
    void suspension_closesTheSocketsEvenWhenAHolderFails() {
        when(sockets.hasSockets(PROJECT)).thenReturn(true);
        doThrow(new IllegalStateException("pool will not close")).when(closeAtOnce).evict(PROJECT);

        PolicyChangeSubscriber failing = subscriber();
        byte[] suspension = event("suspension");
        assertThatThrownBy(() -> failing.evictFor(SUBJECT, suspension)).isInstanceOf(IllegalStateException.class);

        verify(sockets).closeProjectUnavailable(PROJECT);
    }

    @Test
    @DisplayName("an unreadable kind closes the sockets")
    void anUnreadableKind_closesTheSockets() {
        when(sockets.hasSockets(PROJECT)).thenReturn(true);

        subscriber().evictFor(SUBJECT, "not json".getBytes(StandardCharsets.UTF_8));

        verify(sockets).closeProjectUnavailable(PROJECT);
    }

    @Test
    @DisplayName("a project nobody is connected to closes nothing")
    void noSockets_closesNothing() {
        subscriber().evictFor(SUBJECT, event("suspension"));

        verify(sockets, never()).closeProjectUnavailable(any());
    }

    @Test
    @DisplayName("a credential rotation keeps the sockets open")
    void credential_keepsTheSockets() {
        when(sockets.hasSockets(PROJECT)).thenReturn(true);

        when(versions.current(PROJECT)).thenReturn(OptionalLong.of(3));

        subscriber().evictFor(SUBJECT, event("credential"));

        verify(sockets, never()).closeProjectUnavailable(any());
        verify(sockets).permissionsAre(PROJECT, 3);
    }
}
