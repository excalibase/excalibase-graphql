package io.github.excalibase.config.datasource;

/** Asks the control plane to wake a project's serverless database. Never throws: a failure is {@link WakeOutcome#UNAVAILABLE}. */
@FunctionalInterface
public interface ProjectWaker {

    WakeOutcome wake(String projectId);
}
