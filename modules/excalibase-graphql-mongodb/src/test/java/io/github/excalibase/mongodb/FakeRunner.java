package io.github.excalibase.mongodb;

import org.bson.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** A runner with no database: it records what the engine sent and answers what the test queued. */
final class FakeRunner implements PipelineRunner {

    final List<List<Document>> pipelines = new ArrayList<>();
    final List<Document> inserted = new ArrayList<>();
    final List<Document> updateFilters = new ArrayList<>();
    final List<Document> updateSets = new ArrayList<>();
    final List<Document> deleteFilters = new ArrayList<>();
    List<Document> found = List.of();
    long matched = 1;
    Optional<Document> removed = Optional.empty();
    boolean closed;
    /** Thrown by every write after it is recorded, as a write whose answer never came. */
    RuntimeException lost;
    /** How many writes are answered before {@link #lost} starts. */
    int answered;

    @Override
    public List<Document> run(String collection, List<Document> pipeline) {
        pipelines.add(pipeline);
        return found;
    }

    @Override
    public void insertOne(String collection, Document document) {
        inserted.add(document);
        lose();
    }

    @Override
    public void insertMany(String collection, List<Document> documents) {
        inserted.addAll(documents);
        lose();
    }

    @Override
    public long updateOne(String collection, Document filter, Document set) {
        updateFilters.add(filter);
        updateSets.add(set);
        lose();
        return matched;
    }

    @Override
    public Optional<Document> deleteOne(String collection, Document filter) {
        deleteFilters.add(filter);
        lose();
        return removed;
    }

    boolean wrote() {
        return !inserted.isEmpty() || !updateFilters.isEmpty() || !deleteFilters.isEmpty();
    }

    @Override
    public void close() {
        closed = true;
    }

    private void lose() {
        if (lost != null && answered-- <= 0) {
            throw lost;
        }
    }
}
