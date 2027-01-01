package io.github.excalibase.config.ws;

import io.github.excalibase.rls.ProjectSockets;
import io.github.excalibase.security.ProjectPausedException;
import io.github.excalibase.security.ProjectWithoutDatabaseException;
import io.github.excalibase.security.UnknownProjectException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Asks the vault about every project that has open sockets, and closes them when the answer is that the project is
 * gone, paused or without a database (EXC-845). A socket is fed by change-data-capture, which never asks the vault,
 * so a suspension whose event was lost would leave a subscription streaming until its token expires. The same walk
 * reads each project's permission document, so a permission change whose event was lost closes the sockets opened
 * under the older one. Each project is asked once per period, at its own moment in it, so the asks are spread; the
 * permission reads run on their own thread, at most one per project at a time. Runs after a NATS reconnect too; an
 * unreachable vault or an unreadable document closes nothing.
 */
public class OpenSocketStatusSweeper {

    private static final Logger log = LoggerFactory.getLogger(OpenSocketStatusSweeper.class);

    /** Asks about one project; throws what the vault answers when the project is not served. */
    @FunctionalInterface
    public interface StatusCheck {
        void check(String projectId);
    }

    /** The version of the project's current permission document, empty when it cannot be read. */
    @FunctionalInterface
    public interface PermissionsVersion {
        OptionalLong current(String projectId);
    }

    private static final long LONGEST_TICK_MS = 1000;
    private static final int SPREAD = 0x9E3779B9;

    private final ProjectSockets sockets;
    private final StatusCheck statusCheck;
    private final PermissionsVersion permissions;
    private final Map<String, Long> dueAt = new ConcurrentHashMap<>();
    /** Projects whose permission read is queued or running: at most one each, so an outage cannot pile them up. */
    private final Set<String> reading = ConcurrentHashMap.newKeySet();
    /** Where the permission reads run: here until {@link #start}, then on their own thread, set once by it. */
    private final AtomicReference<Executor> reads = new AtomicReference<>(Runnable::run);
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "socket-status-sweeper");
        thread.setDaemon(true);
        return thread;
    });

    public OpenSocketStatusSweeper(ProjectSockets sockets, StatusCheck statusCheck) {
        this(sockets, statusCheck, projectId -> OptionalLong.empty());
    }

    public OpenSocketStatusSweeper(ProjectSockets sockets, StatusCheck statusCheck, PermissionsVersion permissions) {
        this.sockets = sockets;
        this.statusCheck = statusCheck;
        this.permissions = permissions;
    }

    /** Asks about each project once every {@code period}, each at its own moment within it. */
    public OpenSocketStatusSweeper start(Duration period) {
        // A slow control plane must not hold the status checks of every project behind its reads.
        reads.set(Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "socket-permission-reader");
            thread.setDaemon(true);
            return thread;
        }));
        long periodMs = Math.max(1, period.toMillis());
        long tick = Math.min(periodMs, LONGEST_TICK_MS);
        executor.scheduleWithFixedDelay(() -> sweepDueQuietly(periodMs), tick, tick, TimeUnit.MILLISECONDS);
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
        if (reads.get() instanceof ExecutorService reader) {
            reader.shutdownNow();
        }
    }

    private void sweepDueQuietly(long periodMs) {
        try {
            sweepDue(System.currentTimeMillis(), periodMs);
        } catch (RuntimeException e) {
            log.error("Sweeping the open sockets' projects failed; the next sweep tries again", e);
        }
    }

    /**
     * Asks about the projects whose moment has come. A project seen for the first time gets a moment within the next
     * period, fixed by its id, so many projects do not all ask at once.
     */
    void sweepDue(long nowMs, long periodMs) {
        Set<String> projects = sockets.projectsWithSockets();
        dueAt.keySet().retainAll(projects);
        for (String projectId : projects) {
            long due = dueAt.computeIfAbsent(projectId, id -> nowMs + offset(id, periodMs));
            if (nowMs >= due) {
                dueAt.put(projectId, nowMs + periodMs);
                sweep(projectId);
            }
        }
    }

    /** A moment within the period fixed by the id; the multiplication spreads ids that differ only at the end. */
    static long offset(String projectId, long periodMs) {
        return Math.floorMod((long) (projectId.hashCode() * SPREAD), periodMs);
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
            sweep(projectId);
        }
    }

    private void sweep(String projectId) {
        try {
            statusCheck.check(projectId);
        } catch (UnknownProjectException | ProjectPausedException | ProjectWithoutDatabaseException _) {
            log.info("Project {} is no longer served; closing its sockets", projectId);
            sockets.closeProjectUnavailable(projectId);
            return;
        } catch (RuntimeException e) {
            log.warn("Could not check project {} for its open sockets: {}", projectId, e.getMessage());
        }
        if (!reading.add(projectId)) {
            return; // its last read has not ended yet
        }
        try {
            reads.get().execute(() -> readPermissions(projectId));
        } catch (RejectedExecutionException _) {
            reading.remove(projectId);
        }
    }

    /** Sockets opened under another document close; one that cannot be read closes nothing. */
    private void readPermissions(String projectId) {
        try {
            OptionalLong version = permissions.current(projectId);
            if (version.isPresent()) {
                sockets.permissionsAre(projectId, version.getAsLong());
            }
        } catch (RuntimeException e) {
            log.warn("Could not read the permissions of project {} for its open sockets: {}", projectId, e.getMessage());
        } finally {
            reading.remove(projectId);
        }
    }

}
