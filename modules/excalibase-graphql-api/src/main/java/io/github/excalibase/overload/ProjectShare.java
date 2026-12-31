package io.github.excalibase.overload;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One project's share of the requests being served at once. A project may start another request while it has fewer in
 * flight than a multiple of what is still free (the dynamic threshold of Choudhury and Hahne, 1998): one busy project
 * alone stops at {@code maxSharePercent} of the capacity, several shrink together, and something is always free for a
 * project that is asking for little. No configuration per project and nothing shared between copies of the engine.
 *
 * <p>A second instance applies the same rule to client addresses ({@link #ofClients}).
 */
final class ProjectShare {

    /** The share that refuses nothing. */
    static final int UNLIMITED_PERCENT = 100;
    private static final long REPORT_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final int MAX_REPORTED = 1024;
    private static final Logger log = LoggerFactory.getLogger(ProjectShare.class);

    private final int capacity;
    private final int percent;
    private final Map<String, Integer> byProject = new HashMap<>();
    private final LongAdder refused = new LongAdder();
    private final Map<String, Report> reports = new HashMap<>();
    private final LongSupplier clock;
    private final boolean clients;
    private int inFlight;

    ProjectShare(int capacity, int maxSharePercent) {
        this(capacity, maxSharePercent, System::nanoTime, false);
    }

    ProjectShare(int capacity, int maxSharePercent, LongSupplier clock) {
        this(capacity, maxSharePercent, clock, false);
    }

    /** The same rule for client addresses. An address is personal, so the warning does not name it. */
    static ProjectShare ofClients(int capacity, int maxSharePercent) {
        return new ProjectShare(capacity, maxSharePercent, System::nanoTime, true);
    }

    private ProjectShare(int capacity, int maxSharePercent, LongSupplier clock, boolean clients) {
        this.clients = clients;
        this.clock = clock;
        if (maxSharePercent < 1 || maxSharePercent > UNLIMITED_PERCENT) {
            throw new IllegalArgumentException("app.overload.max-" + (clients ? "client" : "project")
                    + "-share-percent must be between 1 and 100");
        }
        this.capacity = capacity;
        this.percent = maxSharePercent;
    }

    /** Counts a request of the project if it is within its share; false leaves the counts as they were. */
    boolean tryAcquire(String project) {
        long toReport;
        synchronized (this) {
            long mine = byProject.getOrDefault(project, 0);
            long free = (long) capacity - inFlight;
            // mine < percent / (100 - percent) x free, kept in whole numbers
            if (percent == UNLIMITED_PERCENT || mine == 0 || mine * (UNLIMITED_PERCENT - percent) < percent * free) {
                byProject.merge(project, 1, Integer::sum);
                inFlight++;
                return true;
            }
            refused.increment();
            toReport = dueReport(project);
        }
        // Every event loop takes the lock above, so nothing is written while it is held.
        if (toReport > 0 && clients) {
            log.warn("client_over_share refused={}", toReport);
        } else if (toReport > 0 && log.isWarnEnabled()) {
            // The id is whatever the caller put in the path.
            log.warn("project_over_share project={} refused={}",
                    project.substring(0, Math.min(project.length(), 64)).replaceAll("[^A-Za-z0-9_.-]", "?"), toReport);
        }
        return false;
    }

    synchronized void release(String project) {
        byProject.computeIfPresent(project, (key, count) -> count == 1 ? null : count - 1);
        inFlight--;
    }

    /** At most once a minute for each project: how often it was refused since the last time, otherwise 0. */
    private long dueReport(String project) {
        long now = clock.getAsLong();
        Report report = reports.get(project);
        if (report == null) {
            if (reports.size() >= MAX_REPORTED) {
                reports.values().removeIf(old -> now - old.at >= REPORT_EVERY_NANOS);
            }
            if (reports.size() >= MAX_REPORTED) {
                return 0;
            }
            report = new Report(now - REPORT_EVERY_NANOS);
            reports.put(project, report);
        }
        report.refused++;
        if (now - report.at < REPORT_EVERY_NANOS) {
            return 0;
        }
        long since = report.refused;
        report.at = now;
        report.refused = 0;
        return since;
    }

    private static final class Report {

        private long at;
        private long refused;

        private Report(long at) {
            this.at = at;
        }
    }

    /** The share of {@code total} that one project may come to. */
    long portionOf(int total) {
        return (long) total * percent / UNLIMITED_PERCENT;
    }

    synchronized int inFlight() {
        return inFlight;
    }

    long refused() {
        return refused.sum();
    }
}
