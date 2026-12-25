package io.github.excalibase.compiler;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.JdbcOperations;

/**
 * Adds up the parts of one answer that the database hands over one at a time, each under the driver's bound, and
 * refuses as soon as they pass the limit together, before the next one is asked for. The refusal rolls the writes back.
 */
public final class AnswerSum {

    private final long limit;
    private long bytes;

    public AnswerSum(long limit) {
        this.limit = limit;
    }

    /** The sum held to the limit of {@code jdbc}; a template that names none bounds nothing. */
    static AnswerSum of(JdbcOperations jdbc) {
        return new AnswerSum(jdbc instanceof BoundedAnswers bounded ? bounded.maxAnswerBytes() : Long.MAX_VALUE);
    }

    /** @param part one more part of the answer, or null when a statement answered none */
    public void add(String part) {
        bytes += part == null ? 0 : part.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > limit) {
            throw new DataErrorException(DataError.resultTooLarge());
        }
    }
}
