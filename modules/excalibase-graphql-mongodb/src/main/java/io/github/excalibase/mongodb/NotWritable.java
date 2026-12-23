package io.github.excalibase.mongodb;

import com.mongodb.MongoNotPrimaryException;

/** Whether a failure is MongoDB refusing a write because the server takes none now (NotWritablePrimary). */
final class NotWritable {

    private static final int MAX_DEPTH = 16;

    private NotWritable() {
    }

    static boolean is(Throwable failure) {
        Throwable cause = failure;
        // bounded, so a cycle of causes cannot hold the request
        for (int depth = 0; cause != null && depth < MAX_DEPTH; depth++, cause = cause.getCause()) {
            if (cause instanceof MongoNotPrimaryException) {
                return true;
            }
        }
        return false;
    }
}
