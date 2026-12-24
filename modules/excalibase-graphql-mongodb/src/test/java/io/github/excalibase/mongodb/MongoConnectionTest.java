package io.github.excalibase.mongodb;

import com.mongodb.AuthenticationMechanism;
import com.mongodb.MongoClientSettings;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterConnectionMode;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A connection given as named settings, never as a URI string a credential could bend. */
class MongoConnectionTest {

    private static final String GATEWAY = "app-gateway.ns.svc";
    private static final String TRICKY_PASSWORD = "p+@:/%?#x";

    private static Map<String, Object> explicit() throws NoSuchAlgorithmException {
        Map<String, Object> settings = new HashMap<>();
        settings.put("host", GATEWAY);
        settings.put("port", 10260);
        settings.put("username", "engine@app");
        settings.put("password", TRICKY_PASSWORD);
        settings.put("sslContext", SSLContext.getDefault());
        settings.put("database", "app");
        return settings;
    }

    @Test
    void namedSettings_buildAVerifiedTlsClientWithTheCredentialAsGiven() throws Exception {
        Map<String, Object> settings = explicit();
        settings.put("authSource", "admin");

        MongoClientSettings client = MongoConnection.settings(settings, 5_000);

        assertThat(client.getCredential()).isNotNull();
        assertThat(client.getCredential().getUserName()).isEqualTo("engine@app");
        assertThat(client.getCredential().getPassword()).isEqualTo(TRICKY_PASSWORD.toCharArray());
        assertThat(client.getCredential().getSource()).isEqualTo("admin");
        assertThat(client.getCredential().getAuthenticationMechanism()).isEqualTo(AuthenticationMechanism.SCRAM_SHA_256);
        assertThat(client.getClusterSettings().getHosts()).containsExactly(new ServerAddress(GATEWAY, 10260));
        assertThat(client.getClusterSettings().getMode()).isEqualTo(ClusterConnectionMode.SINGLE);
        assertThat(client.getSslSettings().isEnabled()).isTrue();
        assertThat(client.getSslSettings().isInvalidHostNameAllowed()).isFalse();
        assertThat(client.getSslSettings().getContext()).isSameAs(settings.get("sslContext"));
        assertThat(client.getConnectionPoolSettings().getMaxSize()).isEqualTo(MongoConnection.DEFAULT_MAX_POOL_SIZE);
    }

    @Test
    void theDefaults_areTheDatabaseAsAuthSourceAndAPoolOfFour() throws Exception {
        Map<String, Object> settings = explicit();

        MongoClientSettings client = MongoConnection.settings(settings, 5_000);

        assertThat(client.getCredential().getSource()).isEqualTo("app");
        assertThat(MongoConnection.DEFAULT_MAX_POOL_SIZE).isEqualTo(4);
    }

    @Test
    void aPoolSizeAndScramSha1_areTakenWhenGiven() throws Exception {
        Map<String, Object> settings = explicit();
        settings.put("maxPoolSize", 2);
        settings.put("authMechanism", "SCRAM-SHA-1");
        settings.put("directConnection", false);

        MongoClientSettings client = MongoConnection.settings(settings, 5_000);

        assertThat(client.getConnectionPoolSettings().getMaxSize()).isEqualTo(2);
        assertThat(client.getCredential().getAuthenticationMechanism()).isEqualTo(AuthenticationMechanism.SCRAM_SHA_1);
        assertThat(client.getClusterSettings().getMode()).isEqualTo(ClusterConnectionMode.MULTIPLE);
    }

    /** The gateway does not deduplicate a resent write, so the driver must send it once (EXC-1263). */
    @Test
    void namedSettings_neverSendAWriteASecondTime() throws Exception {
        MongoClientSettings client = MongoConnection.settings(explicit(), 5_000);

        assertThat(client.getRetryWrites()).isFalse();
    }

    @Test
    void aUriBesideNamedSettings_isRefused() throws Exception {
        Map<String, Object> settings = explicit();
        settings.put("uri", "mongodb://elsewhere:27017");

        assertThatThrownBy(() -> MongoConnection.settings(settings, 5_000))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("uri");
    }

    @Test
    void namedSettingsWithoutTls_areRefused() throws Exception {
        Map<String, Object> settings = explicit();
        settings.remove("sslContext");

        assertThatThrownBy(() -> MongoConnection.settings(settings, 5_000))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("sslContext");
    }

    @Test
    void aMissingLoginOrAnUnknownMechanismOrABadPool_isRefusedNamingNoSecret() throws Exception {
        for (Map.Entry<String, Object> broken : List.<Map.Entry<String, Object>>of(Map.entry("username", ""), Map.entry("password", ""),
                Map.entry("authMechanism", "PLAIN"), Map.entry("maxPoolSize", 0), Map.entry("port", "x"),
                Map.entry("host", "h/evil"), Map.entry("database", ""))) {
            Map<String, Object> settings = explicit();
            settings.put(broken.getKey(), broken.getValue());

            assertThatThrownBy(() -> MongoConnection.settings(settings, 5_000), broken.getKey())
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(TRICKY_PASSWORD);
        }
    }

    @Test
    void aUriAlone_isReadAsBefore() {
        MongoClientSettings client = MongoConnection.settings(
                Map.of("uri", "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=100"), 5_000);

        assertThat(client.getClusterSettings().getHosts()).containsExactly(new ServerAddress("127.0.0.1", 1));
        assertThat(client.getCredential()).isNull();
    }

    @Test
    void noConnectionAtAll_isRefused() {
        Map<String, Object> none = Map.of();

        assertThatThrownBy(() -> MongoConnection.settings(none, 5_000))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("uri");
    }
}
