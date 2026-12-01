package io.github.excalibase.schema;

import java.util.List;

/** The project's database cannot carry a change stream as set up, so a subscription is refused with the reasons. */
public class ChangeStreamUnavailableException extends RuntimeException {

    /** The code a client reads a refusal by. */
    public static final String CODE = "realtime_unavailable";

    public ChangeStreamUnavailableException(List<String> problems) {
        super(CODE + ": " + String.join("; ", problems));
    }

    public ChangeStreamUnavailableException(String problem, Throwable cause) {
        super(CODE + ": " + problem, cause);
    }
}
