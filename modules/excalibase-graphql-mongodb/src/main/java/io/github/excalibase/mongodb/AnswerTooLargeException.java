package io.github.excalibase.mongodb;

import io.github.excalibase.errors.DataError;

/** A request whose documents are over the answer limit; its message and code are safe to answer. */
final class AnswerTooLargeException extends RuntimeException {

    private static final String CHANGED = "The change was made, but the result is too large to return in one response; "
            + "select fewer columns";

    AnswerTooLargeException(boolean changeWasMade) {
        super(changeWasMade ? CHANGED : DataError.resultTooLarge().message());
    }
}
