package io.github.excalibase.schema;

import io.github.excalibase.SqlDialect;
import io.github.excalibase.access.ProbeRunner;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Asks a project's database whether its change stream is sound before a subscription opens on it. A sound
 * answer is kept for a minute, so a burst of subscriptions asks once; a refusal is never kept, so the operator's
 * fix takes effect on the next subscription. At most {@value #MAX_PROJECTS} projects are remembered, expired ones
 * dropped first, so the map cannot grow without bound; a project that does not fit is asked every time. A database
 * that cannot be asked is refused, never trusted. Only subscriptions opening after a change are checked: one already
 * open keeps running if the server's settings are changed later.
 */
final class ChangeStreamChecks {

    private static final Duration SOUND_FOR = Duration.ofMinutes(1);

    private static final int MAX_PROJECTS = 10_000;

    private final Supplier<Instant> clock;
    private final Map<String, Instant> soundUntil = new ConcurrentHashMap<>();

    ChangeStreamChecks(Supplier<Instant> clock) {
        this.clock = clock;
    }

    /** The project's answer is no longer trusted: its permissions or schema changed. */
    void forget(String projectId) {
        soundUntil.remove(projectId);
    }

    void forgetAll() {
        soundUntil.clear();
    }

    int remembered() {
        return soundUntil.size();
    }

    void require(String projectId, SqlDialect dialect, ProbeRunner probes) {
        Instant now = clock.get();
        Instant until = soundUntil.get(projectId);
        if (until != null && now.isBefore(until)) {
            return;
        }
        List<String> problems;
        try {
            problems = dialect.changeStreamProblems(probes);
        } catch (RuntimeException e) {
            soundUntil.remove(projectId);
            throw new ChangeStreamUnavailableException("the database's change-stream settings could not be read", e);
        }
        if (!problems.isEmpty()) {
            soundUntil.remove(projectId);
            throw new ChangeStreamUnavailableException(problems);
        }
        if (soundUntil.size() >= MAX_PROJECTS) {
            soundUntil.values().removeIf(expiry -> !now.isBefore(expiry));
        }
        if (soundUntil.size() < MAX_PROJECTS) {
            soundUntil.put(projectId, now.plus(SOUND_FOR));
        }
    }
}
