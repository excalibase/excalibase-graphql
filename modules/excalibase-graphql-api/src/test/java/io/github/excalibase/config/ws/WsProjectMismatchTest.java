package io.github.excalibase.config.ws;

import io.github.excalibase.security.FilterErrors;
import io.github.excalibase.security.JwtService;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.cors.ProjectCorsConfigurationSource;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.security.KeyPair;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A socket whose token is for another project is refused as an upgrade to an unknown project is, naming nothing. */
class WsProjectMismatchTest {

    private static final String PATH_PROJECT = "proj_path";
    private static final String TOKEN_PROJECT = "proj_token";

    private static ECPrivateKey privateKey;
    private static JwtService verifier;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        privateKey = (ECPrivateKey) pair.getPrivate();
        verifier = new JwtService((ECPublicKey) pair.getPublic()).requireAudience(true, "excalibase:");
    }

    private static String tokenOf(String project) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("42").claim("projectId", project)
                .claim("role", "user").audience("excalibase:" + project).expirationTime(Date.from(Instant.now().plusSeconds(3600))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(privateKey));
        return signed.serialize();
    }

    private HttpResponse<?> upgrade(String project, String token) {
        WsHandshakeFilter filter = new WsHandshakeFilter(new ProjectCorsConfigurationSource(
                request -> List.of(), ProjectCorsConfigurationSource.configFor(List.of())), verifier);
        MutableHttpRequest<?> request = HttpRequest.GET("/" + project + "/graphql")
                .header("Host", "api.excalibase.io").header("Upgrade", "websocket")
                .header("Authorization", "Bearer " + token);
        return filter.filter(request);
    }

    @Test
    @DisplayName("an upgrade carrying another project's token is the unknown-project 404, without a reason header")
    void handshakeMismatch_isTheUnknownProjectAnswer() throws Exception {
        HttpResponse<?> unknown = FilterErrors.write(HttpStatus.NOT_FOUND, "Project not found", "project_not_found");

        HttpResponse<?> refused = upgrade(PATH_PROJECT, tokenOf(TOKEN_PROJECT));

        assertThat(refused.code()).isEqualTo(404);
        assertThat(refused.body()).isEqualTo(unknown.body());
        assertThat(refused.getHeaders().asMap()).isEqualTo(unknown.getHeaders().asMap());
    }

    @Test
    @DisplayName("control: an upgrade carrying the path project's own token goes on")
    void handshakeMatch_goesOn() throws Exception {
        assertThat(upgrade(PATH_PROJECT, tokenOf(PATH_PROJECT))).isNull();
    }

    @Test
    @DisplayName("a connection_init token for another project is refused with the unknown-project words")
    void connectionInitMismatch_namesNothing() throws Exception {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(GraphQLWebSocketHandler.SESSION_PROJECT_KEY, PATH_PROJECT);
        Map<String, Object> payload = Map.of("Authorization", "Bearer " + tokenOf(TOKEN_PROJECT));

        assertThatThrownBy(() -> WsSessionAuth.onConnectionInit(verifier, true, payload, attributes))
                .isInstanceOfSatisfying(WsSessionAuth.Failure.class, failure -> {
                    assertThat(failure.getMessage()).isEqualTo("Project not found");
                    assertThat(failure.code()).isEqualTo("project_not_found");
                });
    }
}
