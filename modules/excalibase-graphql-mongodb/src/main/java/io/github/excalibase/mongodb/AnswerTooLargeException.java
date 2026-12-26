package io.github.excalibase.mongodb;

import io.github.excalibase.errors.DataError;
import java.util.Map;

/** A request whose documents are over the answer limit; its message and code are safe to answer. */
final class AnswerTooLargeException extends RuntimeException {

    private static final String CHANGED = "The write was saved, but the result is too large to return in one response. "
            + "Do not send it again: read what was saved, with fewer columns";

    /** Set, and true, only when the refused request's write is in the database: an app must not send it again. */
    static final String SAVED = "saved";

    private final boolean changeWasMade;

    AnswerTooLargeException(boolean changeWasMade) {
        super(changeWasMade ? CHANGED : DataError.resultTooLarge().message());
        this.changeWasMade = changeWasMade;
    }

    Map<String, Object> extensions() {
        return changeWasMade ? Map.of("code", DataError.RESULT_TOO_LARGE, SAVED, true)
                : Map.of("code", DataError.RESULT_TOO_LARGE);
    }
}
