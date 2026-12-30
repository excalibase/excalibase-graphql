package io.github.excalibase;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.github.excalibase.support.EngineProperties;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/** The contract on a document database, asked by a caller with no token: the permission document lets anon read. */
class MongoBoundedRequestIntegrationTest extends BoundedRequestContract {

    private static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse("mongo:7"))
            .withExposedPorts(27017)
            .waitingFor(Wait.forLogMessage(".*[Ww]aiting for connections.*", 1).withStartupTimeout(Duration.ofMinutes(2)));

    private static final String PERMISSIONS = """
            format: 1
            projectId: test-proj
            tables:
              - table: bounded_db.bounded
                role: anon
                select:
                  filter: {}
                  columns: "*"
            """;

    private static final String COLLECTIONS = """
            collections:
              - name: bounded
                fields:
                  name: string
            """;

    @AfterAll
    static void stop() {
        MONGO.stop();
    }

    @Override
    public Map<String, String> getProperties() {
        MONGO.start();
        String uri = "mongodb://" + MONGO.getHost() + ":" + MONGO.getMappedPort(27017) + "/?directConnection=true";
        try (MongoClient client = MongoClients.create(uri)) {
            client.getDatabase("bounded_db").getCollection("bounded").insertOne(new Document("name", "seeded"));
        }
        Map<String, String> properties = EngineProperties.isolated();
        properties.put("app.database-type", "mongodb");
        properties.put("app.project-id", PROJECT);
        properties.put("app.mongodb.uri", uri);
        properties.put("app.mongodb.database", "bounded_db");
        properties.put("app.mongodb.collections-file", file("collections.yaml", COLLECTIONS));
        properties.put("app.security.jwt-enabled", "true");
        properties.put("app.security.auth.hmac-secret", "an-hmac-secret-of-at-least-32-bytes!!");
        properties.put("metadata.source", "file");
        properties.put("metadata.file.path", file("permissions.yaml", PERMISSIONS));
        return properties;
    }

    private static String file(String name, String text) {
        try {
            Path path = Files.createTempDirectory("bounded-it").resolve(name);
            Files.writeString(path, text);
            return path.toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    String rootField() {
        return "bounded";
    }

    @Override
    String typeName() {
        return "Bounded";
    }

    /** A document database caps query depth, which the full introspection query passes. */
    @Override
    String introspection() {
        return "{ __schema { types { name kind } queryType { name } } }";
    }
}
