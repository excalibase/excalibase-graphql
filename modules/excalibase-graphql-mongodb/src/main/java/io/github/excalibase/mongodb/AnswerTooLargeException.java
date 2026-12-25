package io.github.excalibase.mongodb;

import io.github.excalibase.errors.DataError;

/** A request whose documents are over the answer limit; its message and code are safe to answer. */
final class AnswerTooLargeException extends RuntimeException {

    private static final String CHANGED = "The write was saved, but the result is too large to return in one response. "
            + "Do not send it again: read what was saved, with fewer columns";

    AnswerTooLargeException(boolean changeWasMade) {
        super(changeWasMade ? CHANGED : DataError.resultTooLarge().message());
    }
}
