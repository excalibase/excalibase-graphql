package io.github.excalibase.mongodb;

class MongoChangeDifferentialTest extends ChangeDifferentialTest {
    @Override Backend backend() { return Backend.MONGO; }
}
