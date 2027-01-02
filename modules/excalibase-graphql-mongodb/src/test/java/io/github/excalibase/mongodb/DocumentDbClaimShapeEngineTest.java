package io.github.excalibase.mongodb;

/** {@link DocumentClaimShapeEngineTest} on DocumentDB. */
class DocumentDbClaimShapeEngineTest extends DocumentClaimShapeEngineTest {
    @Override Backend backend() { return Backend.DOCUMENTDB; }
}
