package io.github.excalibase.mongodb;

import org.bson.Document;

import java.util.List;
import java.util.Optional;

/** Runs one aggregation pipeline against a collection. The only place the engine touches the driver. */
interface PipelineRunner extends AutoCloseable {

    List<Document> run(String collection, List<Document> pipeline);

    /** Stores one new document. A document with the same {@code _id} is a {@link RequestException}. */
    void insertOne(String collection, Document document);

    /** Stores the documents in order; a duplicate {@code _id} is a {@link RequestException}. */
    void insertMany(String collection, List<Document> documents);

    /** Sets the fields of the one document {@code filter} matches, and returns how many it matched (0 or 1). */
    long updateOne(String collection, Document filter, Document set);

    /** Removes the one document {@code filter} matches and returns it, or empty when none matched. */
    Optional<Document> deleteOne(String collection, Document filter);

    /** Whether the database answers a ping now. */
    default boolean ping() {
        return true;
    }

    @Override
    void close();
}
