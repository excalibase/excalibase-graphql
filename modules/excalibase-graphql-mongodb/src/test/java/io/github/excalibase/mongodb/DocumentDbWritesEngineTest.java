package io.github.excalibase.mongodb;

class DocumentDbWritesEngineTest extends DocumentWritesEngineTest {
    @Override Backend backend() { return Backend.DOCUMENTDB; }
}
