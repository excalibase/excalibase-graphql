package io.github.excalibase.mongodb;

import java.util.function.Supplier;

/**
 * The bytes of documents one request has read for its answer, over every pipeline it runs (aliases and relations each
 * run their own), and the bytes it has built from them. Held by the thread: the engine runs a request on the thread that called it.
 */
final class AnswerBudget {

    private static final ThreadLocal<AnswerBudget> CURRENT = new ThreadLocal<>();

    private final long limit;
    private long read;
    private long answered;
    private boolean written;

    private AnswerBudget(long limit) {
        this.limit = limit;
    }

    /** Runs a request; one already running on this thread goes on counting into its own budget. */
    static <T> T forRequest(long limit, Supplier<T> request) {
        return CURRENT.get() != null ? request.get() : under(new AnswerBudget(limit), request);
    }

    /** Documents a write holds only to judge or name them: bounded on their own, no part of the answer. */
    static <T> T apart(Supplier<T> read) {
        AnswerBudget request = CURRENT.get();
        return request == null ? read.get() : under(new AnswerBudget(request.limit), read);
    }

    /** One document read to check a write of it, whose size the database already bounds. */
    static <T> T uncounted(Supplier<T> read) {
        return under(null, read);
    }

    static void add(long bytes) {
        AnswerBudget budget = CURRENT.get();
        if (budget != null) {
            budget.read += bytes;
            if (budget.read > budget.limit) {
                throw new AnswerTooLargeException(budget.written);
            }
        }
    }

    /** Bytes put into the answer: counted beside the bytes read, each against the same limit. */
    static void answer(long bytes) {
        AnswerBudget budget = CURRENT.get();
        if (budget != null) {
            budget.answered += bytes;
        }
    }

    static boolean answeredOver() {
        AnswerBudget budget = CURRENT.get();
        return budget != null && budget.answered > budget.limit;
    }

    static boolean hasWritten() {
        AnswerBudget budget = CURRENT.get();
        return budget != null && budget.written;
    }

    /** A write of this request reached the database: a later refusal must say so, as there is no transaction. */
    static void wrote() {
        AnswerBudget budget = CURRENT.get();
        if (budget != null) {
            budget.written = true;
        }
    }

    private static <T> T under(AnswerBudget budget, Supplier<T> work) {
        AnswerBudget previous = CURRENT.get();
        CURRENT.set(budget);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
