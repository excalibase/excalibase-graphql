package io.github.excalibase.overload;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The connections that have been quiet for a while and are kept only because there is room. A client that reuses
 * a connection just as it is closed loses that request, so they stay open for long; when a newcomer finds every
 * place taken, the one quiet the longest is closed for it.
 */
final class QuietConnections {

    private final BooleanSupplier full;
    private final Set<Runnable> quiet = new LinkedHashSet<>();

    QuietConnections(BooleanSupplier full) {
        this.full = full;
    }

    /** Takes a connection to close when its place is wanted; false when it is wanted already. */
    synchronized boolean keepIfRoom(Runnable close) {
        if (full.getAsBoolean()) {
            return false;
        }
        quiet.add(close);
        return true;
    }

    /** The connection spoke or closed. */
    synchronized void leave(Runnable close) {
        quiet.remove(close);
    }

    /** Closes the longest quiet connection; false when there is none. */
    boolean closeLongest() {
        Runnable longest;
        synchronized (this) {
            Iterator<Runnable> inOrder = quiet.iterator();
            if (!inOrder.hasNext()) {
                return false;
            }
            longest = inOrder.next();
            inOrder.remove();
        }
        longest.run();
        return true;
    }
}
