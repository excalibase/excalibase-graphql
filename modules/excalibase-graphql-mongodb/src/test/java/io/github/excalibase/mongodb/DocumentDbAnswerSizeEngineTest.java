package io.github.excalibase.mongodb;

/** The same limit on DocumentDB. */
class DocumentDbAnswerSizeEngineTest extends AnswerSizeEngineTest {

    @Override
    Backend backend() {
        return Backend.DOCUMENTDB;
    }
}
