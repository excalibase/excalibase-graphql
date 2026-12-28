package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.http.FakeControlPlane;
import io.github.excalibase.schema.AccessPlans;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.StubbedSchemaManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** An access token whose sign-in is on the list is refused on REST and GraphQL; a new sign-in is not. */
class EndedSessionRefusedTest {

    private static final String PROJECT = "proj_abc";
    private static final String ENDED = "3f1c6f0a-1b2d-4c55-9a11-0d6b2f7e9c01";
    private static final String NEW = "8a0e2b4c-77d1-4f0e-b2aa-5c9d1e3f4a02";

    private ECPrivateKey privateKey;
    private JwtService service;
    private FakeControlPlane platform;
    private RevokedKeys keys;

    @BeforeEach
    void readAList() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        privateKey = (ECPrivateKey) pair.getPrivate();
        platform = new FakeControlPlane();
        platform.answers(200, "{\"keys\":[],\"sessions\":[\"" + ENDED + "\"]}");
        keys = new RevokedKeys(platform.url(), new TokenFileSource(null, "svc"), System::currentTimeMillis,
                new SimpleMeterRegistry());
        keys.refresh();
        service = new JwtService((ECPublicKey) pair.getPublic()).revokedKeys(keys);
    }

    @AfterEach
    void stop() throws IOException {
        service.close();
        platform.close();
    }

    private String token(String user, String sessionId) throws Exception {
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), new JWTClaimsSet.Builder()
                .subject(user)
                .audience("excalibase:" + PROJECT)
                .claim("projectId", PROJECT)
                .claim("role", "user")
                .claim("session_id", sessionId)
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                .build());
        signed.sign(new ECDSASigner(privateKey));
        return signed.serialize();
    }

    /** The status the filter answers with; 200 when the request goes on to the handler. */
    private int status(String path, String bearer) {
        AccessPlans plans = StubbedSchemaManager.withDocument(new SchemaInfo(),
                StubbedSchemaManager.document(PROJECT), (sql, params) -> false);
        MutableHttpRequest<?> request = HttpRequest.POST("/" + PROJECT + path, "");
        request.header("Authorization", "Bearer " + bearer);
        HttpResponse<?> response = new JwtAuthFilter(service, plans)
                .filter(request, MutablePropagatedContext.of(PropagatedContext.empty()));
        return response == null ? 200 : response.code();
    }

    @Test
    @DisplayName("REST and GraphQL answer 401 to the ended sign-in")
    void restAndGraphqlRefuseTheEndedSignIn() throws Exception {
        String old = token("42", ENDED);

        assertThat(status("/graphql", old)).isEqualTo(401);
        assertThat(status("/api/v1/items", old)).isEqualTo(401);
    }

    @Test
    @DisplayName("the same user's new sign-in and another user are served")
    void newSignInAndOtherUsersStay() throws Exception {
        assertThat(status("/graphql", token("42", NEW))).isEqualTo(200);
        assertThat(status("/api/v1/items", token("43", "c4d5e6f7-0000-4000-8000-000000000003"))).isEqualTo(200);
    }

    @Test
    @DisplayName("a verifier the metadata document supplies is held to the ended sign-ins too")
    void documentVerifierRefusesTheEndedSignIn() {
        JwtClaims claims = new JwtClaims("42", PROJECT, "acme", null, "", "user", null, null, 0,
                java.util.Map.of("session_id", ENDED));
        JwtService fromDocument = JwtService.documentOnly()
                .documentVerifier(() -> (token, project) -> claims)
                .revokedKeys(keys);

        assertThatThrownBy(() -> fromDocument.verify("t")).isInstanceOf(JwtVerificationException.class);
    }
}
