package io.github.excalibase.permissions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Reports a permission that compares one value with a login value that is an object or a list. */
public final class ClaimShapeWarning {

    private static final Logger log = LoggerFactory.getLogger(ClaimShapeWarning.class);
    private static final long INTERVAL = Duration.ofMinutes(1).toNanos();
    private static final int MAX_REPORTED = 1000;
    private static final Map<String, Long> REPORTED = new ConcurrentHashMap<>();

    private ClaimShapeWarning() {
    }

    /** Names the permission and the claim, never the claim's content; once a minute for each pair. */
    public static void report(String permission, String claim) {
        long now = System.nanoTime();
        if (REPORTED.size() >= MAX_REPORTED) {
            REPORTED.clear();
        }
        Long last = REPORTED.get(permission + claim);
        if (last == null || now - last >= INTERVAL) {
            REPORTED.put(permission + claim, now);
            log.warn("permission_claim_shape permission=\"{}\" claim={}: an object or a list stands where the rule "
                    + "compares one value, so the comparison matches no row", permission, claim);
        }
    }
}
