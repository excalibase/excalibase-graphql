package io.github.excalibase.config.datasource;

/** What provisioning said when asked to wake a project's database. */
public enum WakeOutcome {
    /** The database is up (it was woken, or was never asleep as far as the route says): connect again. */
    AWAKE,
    /** Nothing sleeps for the project: the connection failed for some other reason. */
    NOT_ASLEEP,
    /** The wake is under way and not done yet: ask again shortly. */
    WAKING,
    /** Provisioning could not be asked, refused the engine, or failed: nothing is known. */
    UNAVAILABLE
}
