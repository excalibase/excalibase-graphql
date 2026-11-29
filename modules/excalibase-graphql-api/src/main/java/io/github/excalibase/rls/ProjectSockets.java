package io.github.excalibase.rls;

import java.util.Set;

/** The open sockets of a project, as far as a permission change is concerned. */
public interface ProjectSockets {

    boolean hasSockets(String projectId);

    /** The projects that have an open socket now. */
    Set<String> projectsWithSockets();

    /** The project's current permission document is {@code version}: sockets opened under another one close. */
    void permissionsAre(String projectId, long version);

    /** Closes the project's sockets so their clients subscribe again under the current permissions. */
    void closeForPermissionChange(String projectId);

    /**
     * Closes the project's sockets because it is no longer served (its owner was suspended, or the standing change
     * is one this build does not know): a stream that keeps running would go on delivering rows of a project that
     * every new request is refused for (EXC-845).
     */
    void closeProjectUnavailable(String projectId);
}
