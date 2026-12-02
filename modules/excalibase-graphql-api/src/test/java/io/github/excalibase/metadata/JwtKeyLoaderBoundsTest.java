package io.github.excalibase.metadata;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import io.github.excalibase.security.JwksKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** EXC-17: keys read from an identity provider are refreshed within seconds and not trusted past five minutes unrefreshed. */
class JwtKeyLoaderBoundsTest {

    private JwksStub idp;

    @BeforeEach
    void start() {
        idp = new JwksStub();
    }

    @AfterEach
    void stop() {
        idp.close();
    }

    private JwksKeys loadKeys(long[] now) {
        JwtSettings settings = new JwtSettings(idp.jwksUrl(), null, null, null, null, null, null);
        return JwtKeyLoader.keys(settings, () -> now[0]);
    }

    private static List<String> ids(List<JwksKeys.Key> keys) {
        return keys.stream().map(JwksKeys.Key::keyId).toList();
    }

    @Test
    void aKeyTheProviderRotatesInIsPickedUpWithinThirtySecondsNotFifteenMinutes() throws Exception {
        long[] now = {0};
        JwksKeys keys = loadKeys(now);
        RSAKey rotated = new RSAKeyGenerator(2048).keyID("rotated").generate();
        idp.serve(rotated.toPublicJWK());

        now[0] = Duration.ofSeconds(31).toMillis();

        // No key id in the token, so only the TTL (not an unknown-key-id re-read) can bring the new key in.
        assertThat(ids(keys.keysFor(null))).containsExactly("rotated");
    }

    @Test
    void keysThatCannotBeRefreshedForFiveMinutesAreNotTrusted() {
        long[] now = {0};
        JwksKeys keys = loadKeys(now);
        idp.answerKeySetWith(500);

        now[0] = Duration.ofMinutes(5).toMillis() - 1_000;
        assertThat(keys.keysFor(null)).as("inside the bound the held keys still verify").isNotEmpty();

        now[0] = Duration.ofMinutes(5).toMillis() + 1;
        assertThat(keys.keysFor(null)).as("past the bound no key is offered").isEmpty();
    }
}
