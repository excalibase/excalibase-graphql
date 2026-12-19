package io.github.excalibase.config.datasource;

import io.github.excalibase.errors.DataError;
import io.github.excalibase.errors.DataErrorException;

/**
 * The project's serverless database was asleep and provisioning is waking it. The request is refused at once with a
 * retryable 503 ({@code database_waking}, with a {@code Retry-After}) instead of holding the caller while it starts.
 */
public class DatabaseWakingException extends DataErrorException {

    public DatabaseWakingException(String projectId) {
        super(DataError.databaseWaking());
        this.projectId = projectId;
    }

    private final transient String projectId;

    public String projectId() {
        return projectId;
    }
}
