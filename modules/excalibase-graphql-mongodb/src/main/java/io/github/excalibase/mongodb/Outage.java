package io.github.excalibase.mongodb;

import com.mongodb.MongoSecurityException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;

/**
 * Whether a failure is the database being out of reach (down, unreachable, refusing the engine's login, or a client
 * already closed) rather than anything about the request: the caller is told the project is unavailable, in fixed words.
 */
final class Outage {

    static final String CODE = "project_unavailable";
    static final String MESSAGE = "Project unavailable";
    private static final String CLOSED_CLIENT = "state should be: open";
    private static final int MAX_DEPTH = 16;

    private Outage() {
    }

    static boolean is(Throwable failure) {
        Throwable cause = failure;
        // bounded, so a cycle of causes cannot hold the request
        for (int depth = 0; cause != null && depth < MAX_DEPTH; depth++, cause = cause.getCause()) {
            if (outOfReach(cause)) {
                return true;
            }
        }
        return false;
    }

    private static boolean outOfReach(Throwable cause) {
        return cause instanceof MongoSocketException || cause instanceof MongoTimeoutException
                || cause instanceof MongoSecurityException
                || cause instanceof IllegalStateException && CLOSED_CLIENT.equals(cause.getMessage());
    }
}
