package io.github.excalibase.mongodb;

class DocumentDbChangeDifferentialTest extends ChangeDifferentialTest {
    @Override Backend backend() { return Backend.DOCUMENTDB; }
}
