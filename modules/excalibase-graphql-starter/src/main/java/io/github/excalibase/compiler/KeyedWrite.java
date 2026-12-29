package io.github.excalibase.compiler;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.function.LongConsumer;

/** A write run as several statements, on a database without RETURNING, inside the caller's transaction. */
@FunctionalInterface
public interface KeyedWrite {

    /**
     * @param represent whether the written rows are wanted; without it none is read back
     * @return the written rows as JSON (an object for a single insert). When not represented: how many rows an
     * update or delete wrote, and null for an insert or upsert
     * @param changed  told how many rows an update or delete wrote, those the caller may not read back included
     * @throws IllegalArgumentException when the rows are wanted but cannot be found again
     */
    String run(NamedParameterJdbcTemplate jdbc, boolean represent, LongConsumer changed);

    default String run(NamedParameterJdbcTemplate jdbc, boolean represent) {
        return run(jdbc, represent, rows -> { });
    }
}
