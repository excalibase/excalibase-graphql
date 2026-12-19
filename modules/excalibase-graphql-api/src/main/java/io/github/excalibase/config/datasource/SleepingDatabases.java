package io.github.excalibase.config.datasource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * What the engine does when it cannot connect to a project's database: ask provisioning whether the database is a
 * serverless one that sleeps, and have it woken. While the wake runs, requests for the project fail at once with
 * {@link DatabaseWakingException} (no connection attempt, no second ask); once provisioning says the database is
 * up, the connection is tried once more. A project provisioning says nothing sleeps for is not asked about again for
 * a few seconds, so an ordinary outage costs one call, not one per request.
 */
public final class SleepingDatabases {

    /** What the caller does after a failed connection that was not refused as waking. */
    public enum Next { RETRY, GIVE_UP }

    private static final Duration WAKING_HOLD = Duration.ofSeconds(3);
    private static final Duration DO_NOT_ASK_AGAIN = Duration.ofSeconds(5);
    // A pool that handed out a connection this recently is busy, not asleep: it is not dialled before it is used.
    private static final Duration QUIET_AFTER = Duration.ofSeconds(10);
    private static final int PRUNE_ABOVE = 1024;

    private record Verdict(boolean waking, Instant until) { }

    private final ProjectWaker waker;
    private final ConnectProbe probe;
    private final Clock clock;
    private final ConcurrentHashMap<String, Instant> lastServed = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Verdict> verdicts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> asking = new ConcurrentHashMap<>();

    public SleepingDatabases(ProjectWaker waker, Clock clock) {
        this(waker, ConnectProbe.never(), clock);
    }

    public SleepingDatabases(ProjectWaker waker, ConnectProbe probe, Clock clock) {
        this.waker = waker;
        this.probe = probe;
        this.clock = clock;
    }

    /** The project's pool handed out a connection: it is busy, and not dialled before its next use for a while. */
    public void served(String projectId) {
        lastServed.put(projectId, clock.instant());
        if (lastServed.size() > PRUNE_ABOVE) {
            Instant now = clock.instant();
            lastServed.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().plus(QUIET_AFTER)));
        }
    }

    /**
     * Called before a connection is asked of a pool that has been quiet. A database whose address refuses the dial is
     * asleep or down, and the pool would wait out its whole connection bound to learn it: provisioning is asked now,
     * as after a failed connection. A busy pool, and an address that answers or only times out, are left alone.
     */
    public Next beforeConnect(String projectId, DialTarget target) {
        Instant last = lastServed.get(projectId);
        if (last != null && clock.instant().isBefore(last.plus(QUIET_AFTER))) {
            return Next.GIVE_UP;
        }
        if (!probe.refuses(target.host(), target.port())) {
            return Next.GIVE_UP;
        }
        return afterConnectFailure(projectId);
    }

    /** Refuses the request while a wake of this project's database is under way; otherwise returns. */
    public void refuseWhileWaking(String projectId) {
        Verdict verdict = current(projectId);
        if (verdict != null && verdict.waking()) {
            throw new DatabaseWakingException(projectId);
        }
    }

    /**
     * Called after the project's database refused a connection. Returns {@link Next#RETRY} when provisioning says it
     * is up now, {@link Next#GIVE_UP} when the failure stands, and throws {@link DatabaseWakingException} when the
     * database is still waking.
     */
    public Next afterConnectFailure(String projectId) {
        Verdict known = current(projectId);
        if (known != null) {
            return answerFrom(projectId, known);
        }
        ReentrantLock lock = asking.computeIfAbsent(projectId, key -> new ReentrantLock());
        lock.lock();
        try {
            known = current(projectId);
            if (known != null) {
                return answerFrom(projectId, known);
            }
            WakeOutcome outcome = waker.wake(projectId);
            return record(projectId, outcome);
        } finally {
            lock.unlock();
            prune();
        }
    }

    private Next record(String projectId, WakeOutcome outcome) {
        Instant now = clock.instant();
        switch (outcome) {
            case WAKING -> {
                verdicts.put(projectId, new Verdict(true, now.plus(WAKING_HOLD)));
                throw new DatabaseWakingException(projectId);
            }
            case AWAKE -> {
                // One retry now; if it fails too, the same failure is not turned into another wake for a few seconds.
                verdicts.put(projectId, new Verdict(false, now.plus(DO_NOT_ASK_AGAIN)));
                return Next.RETRY;
            }
            default -> {
                verdicts.put(projectId, new Verdict(false, now.plus(DO_NOT_ASK_AGAIN)));
                return Next.GIVE_UP;
            }
        }
    }

    private Next answerFrom(String projectId, Verdict verdict) {
        if (verdict.waking()) {
            throw new DatabaseWakingException(projectId);
        }
        return Next.GIVE_UP;
    }

    private Verdict current(String projectId) {
        Verdict verdict = verdicts.get(projectId);
        if (verdict == null) {
            return null;
        }
        if (!clock.instant().isBefore(verdict.until())) {
            verdicts.remove(projectId, verdict);
            return null;
        }
        return verdict;
    }

    private void prune() {
        if (verdicts.size() <= PRUNE_ABOVE) {
            return;
        }
        Instant now = clock.instant();
        verdicts.entrySet().removeIf(entry -> !now.isBefore(entry.getValue().until()));
        asking.entrySet().removeIf(entry -> !verdicts.containsKey(entry.getKey()) && !entry.getValue().isLocked());
    }
}
