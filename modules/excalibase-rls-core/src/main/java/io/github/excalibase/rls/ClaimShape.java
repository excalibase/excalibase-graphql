package io.github.excalibase.rls;

import java.util.Collection;
import java.util.Map;

/**
 * A login value that is an object or a list where a permission compares one value. Such a comparison is unknown:
 * it lets no row through, and neither does its negation.
 */
public final class ClaimShape {

    private ClaimShape() {
    }

    public static boolean isOneValue(Object value) {
        return !(value instanceof Collection<?>) && !(value instanceof Map<?, ?>);
    }
}
