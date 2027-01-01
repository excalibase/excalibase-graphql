package io.github.excalibase;

import org.testcontainers.containers.PostgreSQLContainer;

/** The same tests on Postgres 18, which reads a nested empty array ({@code '{{}}'}) as an empty one. */
class Postgres18EmptyFilterGroupIntegrationTest extends PostgresEmptyFilterGroupIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES_18 = new PostgreSQLContainer<>("postgres:18-alpine");

    @Override
    PostgreSQLContainer<?> database() {
        return POSTGRES_18;
    }
}
