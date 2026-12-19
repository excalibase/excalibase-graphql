package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.access.AccessPlan;
import io.github.excalibase.config.datasource.DatabaseWakingException;
import io.github.excalibase.config.datasource.DynamicDataSourceManager;
import io.github.excalibase.config.datasource.RequestDatabase;
import io.github.excalibase.config.datasource.TenantDatabase;
import io.github.excalibase.config.datasource.TenantDatabaseUnreachableException;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.service.DatabaseEngine;
import io.github.excalibase.service.VaultCredentials;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * On a multi-tenant engine the filter reads the project's database once and carries that record to the handler, which
 * routes by it: the plan, the controllers and the connection routing never look the project up again.
 */
class JwtAuthFilterDatabaseDecisionTest {

    private static final String PROJECT = "proj_abc";

    private static ECPrivateKey privateKey;
    private static JwtService jwtService;

    private final DynamicDataSourceManager databases = mock(DynamicDataSourceManager.class);
    private final AccessPlans plans = mock(AccessPlans.class);
    private final AtomicReference<Optional<TenantDatabase>> seenByPlan = new AtomicReference<>();

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keyPair = generator.generateKeyPair();
        privateKey = (ECPrivateKey) keyPair.getPrivate();
        jwtService = new JwtService((ECPublicKey) keyPair.getPublic()).requireAudience(false, null);
    }

    @BeforeEach
    void planRecordsWhatItWasHanded() {
        when(plans.planFor(any(), any())).thenAnswer(call -> {
            MutablePropagatedContext context = call.getArgument(1);
            seenByPlan.set(RequestDatabase.decided(context.getContext(), PROJECT));
            return mock(AccessPlan.class);
        });
    }

    private static MutableHttpRequest<?> request() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("42").claim("projectId", PROJECT).claim("role", "user")
                .expirationTime(Date.from(Instant.now().plusSeconds(3600))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(privateKey));
        return HttpRequest.POST("/" + PROJECT + "/graphql", "").header("Authorization", "Bearer " + signed.serialize());
    }

    private static TenantDatabase sql() {
        return new TenantDatabase(mock(DataSource.class), DatabaseEngine.POSTGRES);
    }

    private static TenantDatabase document() {
        return TenantDatabase.ofDocument(PROJECT, new VaultCredentials("gw", "10260", "app", "u", "p", null,
                DatabaseEngine.DOCUMENTDB, "CA", "[{\"name\":\"orders\"}]"));
    }

    private record Outcome(HttpResponse<?> refusal, MutablePropagatedContext context) {
        Optional<TenantDatabase> carried() {
            return RequestDatabase.decided(context.getContext(), PROJECT);
        }
    }

    private Outcome run() throws Exception {
        MutablePropagatedContext context = MutablePropagatedContext.of(PropagatedContext.empty());
        HttpResponse<?> refusal = new JwtAuthFilter(jwtService, plans, databases).filter(request(), context);
        return new Outcome(refusal, context);
    }

    @Test
    void aSqlProject_isReadOnce_andThatRecordIsCarriedAndHandedToThePlan() throws Exception {
        TenantDatabase known = sql();
        when(databases.getDatabase(null, PROJECT)).thenReturn(known);

        Outcome outcome = run();

        assertThat(outcome.refusal()).isNull();
        assertThat(outcome.carried()).containsSame(known);
        assertThat(seenByPlan.get()).containsSame(known);
        verify(databases, times(1)).getDatabase(null, PROJECT);
    }

    @Test
    void aDocumentProject_isCarriedAsADocumentDecision_andGoesOnWithoutAGuard() throws Exception {
        TenantDatabase known = document();
        when(databases.getDatabase(null, PROJECT)).thenReturn(known);
        doReturn(null).when(plans).planFor(any(), any());

        Outcome outcome = run();

        assertThat(outcome.refusal()).isNull();
        assertThat(outcome.carried()).containsSame(known);
        assertThat(outcome.context().getContext().find(RequestContextElement.class))
                .hasValueSatisfying(element -> assertThat(element.guard()).isNull());
    }

    @Test
    void aSqlProjectWithNoPlan_isRefused_neverServedWithoutAGuard() throws Exception {
        when(databases.getDatabase(null, PROJECT)).thenReturn(sql());
        doReturn(null).when(plans).planFor(any(), any());

        Outcome outcome = run();

        assertThat(outcome.refusal()).isNotNull();
        assertThat(outcome.refusal().code()).isEqualTo(503);
        assertThat(String.valueOf(outcome.refusal().body())).contains("permissions_unavailable");
    }

    @Test
    void aProjectTheVaultDoesNotKnow_is404_andNoPlanIsMade() throws Exception {
        when(databases.getDatabase(null, PROJECT)).thenThrow(new UnknownProjectException(PROJECT));

        Outcome outcome = run();

        assertThat(outcome.refusal().code()).isEqualTo(404);
        verify(plans, never()).planFor(any(), any());
    }

    @Test
    void aPausedProject_is503Paused() throws Exception {
        when(databases.getDatabase(null, PROJECT)).thenThrow(new ProjectPausedException(PROJECT));

        assertThat(String.valueOf(run().refusal().body())).contains("project_paused");
    }

    @Test
    void anUnreachableDatabase_is503InFixedWords_namingNoHost() throws Exception {
        when(databases.getDatabase(null, PROJECT)).thenThrow(new TenantDatabaseUnreachableException(PROJECT,
                new IllegalStateException("db.ns-x.svc:5432 refused")));

        Outcome outcome = run();

        assertThat(outcome.refusal().code()).isEqualTo(503);
        assertThat(String.valueOf(outcome.refusal().body())).contains("project_unavailable").doesNotContain("db.ns-x");
    }

    @Test
    void aWakingDatabase_is503DatabaseWaking_withARetryAfter_toTheProjectsOwnCaller() throws Exception {
        when(databases.getDatabase(null, PROJECT)).thenThrow(new DatabaseWakingException(PROJECT));

        Outcome outcome = run();

        assertThat(outcome.refusal().code()).isEqualTo(503);
        assertThat(String.valueOf(outcome.refusal().body())).contains("database_waking");
        assertThat(outcome.refusal().getHeaders().get("Retry-After")).isEqualTo("3");
    }

    @Test
    void aWakingDatabase_isNotNamedToACallerWithNoToken_butStillRetryable() throws Exception {
        when(databases.getDatabase(null, PROJECT)).thenThrow(new DatabaseWakingException(PROJECT));
        MutablePropagatedContext context = MutablePropagatedContext.of(PropagatedContext.empty());

        HttpResponse<?> refusal = new JwtAuthFilter(jwtService, plans, databases)
                .filter(HttpRequest.POST("/" + PROJECT + "/graphql", ""), context);

        assertThat(refusal.code()).isEqualTo(503);
        assertThat(String.valueOf(refusal.body())).contains("project_unavailable").doesNotContain("waking");
        assertThat(refusal.getHeaders().get("Retry-After")).isEqualTo("3");
    }

    @Test
    void aSingleDatabaseEngine_decidesNothing_andAsksNoManager() throws Exception {
        MutablePropagatedContext context = MutablePropagatedContext.of(PropagatedContext.empty());

        HttpResponse<?> refusal = new JwtAuthFilter(jwtService, plans).filter(request(), context);

        assertThat(refusal).isNull();
        assertThat(RequestDatabase.decided(context.getContext(), PROJECT)).isEmpty();
        verify(databases, never()).getDatabase(any(), anyString());
    }
}
