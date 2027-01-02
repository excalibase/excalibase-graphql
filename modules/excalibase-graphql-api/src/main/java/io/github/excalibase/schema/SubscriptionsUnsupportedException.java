package io.github.excalibase.schema;

/** The project's database runs no change stream, so a subscription is refused with this message. */
public class SubscriptionsUnsupportedException extends RuntimeException {

    /** The start of the refusal for a table whose live updates are not turned on; the table's name follows. */
    public static final String LIVE_OFF = "Live updates are not turned on for this table: ";

    public SubscriptionsUnsupportedException(String message) {
        super(message);
    }
}
