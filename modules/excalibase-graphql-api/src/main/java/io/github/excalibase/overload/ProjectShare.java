package io.github.excalibase.overload;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * One project's share of the requests being served at once. A project may start another request while it has fewer in
 * flight than a multiple of what is still free (the dynamic threshold of Choudhury and Hahne, 1998): one busy project
 * alone stops at {@code maxSharePercent} of the capacity, several shrink together, and something is always free for a
 * project that is asking for little. No configuration per project and nothing shared between copies of the engine.
 */
final class ProjectShare {

    /** The share that refuses nothing. */
    static final int UNLIMITED_PERCENT = 100;

    private final int capacity;
    private final int percent;
    private final Map<String, Integer> byProject = new HashMap<>();
    private final LongAdder refused = new LongAdder();
    private int inFlight;

    ProjectShare(int capacity, int maxSharePercent) {
        if (maxSharePercent < 1 || maxSharePercent > UNLIMITED_PERCENT) {
            throw new IllegalArgumentException("app.overload.max-project-share-percent must be between 1 and 100");
        }
        this.capacity = capacity;
        this.percent = maxSharePercent;
    }

    /** Counts a request of the project if it is within its share; false leaves the counts as they were. */
    synchronized boolean tryAcquire(String project) {
        long mine = byProject.getOrDefault(project, 0);
        long free = (long) capacity - inFlight;
        // mine < percent / (100 - percent) x free, kept in whole numbers
        if (percent < UNLIMITED_PERCENT && mine > 0 && mine * (UNLIMITED_PERCENT - percent) >= percent * free) {
            refused.increment();
            return false;
        }
        acquire(project);
        return true;
    }

    /** Counts a request that cannot be refused. */
    synchronized void acquire(String project) {
        byProject.merge(project, 1, Integer::sum);
        inFlight++;
    }

    synchronized void release(String project) {
        byProject.computeIfPresent(project, (key, count) -> count == 1 ? null : count - 1);
        inFlight--;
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
