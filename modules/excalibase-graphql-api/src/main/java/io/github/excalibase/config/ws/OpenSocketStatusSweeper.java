package io.github.excalibase.config.ws;

import io.github.excalibase.rls.ProjectSockets;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Asks the vault about every project that has open sockets, and closes them when the answer is that the project is
 * gone, paused or without a database (EXC-845). A socket is fed by change-data-capture, which never asks the vault,
 * so a suspension whose event was lost would leave a subscription streaming until its token expires. Runs on a
 * fixed delay and after a NATS reconnect; an unreachable vault closes nothing.
 */
public class OpenSocketStatusSweeper {

    private static final Logger log = LoggerFactory.getLogger(OpenSocketStatusSweeper.class);

    /** Asks about one project; throws what the vault answers when the project is not served. */
    @FunctionalInterface
    public interface StatusCheck {
        void check(String projectId);
    }

    private final ProjectSockets sockets;
    private final StatusCheck statusCheck;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "socket-status-sweeper");
        thread.setDaemon(true);
        return thread;
    });

    public OpenSocketStatusSweeper(ProjectSockets sockets, StatusCheck statusCheck) {
        this.sockets = sockets;
        this.statusCheck = statusCheck;
    }

    /** Sweeps every {@code period}, starting one period from now. */
    public OpenSocketStatusSweeper start(Duration period) {
        executor.scheduleWithFixedDelay(this::sweepQuietly, period.toMillis(), period.toMillis(), TimeUnit.MILLISECONDS);
        return this;
    }

    /** Sweeps once, off the calling thread; nothing runs after {@link #stop()}. */
    public void sweepAsync() {
        try {
            executor.execute(this::sweepQuietly);
        } catch (RejectedExecutionException _) {
            log.debug("Sweep not run: the sweeper is stopped");
        }
    }

    /** Ends the schedule and drops any sweep not yet started. */
    public void stop() {
        executor.shutdownNow();
    }

    private void sweepQuietly() {
        try {
            sweep();
        } catch (RuntimeException e) {
            log.error("Sweeping the open sockets' projects failed; the next sweep tries again", e);
        }
    }

    /** Asks about each project with an open socket now. */
    public void sweep() {
        for (String projectId : sockets.projectsWithSockets()) {
            try {
                statusCheck.check(projectId);
            } catch (UnknownProjectException | ProjectPausedException | ProjectWithoutDatabaseException _) {
                log.info("Project {} is no longer served; closing its sockets", projectId);
                sockets.closeProjectUnavailable(projectId);
            } catch (RuntimeException e) {
                log.warn("Could not check project {} for its open sockets: {}", projectId, e.getMessage());
            }
        }
    }

}
