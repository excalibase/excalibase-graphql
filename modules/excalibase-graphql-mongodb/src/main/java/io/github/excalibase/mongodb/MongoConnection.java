package io.github.excalibase.mongodb;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterConnectionMode;
import org.bson.BsonType;
import org.bson.UuidRepresentation;
import org.bson.codecs.BsonTypeClassMap;
import org.bson.codecs.DocumentCodec;
import org.bson.codecs.configuration.CodecRegistries;
import org.bson.codecs.configuration.CodecRegistry;

import javax.net.ssl.SSLContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The client settings of one database, from either a {@code uri} or named settings ({@code host}, {@code port},
 * {@code username}, {@code password}, {@code authSource}, {@code authMechanism}, {@code directConnection},
 * {@code maxPoolSize}, {@code sslContext}), never both. Named settings carry the credential as a credential object, so
 * no character of it can bend an address, and always use TLS with host-name checking against the given trust.
 */
final class MongoConnection {

    static final int DEFAULT_MAX_POOL_SIZE = 4;
    private static final long DEFAULT_SELECTION_MILLIS = 5_000;
    private static final String URI = "uri";
    private static final String HOST = "host";
    private static final String SSL_CONTEXT = "sslContext";
    private static final String AUTH_SOURCE = "authSource";
    private static final Pattern HOST_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,253}$");
    private static final List<String> NAMED = List.of(HOST, "port", "username", "password", AUTH_SOURCE,
            "authMechanism", "directConnection", "maxPoolSize");

    private MongoConnection() {
    }

    /** @throws IllegalStateException no connection, both kinds, or a named setting that is missing or malformed */
    static MongoClientSettings settings(Map<String, Object> settings, long maxTimeMillis) {
        boolean named = NAMED.stream().anyMatch(settings::containsKey);
        Object uri = settings.get(URI);
        if (named && uri != null) {
            throw new IllegalStateException("Setting \"uri\" cannot be given beside named connection settings");
        }
        MongoClientSettings.Builder builder = MongoClientSettings.builder()
                .uuidRepresentation(UuidRepresentation.STANDARD)
                .codecRegistry(withInstantDates());
        long selectionMillis = Math.max(maxTimeMillis, DEFAULT_SELECTION_MILLIS);
        if (named) {
            applyNamed(builder, settings);
            builder.applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(selectionMillis, TimeUnit.MILLISECONDS));
        } else {
            applyUri(builder, uri, settings, selectionMillis);
        }
        return builder.build();
    }

    private static void applyUri(MongoClientSettings.Builder builder, Object uri, Map<String, Object> settings,
                                 long selectionMillis) {
        if (uri == null || uri.toString().isBlank()) {
            throw new IllegalStateException("Setting \"uri\" is required, or the named connection settings");
        }
        ConnectionString connection = new ConnectionString(uri.toString());
        builder.applyConnectionString(connection);
        if (connection.getServerSelectionTimeout() == null) {
            builder.applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(selectionMillis, TimeUnit.MILLISECONDS));
        }
        SSLContext context = sslContext(settings);
        if (context != null) {
            builder.applyToSslSettings(ssl -> ssl.enabled(true).context(context));
        }
    }

    private static void applyNamed(MongoClientSettings.Builder builder, Map<String, Object> settings) {
        String host = text(settings, HOST);
        if (!HOST_PATTERN.matcher(host).matches()) {
            throw new IllegalStateException("Setting \"host\" holds characters a host name cannot");
        }
        ServerAddress address = new ServerAddress(host, port(settings));
        SSLContext context = sslContext(settings);
        if (context == null) {
            throw new IllegalStateException("Named connection settings need \"sslContext\": they always use TLS");
        }
        boolean direct = !Boolean.FALSE.equals(settings.get("directConnection"));
        int poolSize = poolSize(settings);
        // The gateway does not deduplicate a resent write: a lost answer would apply it again (EXC-1263).
        builder.credential(credential(settings))
                .retryWrites(false)
                .applyToClusterSettings(cluster -> cluster.hosts(List.of(address))
                        .mode(direct ? ClusterConnectionMode.SINGLE : ClusterConnectionMode.MULTIPLE))
                .applyToSslSettings(ssl -> ssl.enabled(true).invalidHostNameAllowed(false).context(context))
                .applyToConnectionPoolSettings(pool -> pool.maxSize(poolSize));
    }

    private static MongoCredential credential(Map<String, Object> settings) {
        String username = text(settings, "username");
        char[] password = text(settings, "password").toCharArray();
        Object source = settings.get(settings.get(AUTH_SOURCE) != null ? AUTH_SOURCE : "database");
        if (source == null || source.toString().isBlank()) {
            throw new IllegalStateException("Setting \"authSource\" or \"database\" is required");
        }
        Object mechanism = settings.getOrDefault("authMechanism", "SCRAM-SHA-256");
        return switch (mechanism.toString()) {
            case "SCRAM-SHA-256" -> MongoCredential.createScramSha256Credential(username, source.toString(), password);
            case "SCRAM-SHA-1" -> MongoCredential.createScramSha1Credential(username, source.toString(), password);
            default -> throw new IllegalStateException("Setting \"authMechanism\" must be SCRAM-SHA-256 or SCRAM-SHA-1");
        };
    }

    private static int port(Map<String, Object> settings) {
        Object value = settings.get("port");
        int port;
        try {
            port = value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException _) {
            throw new IllegalStateException("Setting \"port\" must be a port number");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalStateException("Setting \"port\" must be a port number");
        }
        return port;
    }

    private static int poolSize(Map<String, Object> settings) {
        Object value = settings.get("maxPoolSize");
        if (value == null) {
            return DEFAULT_MAX_POOL_SIZE;
        }
        if (value instanceof Integer size && size > 0) {
            return size;
        }
        throw new IllegalStateException("Setting \"maxPoolSize\" must be a positive whole number");
    }

    private static String text(Map<String, Object> settings, String key) {
        Object value = settings.get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalStateException("Setting \"" + key + "\" is required");
        }
        return value.toString();
    }

    /** The wiring may hand over the trust for a database with a private CA; a URI alone cannot carry it. */
    private static SSLContext sslContext(Map<String, Object> settings) {
        Object value = settings.get(SSL_CONTEXT);
        if (value == null) {
            return null;
        }
        if (value instanceof SSLContext context) {
            return context;
        }
        throw new IllegalStateException("Setting \"sslContext\" must be a javax.net.ssl.SSLContext");
    }

    /** Dates come back as {@link Instant}, so no code here needs the legacy date class. */
    private static CodecRegistry withInstantDates() {
        CodecRegistry defaults = MongoClientSettings.getDefaultCodecRegistry();
        DocumentCodec documents = new DocumentCodec(defaults, new BsonTypeClassMap(Map.of(BsonType.DATE_TIME, Instant.class)));
        return CodecRegistries.fromRegistries(CodecRegistries.fromCodecs(documents), defaults);
    }
}
