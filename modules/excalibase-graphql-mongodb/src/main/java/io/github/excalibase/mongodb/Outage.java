package io.github.excalibase.mongodb;

import com.mongodb.MongoSecurityException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoSocketReadException;
import com.mongodb.MongoSocketReadTimeoutException;
import com.mongodb.MongoSocketWriteException;
import com.mongodb.MongoTimeoutException;

import java.util.function.Predicate;

/**
 * Whether a failure is the database being out of reach (down, unreachable, refusing the engine's login, or a client
 * already closed) rather than anything about the request: the caller is told the project is unavailable, in fixed words.
 */
final class Outage {

    static final String CODE = "project_unavailable";
    static final String MESSAGE = "Project unavailable";
    static final String UNSURE_WRITE = "The change may or may not have been applied. Reload and check before doing it again.";
    private static final String CLOSED_CLIENT = "state should be: open";
    private static final int MAX_DEPTH = 16;

    private Outage() {
    }

    static boolean is(Throwable failure) {
        return anyCause(failure, Outage::outOfReach);
    }

    /** What to tell the caller of an outage: a write that was sent and not answered may have been applied. */
    static String message(Throwable failure, boolean write) {
        return write && anyCause(failure, Outage::unanswered) ? UNSURE_WRITE : MESSAGE;
    }

    private static boolean anyCause(Throwable failure, Predicate<Throwable> matches) {
        Throwable cause = failure;
        // bounded, so a cycle of causes cannot hold the request
        for (int depth = 0; cause != null && depth < MAX_DEPTH; depth++, cause = cause.getCause()) {
            if (matches.test(cause)) {
                return true;
            }
        }
        return false;
    }

    /** {@code failure} as it is told after {@code written} earlier writes of the same request were made. */
    static RuntimeException after(int written, RuntimeException failure) {
        return written > 0 && is(failure) ? new PartlyWritten(failure) : failure;
    }

    /** An outage between two writes of one request: the earlier ones are made. */
    private static final class PartlyWritten extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private PartlyWritten(RuntimeException cause) {
            super(cause);
        }
    }

    private static boolean unanswered(Throwable cause) {
        return cause instanceof PartlyWritten || cause instanceof MongoSocketReadException || cause instanceof MongoSocketReadTimeoutException
                || cause instanceof MongoSocketWriteException;
    }

    private static boolean outOfReach(Throwable cause) {
        return cause instanceof MongoSocketException || cause instanceof MongoTimeoutException
                || cause instanceof MongoSecurityException
                || cause instanceof IllegalStateException && CLOSED_CLIENT.equals(cause.getMessage());
    }
}
