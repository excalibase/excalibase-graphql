package io.github.excalibase.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.excalibase.schema.SchemaInfo;
import io.github.excalibase.schema.StubbedSchemaManager;
import io.micronaut.core.propagation.MutablePropagatedContext;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/** A token minted for a database's internal key is good on that database's db- path, and only there. */
class JwtAuthFilterCanonicalIdTest {

    private static final String KEY = "proj_abc";
    private static final String OTHER_KEY = "proj_other";

    private static ECPrivateKey privateKey;
    private static JwtService jwtService;

    @BeforeAll
    static void setup() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keyPair = generator.generateKeyPair();
        privateKey = (ECPrivateKey) keyPair.getPrivate();
        jwtService = new JwtService((ECPublicKey) keyPair.getPublic()).requireAudience(false, null);
    }

    private static String token(String projectId) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("42").claim("projectId", projectId)
                .claim("role", "user").expirationTime(Date.from(Instant.now().plusSeconds(3600))).build();
        SignedJWT signed = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
        signed.sign(new ECDSASigner(privateKey));
        return signed.serialize();
    }

    private static HttpResponse<?> run(String tokenProject, String checkedKey) throws Exception {
        MutableHttpRequest<?> request = HttpRequest.POST("/db-abc/graphql", "")
                .header("Authorization", "Bearer " + token(tokenProject));
        request.getAttributes().put(SecurityConstants.PROJECT_ATTR, checkedKey);
        var plans = StubbedSchemaManager.withDocument(new SchemaInfo(), StubbedSchemaManager.document(KEY),
                (sql, params) -> false);
        return new JwtAuthFilter(jwtService, plans).filter(request, MutablePropagatedContext.of(PropagatedContext.empty()));
    }

    @Test
    @DisplayName("the token of the key is accepted on the db- path of the same database")
    void keyTokenOnDbPath() throws Exception {
        assertThat(run(KEY, KEY)).isNull();
    }

    @Test
    @DisplayName("the token of another database is refused on a db- path")
    void otherTokenOnDbPath() throws Exception {
        HttpResponse<?> refused = run(OTHER_KEY, KEY);

        assertThat(refused.code()).isEqualTo(403);
    }
}
