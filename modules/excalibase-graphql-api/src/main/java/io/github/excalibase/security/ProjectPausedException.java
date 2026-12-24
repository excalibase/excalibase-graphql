package io.github.excalibase.security;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;

/**
 * Provisioning says the project is paused: its database is shut down on purpose and comes back when the project
 * is resumed. Not cached as unknown and not a fault of the engine, so it is answered apart from an outage. It is a
 * {@link DataErrorException}, so a request that meets it while it runs (a pool that expired between the project
 * check and the query) is answered 503 {@code project_paused} on GraphQL and REST like any refused request.
 */
public class ProjectPausedException extends DataErrorException {

    public ProjectPausedException(String projectId) {
        this(projectId, DataError.projectPaused());
    }

    private ProjectPausedException(String projectId, DataError why) {
        super(why);
        this.projectId = projectId;
    }

    /**
     * The database is shut while it is restored in place: handled wherever a pause is (not cached as unknown, not
     * named to a caller without a token of the project), with its own code and when to ask again.
     */
    public static ProjectPausedException restoring(String projectId) {
        return new ProjectPausedException(projectId, DataError.projectRestoring());
    }

    /** The database is down with no promise of when it is back, as after a restore that failed and stopped. */
    public static ProjectPausedException unavailable(String projectId) {
        return new ProjectPausedException(projectId, DataError.projectUnavailable());
    }

    private final transient String projectId;

    public String projectId() {
        return projectId;
    }
}
