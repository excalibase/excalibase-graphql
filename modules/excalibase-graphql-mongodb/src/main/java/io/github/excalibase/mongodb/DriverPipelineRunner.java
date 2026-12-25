package io.github.excalibase.mongodb;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.FindOneAndDeleteOptions;
import com.mongodb.client.model.UpdateOptions;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.codecs.Codec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** The official MongoDB sync driver; DocumentDB is reached over the same wire protocol. */
final class DriverPipelineRunner implements PipelineRunner {

    private static final Logger log = LoggerFactory.getLogger(DriverPipelineRunner.class);

    private final MongoClient client;
    private final String database;
    private final long maxTimeMillis;

    /** @param settings the client's settings, from {@link MongoConnection#settings} */
    DriverPipelineRunner(MongoClientSettings settings, String database, long maxTimeMillis) {
        this.client = MongoClients.create(settings);
        this.database = database;
        this.maxTimeMillis = maxTimeMillis;
    }

    /** @param sslContext trust for a server whose CA is not in the JVM's store, or null for the default */
    DriverPipelineRunner(String uri, String database, long maxTimeMillis, SSLContext sslContext) {
        this(MongoConnection.settings(sslContext == null ? Map.of("uri", uri) : Map.of("uri", uri, "sslContext", sslContext),
                maxTimeMillis), database, maxTimeMillis);
    }

    @Override
    public List<Document> run(String collection, List<Document> pipeline) {
        MongoCollection<Document> target = collection(collection);
        Codec<Document> codec = target.getCodecRegistry().get(Document.class);
        List<Document> documents = new ArrayList<>();
        // Raw first: a document is counted by its size before it is decoded, and reading stops at the limit.
        try (MongoCursor<RawBsonDocument> cursor = target.aggregate(pipeline, RawBsonDocument.class)
                .maxTime(maxTimeMillis, TimeUnit.MILLISECONDS)
                .iterator()) {
            while (cursor.hasNext()) {
                RawBsonDocument raw = cursor.next();
                AnswerBudget.add(raw.getByteBuffer().remaining());
                documents.add(raw.decode(codec));
            }
        }
        return documents;
    }

    @Override
    public void insertOne(String collection, Document document) {
        try {
            collection(collection).insertOne(document);
            AnswerBudget.wrote();
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                throw new RequestException("The write was refused");
            }
            throw e;
        }
    }

    @Override
    public void insertMany(String collection, List<Document> documents) {
        try {
            collection(collection).insertMany(documents);
            AnswerBudget.wrote();
        } catch (MongoBulkWriteException e) {
            if (e.getWriteErrors().stream().anyMatch(error -> error.getCategory() == ErrorCategory.DUPLICATE_KEY)) {
                throw new RequestException("The write was refused");
            }
            throw e;
        }
    }

    @Override
    public long updateOne(String collection, Document filter, Document set) {
        long matched = collection(collection)
                .updateOne(filter, new Document("$set", set), new UpdateOptions().upsert(false))
                .getMatchedCount();
        if (matched > 0) {
            AnswerBudget.wrote();
        }
        return matched;
    }

    @Override
    public Optional<Document> deleteOne(String collection, Document filter) {
        Optional<Document> removed = Optional.ofNullable(collection(collection).findOneAndDelete(filter,
                new FindOneAndDeleteOptions().maxTime(maxTimeMillis, TimeUnit.MILLISECONDS)));
        if (removed.isPresent()) {
            AnswerBudget.wrote();
        }
        return removed;
    }

    private MongoCollection<Document> collection(String name) {
        return client.getDatabase(database).getCollection(name);
    }

    @Override
    public boolean ping() {
        try {
            client.getDatabase(database).runCommand(new Document("ping", 1));
            return true;
        } catch (RuntimeException e) {
            log.warn("MongoDB does not answer a ping: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
