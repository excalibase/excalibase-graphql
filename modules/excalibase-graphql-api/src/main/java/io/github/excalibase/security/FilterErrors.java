package io.github.excalibase.security;

import io.github.excalibase.errors.DataError;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MutableHttpResponse;

/** A GraphQL-shaped error carrying a stable machine-readable code in {@code extensions.code}. */
public final class FilterErrors {

    /** The charset the servlet stack named for these answers. */
    private static final String CONTENT_TYPE = "application/json;charset=ISO-8859-1";

    private FilterErrors() {
    }

    public static HttpResponse<String> write(HttpStatus status, String message, String code) {
        return HttpResponse.<String>status(status).contentType(CONTENT_TYPE)
                .body("{\"errors\":[{\"message\":\"" + escape(message)
                        + "\",\"extensions\":{\"code\":\"" + escape(code) + "\"}}]}");
    }

    /** The answer with {@code Retry-After}: when to ask again, for a refusal that a short wait cures. */
    public static HttpResponse<String> retryAfter(HttpResponse<String> refusal, int seconds) {
        return ((MutableHttpResponse<String>) refusal).header("Retry-After", Integer.toString(seconds));
    }

    /** The 503 of a database shut for a while (paused, being restored), with {@code Retry-After} when waiting helps. */
    public static HttpResponse<String> shut(DataError why) {
        HttpResponse<String> refusal = write(HttpStatus.SERVICE_UNAVAILABLE, why.message(), why.code());
        why.retryAfterSeconds().ifPresent(seconds -> retryAfter(refusal, seconds));
        return refusal;
    }

    /** The one answer for a project that is not there, or that the caller has no standing for. */
    public static HttpResponse<String> projectNotFound() {
        return write(HttpStatus.NOT_FOUND, "Project not found", "project_not_found");
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
